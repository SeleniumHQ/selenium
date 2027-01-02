// Licensed to the Software Freedom Conservancy (SFC) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The SFC licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package org.openqa.selenium.remote;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.openqa.selenium.remote.WebDriverFixture.echoCapabilities;
import static org.openqa.selenium.remote.WebDriverFixture.exceptionResponder;
import static org.openqa.selenium.remote.WebDriverFixture.nullResponder;
import static org.openqa.selenium.remote.WebDriverFixture.nullValueResponder;
import static org.openqa.selenium.remote.WebDriverFixture.valueResponder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.MalformedURLException;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.ImmutableCapabilities;
import org.openqa.selenium.Platform;
import org.openqa.selenium.SessionNotCreatedException;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.bidi.BiDiException;
import org.openqa.selenium.devtools.DevTools;
import org.openqa.selenium.devtools.HasDevTools;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.remote.http.ConnectionFailedException;
import org.openqa.selenium.remote.http.Contents;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpMethod;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;
import org.openqa.selenium.remote.http.WebSocket;
import org.openqa.selenium.remote.service.DriverCommandExecutor;
import org.openqa.selenium.remote.tracing.empty.NullTracer;

@Tag("UnitTests")
class RemoteWebDriverInitializationTest {
  private boolean quitCalled = false;

  @Test
  void testQuitsIfStartSessionFails() {
    assertThatExceptionOfType(RuntimeException.class)
        .isThrownBy(() ->
            new BadStartSessionRemoteWebDriver(
                mock(CommandExecutor.class), new ImmutableCapabilities()))
        .withMessageContaining("Stub session that should fail");

    assertThat(quitCalled).isTrue();
  }

  @Test
  void constructorShouldThrowIfExecutorIsNull() {
    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(() -> new RemoteWebDriver((CommandExecutor) null, new ImmutableCapabilities()))
        .withMessage("Command executor must be set");
  }

