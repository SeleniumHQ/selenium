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
import java.io.InterruptedIOException;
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
import org.jspecify.annotations.Nullable;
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
  void endsRemoteSessionAndThrowsWhenBiDiIsRequestedButNoWebSocketUrlIsReturned()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd = new RecordingRemoteEnd(Map.of());

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(remoteEnd.executor(), bidiRequested()))
        .withMessageContaining(
            "BiDi was enabled, but the remote end did not return a valid webSocketUrl: null");

    assertThat(remoteEnd.events).startsWith("POST", "DELETE", "close");
  }

  @Test
  void throwsWhenBiDiIsRequestedAndWebSocketUrlIsNotAWebSocketUrl() throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "http://localhost:4444/session/bidi"));

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(remoteEnd.executor(), bidiRequested()))
        .withMessageContaining(
            "did not return a valid webSocketUrl: http://localhost:4444/session/bidi");

    assertThat(remoteEnd.events).startsWith("POST", "DELETE", "close");
  }

  @Test
  void throwsWhenBiDiIsRequestedAndWebSocketUrlSchemeIsNotLowercase() throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "WS://localhost:4444/session/bidi"));

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(remoteEnd.executor(), bidiRequested()))
        .withMessageContaining(
            "did not return a valid webSocketUrl: WS://localhost:4444/session/bidi");
  }

  @Test
  void masksCredentialsInAnInvalidWebSocketUrl() throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(
            Map.of("webSocketUrl", "http://user:secret@localhost:4444/session/bidi"));

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new RemoteWebDriver(remoteEnd.executor(), bidiRequested()))
        .withMessageContaining("http://***@localhost:4444/session/bidi")
        .withMessageNotContaining("secret");
  }

  @Test
  void endsRemoteSessionAndThrowsWhenBiDiIsRequestedAndTheWebSocketConnectionFails()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "ws://user:secret@localhost:4444/bidi"));
    UnreachableWebSocket webSocketClient = new UnreachableWebSocket(null);

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() ->
            new RemoteWebDriver(
                remoteEnd.executor(),
                bidiRequested(),
                config -> webSocketClient,
                ClientConfig.defaultConfig()))
        .withMessageContaining("BiDi was enabled, but the WebSocket connection failed")
        .withMessageNotContaining("secret")
        .withCause(webSocketClient.failure);

    assertThat(webSocketClient.closed).isTrue();
    assertThat(remoteEnd.events).startsWith("POST", "DELETE", "close");
  }

  @Test
  void keepsTheConnectionFailureWhenClosingTheWebSocketClientFails() throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "ws://localhost:4444/session/bidi"));
    IllegalStateException closeFailure = new IllegalStateException("Stub close failure");
    UnreachableWebSocket webSocketClient = new UnreachableWebSocket(closeFailure);

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() ->
            new RemoteWebDriver(
                remoteEnd.executor(),
                bidiRequested(),
                config -> webSocketClient,
                ClientConfig.defaultConfig()))
        .withCause(webSocketClient.failure);

    assertThat(webSocketClient.failure.getSuppressed()).containsExactly(closeFailure);
  }

  @Test
  void startsClassicSessionWhenBiDiIsNotRequestedAndClosingTheWebSocketClientFails()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "ws://localhost:4444/session/bidi"));
    UnreachableWebSocket webSocketClient =
        new UnreachableWebSocket(new IllegalStateException("Stub close failure"));

    RemoteWebDriver driver =
        new RemoteWebDriver(
            remoteEnd.executor(),
            new ImmutableCapabilities(),
            config -> webSocketClient,
            ClientConfig.defaultConfig());

    assertThat(webSocketClient.closed).isTrue();
    assertThatExceptionOfType(BiDiException.class).isThrownBy(driver::getHandle);
  }

  @Test
  void endsRemoteSessionAndKeepsTheInterruptWhenTheWebSocketHandshakeIsInterrupted()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "ws://localhost:4444/session/bidi"));

    boolean interruptRestored;
    try {
      assertThatExceptionOfType(SessionNotCreatedException.class)
          .isThrownBy(() ->
              new RemoteWebDriver(
                  remoteEnd.executor(),
                  bidiRequested(),
                  config -> new InterruptedWebSocket(),
                  ClientConfig.defaultConfig()));
    } finally {
      // Also clears the interrupt so it does not leak into other tests
      interruptRestored = Thread.interrupted();
    }

    assertThat(interruptRestored).isTrue();
    assertThat(remoteEnd.events).startsWith("POST", "DELETE", "close");
  }

  @Test
  void startsClassicSessionWhenBiDiIsNotRequestedAndTheWebSocketConnectionFails()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "ws://localhost:4444/session/bidi"));
    UnreachableWebSocket webSocketClient = new UnreachableWebSocket(null);

    RemoteWebDriver driver =
        new RemoteWebDriver(
            remoteEnd.executor(),
            new ImmutableCapabilities(),
            config -> webSocketClient,
            ClientConfig.defaultConfig());

    assertThat(webSocketClient.closed).isTrue();
    assertThatExceptionOfType(BiDiException.class).isThrownBy(driver::getHandle);
  }

  @Test
  void startsClassicSessionWhenBiDiIsNotRequestedAndWebSocketUrlIsInvalid()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd =
        new RecordingRemoteEnd(Map.of("webSocketUrl", "http://localhost:4444/session/bidi"));

    RemoteWebDriver driver =
        new RemoteWebDriver(remoteEnd.executor(), new ImmutableCapabilities("webSocketUrl", false));

    assertThatExceptionOfType(BiDiException.class).isThrownBy(driver::getHandle);
  }

  @Test
  void endsRemoteSessionWhenADevToolsDriverFailsTheBiDiCheckInItsConstructor()
      throws MalformedURLException {
    RecordingRemoteEnd remoteEnd = new RecordingRemoteEnd(Map.of());

    assertThatExceptionOfType(SessionNotCreatedException.class)
        .isThrownBy(() -> new DevToolsRemoteWebDriver(remoteEnd.executor(), bidiRequested()));

    assertThat(remoteEnd.events).startsWith("POST", "DELETE", "close");
  }

  private static Capabilities bidiRequested() {
    return new ImmutableCapabilities("webSocketUrl", true);
  }

  // Answers the new session request with the given capabilities and every other command with a
  // null value, recording each request and the close
  private static final class RecordingRemoteEnd implements HttpClient {
    private final List<String> events = new ArrayList<>();
    private final Map<String, Object> returnedCapabilities;

    private RecordingRemoteEnd(Map<String, Object> returnedCapabilities) {
      this.returnedCapabilities = returnedCapabilities;
    }

    private CommandExecutor executor() throws MalformedURLException {
      return new HttpCommandExecutor(this, new URL("http://localhost:4444/"));
    }

    @Override
    public HttpResponse execute(HttpRequest request) {
      // Like the JDK client, an interrupted thread cannot send a request
      if (Thread.currentThread().isInterrupted()) {
        throw new UncheckedIOException(new InterruptedIOException("Request interrupted"));
      }
      events.add(request.getMethod().name());
      return request.getMethod() == HttpMethod.POST
          ? newSessionResponse(returnedCapabilities)
          : new HttpResponse()
              .setStatus(200)
              .setContent(Contents.asJson(singletonMap("value", null)));
    }

    @Override
    public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
      throw new UnsupportedOperationException("Not a WebSocket client");
    }

    @Override
    public void close() {
      events.add("close");
    }
  }

  // A WebSocket client whose connection is always refused
  private static final class UnreachableWebSocket implements HttpClient {
    private final UncheckedIOException failure =
        new UncheckedIOException(new ConnectException("Connection refused"));
    private final @Nullable RuntimeException closeFailure;
    private boolean closed;

    private UnreachableWebSocket(@Nullable RuntimeException closeFailure) {
      this.closeFailure = closeFailure;
    }

    @Override
    public HttpResponse execute(HttpRequest request) {
      throw new UnsupportedOperationException("Not an HTTP client");
    }

    @Override
    public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
      throw failure;
    }

    @Override
    public void close() {
      closed = true;
      if (closeFailure != null) {
        throw closeFailure;
      }
    }
  }

  // A WebSocket client whose handshake is interrupted; like the JDK client, it restores the
  // interrupt before throwing
  private static final class InterruptedWebSocket implements HttpClient {
    @Override
    public HttpResponse execute(HttpRequest request) {
      throw new UnsupportedOperationException("Not an HTTP client");
    }

    @Override
    public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
      Thread.currentThread().interrupt();
      throw new UncheckedIOException(new InterruptedIOException("Handshake interrupted"));
    }
  }

  // Like ChromiumDriver, assigns its DevTools only after the RemoteWebDriver constructor returns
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
