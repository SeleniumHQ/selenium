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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;
import org.openqa.selenium.remote.http.Message;
import org.openqa.selenium.remote.http.TextMessage;
import org.openqa.selenium.remote.http.WebSocket;

@Tag("UnitTests")
class RemoteWebDriverRecordingTest {

  private static final byte[] PNG = {
    (byte) 0x89,
    'P',
    'N',
    'G',
    '\r',
    '\n',
    0x1a,
    '\n',
    0,
    0,
    0,
    13,
    'I',
    'H',
    'D',
    'R',
    0,
    0,
    0,
    2,
    0,
    0,
    0,
    1,
    8,
    6,
    0,
    0,
    0
  };

  @TempDir Path dir;

  private final List<Command> sent = new ArrayList<>();
  private final List<Map<String, Object>> sentOverBiDi = new ArrayList<>();
  private @Nullable String webSocketUrl;

  // A remote end that answers the commands these tests send, with BiDi if webSocketUrl is set.
  private Response answer(Command command) {
    sent.add(command);
    Response response = new Response();
    response.setState("success");
    response.setSessionId("session-1");
    switch (command.getName()) {
      case DriverCommand.NEW_SESSION:
        Map<String, Object> returned = new HashMap<>();
        returned.put("browserName", "chrome");
        returned.put("platformName", "linux");
        if (webSocketUrl != null) {
          returned.put("webSocketUrl", webSocketUrl);
        }
        response.setValue(returned);
        break;
      case DriverCommand.SCREENSHOT:
        response.setValue(Base64.getEncoder().encodeToString(PNG));
        break;
      case DriverCommand.GET_TITLE:
        response.setValue("Example");
        break;
      default:
        response.setValue(null);
    }
    return response;
  }

  @Test
  void writesATraceWithTheStepsWhenTheSessionQuits() throws IOException {
    Path trace = dir.resolve("trace.zip");
    RemoteWebDriver driver =
        new RemoteWebDriver(
            this::answer, new ChromeOptions().enableTraceRecording(trace.toString()));

    driver.get("https://example.com");
    driver.getTitle();
    driver.quit();

    List<Map<String, Object>> events = events(trace);
    assertThat(events)
        .filteredOn(event -> "before".equals(event.get("type")))
        .extracting(event -> event.get("title"))
        .containsExactly("WebDriver.get", "WebDriver.quit");
    assertThat(events)
        .filteredOn(event -> "before".equals(event.get("type")))
        .first()
        .extracting(event -> event.get("stack"))
        .asString()
        .contains("file=RemoteWebDriverRecordingTest.java");
    assertThat(events).extracting(event -> event.get("type")).contains("screencast-frame");
  }

  private static List<Map<String, Object>> events(Path archive) throws IOException {
    List<Map<String, Object>> events = new ArrayList<>();
    for (String line : read(archive, "trace.trace").split("\n")) {
      events.add(new Json().toType(line, Json.MAP_TYPE));
    }
    return events;
  }

  @Test
  void capturesTheCurrentWindowOverBiDi() {
    webSocketUrl = "ws://localhost:4444/session/session-1/se/bidi";
    RemoteWebDriver driver =
        new RemoteWebDriver(
            this::answer,
            new ChromeOptions().enableTraceRecording(dir.resolve("trace.zip").toString()),
            config -> browserWithBiDi(),
            ClientConfig.defaultConfig());

    driver.get("https://example.com");
    driver.switchTo().window("tab-2");
    driver.quit();

    assertThat(sent).extracting(Command::getName).doesNotContain(DriverCommand.SCREENSHOT);
    assertThat(sentOverBiDi)
        .filteredOn(frame -> "browsingContext.captureScreenshot".equals(frame.get("method")))
        .extracting(frame -> frame.get("params"))
        .containsExactly(Map.of("context", "tab-1"), Map.of("context", "tab-2"));
  }

  private HttpClient browserWithBiDi() {
    Json json = new Json();
    WebSocket.Listener[] browser = new WebSocket.Listener[1];
    WebSocket socket =
        new WebSocket() {
          @Override
          public WebSocket send(Message message) {
            Map<String, Object> frame = json.toType(((TextMessage) message).text(), Json.MAP_TYPE);
            sentOverBiDi.add(frame);
            Object result;
            switch ((String) frame.get("method")) {
              case "session.subscribe":
                result = Map.of("subscription", "sub-" + sentOverBiDi.size());
                break;
              case "browsingContext.getTree":
                result = Map.of("contexts", List.of(Map.of("context", "tab-1")));
                break;
              case "browsingContext.captureScreenshot":
                result = Map.of("data", Base64.getEncoder().encodeToString(PNG));
                break;
              default:
                result = Map.of();
            }
            browser[0].onText(
                json.toJson(Map.of("type", "success", "id", frame.get("id"), "result", result)));
            return this;
          }

          @Override
          public void close() {}
        };
    return new HttpClient() {
      @Override
      public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
        browser[0] = listener;
        return socket;
      }

      @Override
      public HttpResponse execute(HttpRequest request) {
        throw new UnsupportedOperationException("execute");
      }
    };
  }

  @Test
  void asksForBiDiButDoesNotSendTheTracePath() {
    Path trace = dir.resolve("trace.zip");
    new RemoteWebDriver(this::answer, new ChromeOptions().enableTraceRecording(trace.toString()))
        .quit();

    Capabilities requested = requestedCapabilities();
    assertThat(requested.getCapability("webSocketUrl")).isEqualTo(true);
    assertThat(requested.asMap().toString()).doesNotContain(trace.toString());
  }

  @Test
  void recordsSessionsOnARemoteServer() {
    Path trace = dir.resolve("trace.zip");
    RemoteWebDriver driver =
        new RemoteWebDriver(
            this::answer,
            new ChromeOptions().enableTraceRecording(trace.toString()),
            ClientConfig.defaultConfig().baseUri(URI.create("http://grid.example.com:4444")));

    driver.quit();

    assertThat(trace).exists();
  }

  @Test
  void sendsNoExtraCommandsWithoutRecording() {
    RemoteWebDriver driver = new RemoteWebDriver(this::answer, new ChromeOptions());

    driver.get("https://example.com");
    driver.quit();

    assertThat(sent)
        .extracting(Command::getName)
        .containsExactly(DriverCommand.NEW_SESSION, DriverCommand.GET, DriverCommand.QUIT);
    assertThat(requestedCapabilities().getCapability("webSocketUrl")).isNull();
  }

  @Test
  void quittingSucceedsWhenTheTraceCannotBeWritten() throws IOException {
    Path blocked = dir.resolve("file");
    Files.writeString(blocked, "not a directory");
    RemoteWebDriver driver =
        new RemoteWebDriver(
            this::answer,
            new ChromeOptions().enableTraceRecording(blocked.resolve("trace.zip").toString()));

    driver.quit();

    assertThat(sent).extracting(Command::getName).contains(DriverCommand.QUIT);
  }

  private Capabilities requestedCapabilities() {
    @SuppressWarnings("unchecked")
    Collection<Capabilities> capabilities =
        (Collection<Capabilities>) sent.get(0).getParameters().get("capabilities");
    return capabilities.iterator().next();
  }

  private static String read(Path archive, String entry) throws IOException {
    try (ZipFile zip = new ZipFile(archive.toFile());
        InputStream in = zip.getInputStream(zip.getEntry(entry))) {
      return new String(in.readAllBytes(), UTF_8);
    }
  }
}