  @Test
  void constructorShouldThrowIfCapabilitiesAreNull() {
    CommandExecutor executor =
        command -> {
          throw new AssertionError("Executor must not be called: " + command);
        };

    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, null))
        .withMessage("Capabilities must be set");
  }

  @Test
  void constructorShouldThrowIfExecutorThrowsOnAnAttemptToStartASession() {
    CommandExecutor executor = WebDriverFixture.prepareExecutorMock(exceptionResponder);

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()))
        .withMessageContaining("Build info: ")
        .withMessageContaining("Driver info: org.openqa.selenium.remote.RemoteWebDriver")
        .withMessageContaining("Command: [null, newSession {capabilities=[Capabilities {}]}]");

    verifyNoCommands(executor);
  }

  @Test
  void constructorShouldThrowIfExecutorReturnsNullOnAnAttemptToStartASession() {
    CommandExecutor executor = WebDriverFixture.prepareExecutorMock(nullResponder);
    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()));

    verifyNoCommands(executor);
  }

  @Test
  void closesDriverCommandExecutorWhenSessionCreationFailsAfterNewSessionResponse()
      throws IOException {
    DriverCommandExecutor executor = mock(DriverCommandExecutor.class);
    Response response = new Response();
    response.setState("success");
    response.setValue(null);
    when(executor.execute(any())).thenReturn(response);

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()));

    verify(executor).close();
  }

  @Test
  void closesHttpClientWhenSessionCreationFails() throws MalformedURLException {
    HttpClient client = unreachableRemoteEnd();
    CommandExecutor executor = new HttpCommandExecutor(client, new URL("http://localhost:4444/"));

    assertThatExceptionOfType(WebDriverException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()));

    verify(client).close();
  }

  @Test
  void closesHttpClientOfTracedExecutorWhenSessionCreationFails() throws MalformedURLException {
    HttpClient client = unreachableRemoteEnd();
    CommandExecutor executor =
        new TracedCommandExecutor(
            new HttpCommandExecutor(client, new URL("http://localhost:4444/")), new NullTracer());

    assertThatExceptionOfType(WebDriverException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()));

    verify(client).close();
  }

  @Test
  void quitClosesHttpClientEvenIfQuitCommandFails() throws MalformedURLException {
    HttpClient client = mock(HttpClient.class);
    when(client.execute(any()))
        .thenReturn(newSessionResponse())
        .thenThrow(new UncheckedIOException(new ConnectException("Connection refused")));
    RemoteWebDriver driver =
        new RemoteWebDriver(
            new HttpCommandExecutor(client, new URL("http://localhost:4444/")),
            new ImmutableCapabilities());

    assertThatExceptionOfType(WebDriverException.class).isThrownBy(driver::quit);

    verify(client).close();
  }

  @Test
  void endsRemoteSessionBeforeClosingHttpClientWhenSetupFailsAfterSessionStarted()
      throws MalformedURLException {
    List<String> events = new ArrayList<>();
    HttpClient client = mock(HttpClient.class);
    when(client.execute(any()))
        .thenAnswer(invocation -> {
          HttpRequest request = invocation.getArgument(0);
          events.add(request.getMethod().name());
          return request.getMethod() == HttpMethod.POST
              ? newSessionResponse(Map.of("webSocketUrl", "ws://localhost:4444/session/bidi"))
              : new HttpResponse()
                  .setStatus(200)
                  .setContent(Contents.asJson(singletonMap("value", null)));
        });
    doAnswer(invocation -> events.add("close")).when(client).close();
    HttpClient.Factory webSocketClientFactory = mock(HttpClient.Factory.class);
    when(webSocketClientFactory.createClient(any(ClientConfig.class)))
        .thenThrow(new IllegalStateException("Stub WebSocket client failure"));

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(() ->
            new RemoteWebDriver(
                new HttpCommandExecutor(client, new URL("http://localhost:4444/")),
                new ImmutableCapabilities(),
                webSocketClientFactory,
                ClientConfig.defaultConfig()))
        .withMessage("Stub WebSocket client failure");

    assertThat(events).startsWith("POST", "DELETE", "close");
  }

  @Test
  void failsAndEndsTheSessionIfBiDiWasRequestedButCannotConnect() {
    List<String> requests = new ArrayList<>();

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> startSession(requests, true, "wss://user:secret@example.com/bidi"))
        .withMessageContaining("Could not connect to the webSocketUrl")
        .withMessageNotContaining("secret")
        .withCauseInstanceOf(ConnectionFailedException.class);

    assertThat(requests).startsWith("POST", "DELETE", "close");
  }

  @Test
  void failsAndEndsTheSessionIfBiDiWasRequestedButNoValidUrlIsReturned() {
    // A remote end that does not know the capability can leave it out or return it as it is
    for (Object returned :
        new Object[] {null, true, "", "http://user:secret@example.com", "ws://user:secret@a b"}) {
      List<String> requests = new ArrayList<>();

      assertThatExceptionOfType(SessionNotCreatedException.class)
          .isThrownBy(() -> startSession(requests, true, returned))
          .withMessageContaining("did not return a valid webSocketUrl")
          .withMessageNotContaining("secret")
          .withNoCause();

      assertThat(requests).startsWith("POST", "DELETE", "close");
    }
  }

  @Test
  void startsWithoutBiDiIfItWasNotRequested() throws MalformedURLException {
    for (Object requested : new Object[] {null, false}) {
      RemoteWebDriver driver = startSession(new ArrayList<>(), requested, requested);

      assertThat(driver.getSessionId()).isNotNull();
      assertThatExceptionOfType(BiDiException.class).isThrownBy(driver::getHandle);
    }
  }

  @Test
  void failsIfAUrlIsReturnedWithoutARequestButCannotConnect() {
    // The builder does not always know what was requested, so a URL is enough to expect BiDi
    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> startSession(new ArrayList<>(), null, "ws://localhost:4444/session/bidi"))
        .withMessageContaining("Could not connect to the webSocketUrl");
  }

  @Test
  void endsTheSessionIfADevToolsDriverFailsTheBiDiCheckInItsConstructor()
      throws MalformedURLException {
    List<String> requests = new ArrayList<>();
    HttpClient client =
        new HttpClient() {
          @Override
          public HttpResponse execute(HttpRequest request) {
            requests.add(request.getMethod().name());
            return newSessionResponse(Map.of());
          }

          @Override
          public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
            throw new UnsupportedOperationException("openSocket");
          }

          @Override
          public void close() {
            requests.add("close");
          }
        };

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() ->
            new DevToolsRemoteWebDriver(
                new HttpCommandExecutor(client, new URL("http://localhost:4444/")),
                new ImmutableCapabilities("webSocketUrl", true)));

    assertThat(requests).startsWith("POST", "DELETE", "close");
  }

  private static RemoteWebDriver startSession(
      List<String> requests, Object requested, Object returned) throws MalformedURLException {
    HttpClient client =
        new HttpClient() {
          @Override
          public HttpResponse execute(HttpRequest request) {
            requests.add(request.getMethod().name());
            return newSessionResponse(
                returned == null ? Map.of() : Map.of("webSocketUrl", returned));
          }

          @Override
          public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
            throw new UnsupportedOperationException("openSocket");
          }

          @Override
          public void close() {
            requests.add("close");
          }
        };
    HttpClient.Factory webSocketClientFactory =
        config ->
            new HttpClient() {
              @Override
              public HttpResponse execute(HttpRequest request) {
                throw new UnsupportedOperationException("execute");
              }

              @Override
              public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
                throw new ConnectionFailedException("Blocked by a proxy");
              }
            };
    return new RemoteWebDriver(
        new HttpCommandExecutor(client, new URL("http://localhost:4444/")),
        requested == null
            ? new ImmutableCapabilities()
            : new ImmutableCapabilities("webSocketUrl", requested),
        webSocketClientFactory,
        ClientConfig.defaultConfig());
  }

  // Like ChromiumDriver, sets its DevTools only after the RemoteWebDriver constructor returns
  private static final class DevToolsRemoteWebDriver extends RemoteWebDriver
      implements HasDevTools {
    private final Optional<DevTools> devTools;

    private DevToolsRemoteWebDriver(CommandExecutor executor, Capabilities capabilities) {
      super(executor, capabilities);
      this.devTools = Optional.empty();
    }

    @Override
    public Optional<DevTools> maybeGetDevTools() {
      return devTools;
    }
  }

  private static HttpClient unreachableRemoteEnd() {
    HttpClient client = mock(HttpClient.class);
    when(client.execute(any()))
        .thenThrow(new UncheckedIOException(new ConnectException("Connection refused")));
    return client;
  }

  private static HttpResponse newSessionResponse() {
    return newSessionResponse(Map.of());
  }

  private static HttpResponse newSessionResponse(Map<String, Object> capabilities) {
    return new HttpResponse()
        .setStatus(200)
        .setContent(
            Contents.asJson(
                singletonMap(
                    "value",
                    Map.of(
                        "sessionId", UUID.randomUUID().toString(), "capabilities", capabilities))));
  }

  @Test
  void constructorShouldThrowIfExecutorReturnsAResponseWithNullValueOnAnAttemptToStartASession() {
    CommandExecutor executor = WebDriverFixture.prepareExecutorMock(nullValueResponder);
    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()));

    verifyNoCommands(executor);
  }

  @Test
  void
      constructorShouldThrowIfExecutorReturnsSomethingButNotCapabilitiesOnAnAttemptToStartASession() {
    CommandExecutor executor = WebDriverFixture.prepareExecutorMock(valueResponder("OK"));
    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(executor, new ImmutableCapabilities()));

    verifyNoCommands(executor);
  }

  @Test
  void constructorStartsSessionAndPassesCapabilities() throws IOException {
    CommandExecutor executor =
        WebDriverFixture.prepareExecutorMock(echoCapabilities, nullValueResponder);
    ImmutableCapabilities capabilities = new ImmutableCapabilities("browserName", "cheese browser");

    RemoteWebDriver driver = new RemoteWebDriver(executor, capabilities);

    verify(executor)
        .execute(
            argThat(command ->
                command.getName().equals(DriverCommand.NEW_SESSION)
                    && command.getSessionId() == null
                    && singleton(capabilities)
                        .equals(command.getParameters().get("capabilities"))));
    verifyNoMoreInteractions(executor);
    assertThat(driver.getSessionId()).isNotNull();
  }

  @Test
  void canHandlePlatformNameCapability() {
    WebDriverFixture fixture =
        new WebDriverFixture(
            new ImmutableCapabilities(
                "browserName", "cheese browser", "platformName", Platform.MOJAVE),
            echoCapabilities,
            nullValueResponder);

    assertThat(fixture.driver.getCapabilities().getPlatformName())
        .satisfies(p -> p.is(Platform.MOJAVE));
  }

  @Test
  void canHandleUnknownPlatformNameAndFallsBackToUnix() {
    WebDriverFixture fixture =
        new WebDriverFixture(
            new ImmutableCapabilities(
                "browserName", "cheese browser", "platformName", "cheese platform"),
            echoCapabilities,
            nullValueResponder);

    assertThat(fixture.driver.getCapabilities().getPlatformName())
        .satisfies(p -> p.is(Platform.UNIX)); // fallback
  }

  @Test
  void canHandleNonStandardCapabilitiesReturnedByRemoteEnd() throws IOException {
    Response resp = new Response();
    resp.setSessionId(UUID.randomUUID().toString());
    resp.setState("success");
    resp.setValue(Map.of("platformName", "xxx"));
    CommandExecutor executor = mock(CommandExecutor.class);
    when(executor.execute(any())).thenReturn(resp);
    RemoteWebDriver driver = new RemoteWebDriver(executor, new ImmutableCapabilities());
    assertThat(driver.getCapabilities().getCapability("platformName")).isEqualTo(Platform.UNIX);
  }

  @Test
  void canPassClientConfig() throws MalformedURLException {
    HttpClient client = mock(HttpClient.class);
    when(client.execute(any()))
        .thenReturn(
            new HttpResponse()
                .setStatus(200)
                .setContent(
                    Contents.asJson(
                        singletonMap(
                            "value",
                            Map.of(
                                "sessionId", UUID.randomUUID().toString(),
                                "capabilities", new ImmutableCapabilities().asMap())))));

    HttpClient.Factory factory = mock(HttpClient.Factory.class);
    ArgumentCaptor<ClientConfig> config = ArgumentCaptor.forClass(ClientConfig.class);
    when(factory.createClient(config.capture())).thenReturn(client);

    CommandExecutor executor =
        new HttpCommandExecutor(
            emptyMap(),
            ClientConfig.defaultConfig()
                .baseUrl(new URL("http://localhost:4444/"))
                .readTimeout(Duration.ofSeconds(1)),
            factory);

    new RemoteWebDriver(executor, new ImmutableCapabilities());

    ClientConfig usedConfig = config.getValue();
    assertThat(usedConfig.baseUrl()).isEqualTo(new URL("http://localhost:4444/"));
    assertThat(usedConfig.readTimeout()).isEqualTo(Duration.ofSeconds(1));
  }

  public void verifyNoCommands(CommandExecutor executor) {
    try {
      verify(executor).execute(argThat(cmd -> cmd.getName().equals(DriverCommand.NEW_SESSION)));
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
    verifyNoMoreInteractions(executor);
  }

  @NullMarked
  private class BadStartSessionRemoteWebDriver extends RemoteWebDriver {
    public BadStartSessionRemoteWebDriver(
        CommandExecutor executor, Capabilities desiredCapabilities) {
      super(executor, desiredCapabilities);
    }

    @Override
    protected void startSession(Capabilities desiredCapabilities) {
      throw new RuntimeException("Stub session that should fail");
    }

    @Override
    public void quit() {
      quitCalled = true;
    }
  }

  @Test
  void additionalCommandsCanBeModified() throws MalformedURLException {
    HttpClient client = mock(HttpClient.class);
    HttpClient.Factory factory = mock(HttpClient.Factory.class);

    when(factory.createClient(any(ClientConfig.class))).thenReturn(client);

    URL url = new URL("http://localhost:4444/");
    HttpCommandExecutor executor =
        new HttpCommandExecutor(emptyMap(), ClientConfig.defaultConfig().baseUrl(url), factory);

    String commandName = "customCommand";
    CommandInfo commandInfo = new CommandInfo("/session/:sessionId/custom", HttpMethod.GET);
    executor.addAdditionalCommand(commandName, commandInfo);

    assertThat(executor.getAdditionalCommands()).containsEntry(commandName, commandInfo);
  }

  @Test
  void subclassesCanUseTheClientFactory() {
    HttpClient.Factory factory = HttpClient.Factory.createDefault();
    CommandExecutor executor = WebDriverFixture.echoCapabilities::apply;

    RemoteWebDriver driver =
        new RemoteWebDriver(
            executor, new ImmutableCapabilities(), factory, ClientConfig.defaultConfig());

    assertThat(driver.getClientFactory()).isSameAs(factory);
  }
}
