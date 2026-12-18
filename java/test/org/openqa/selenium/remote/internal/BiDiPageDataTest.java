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

package org.openqa.selenium.remote.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.bidi.BiDi;
import org.openqa.selenium.bidi.Connection;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;
import org.openqa.selenium.remote.http.Message;
import org.openqa.selenium.remote.http.TextMessage;
import org.openqa.selenium.remote.http.WebSocket;

@Tag("UnitTests")
class BiDiPageDataTest {

  private static final Json JSON = new Json();
  private static final byte[] PNG = {1, 2, 3};

  private final List<Map<String, Object>> sent = new ArrayList<>();
  private final Trace trace = new Trace("chrome", "linux", 1_000);
  private WebSocket.Listener browser;
  private int subscriptions;

  // A remote end that answers the commands the recorder sends, as a browser would.
  private BiDi connect() {
    WebSocket socket =
        new WebSocket() {
          @Override
          public WebSocket send(Message message) {
            Map<String, Object> frame = JSON.toType(((TextMessage) message).text(), Json.MAP_TYPE);
            sent.add(frame);
            respond(frame);
            return this;
          }

          @Override
          public void close() {}
        };
    Connection connection =
        new Connection(
            new HttpClient() {
              @Override
              public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
                browser = listener;
                return socket;
              }

              @Override
              public HttpResponse execute(HttpRequest request) {
                throw new UnsupportedOperationException("execute");
              }
            },
            "ws://localhost:4444/session/1/se/bidi");
    return new BiDi(connection, Duration.ofSeconds(5));
  }

  private void respond(Map<String, Object> frame) {
    Object result;
    switch ((String) frame.get("method")) {
      case "session.subscribe":
        result = Map.of("subscription", "sub-" + (++subscriptions));
        break;
      case "browsingContext.getTree":
        result = Map.of("contexts", List.of(Map.of("context", "tab-1", "children", List.of())));
        break;
      case "browsingContext.captureScreenshot":
        result = Map.of("data", Base64.getEncoder().encodeToString(PNG));
        break;
      default:
        result = Map.of();
    }
    browser.onText(JSON.toJson(Map.of("type", "success", "id", frame.get("id"), "result", result)));
  }

  private void event(String method, Map<String, Object> params) {
    browser.onText(JSON.toJson(Map.of("type", "event", "method", method, "params", params)));
  }

  private List<Object> methods() {
    List<Object> methods = new ArrayList<>();
    sent.forEach(frame -> methods.add(frame.get("method")));
    return methods;
  }

  @Test
  void capturesTheTopLevelPageOfTheSession() {
    BiDiPageData page = BiDiPageData.start(connect(), trace);

    assertThat(page.screenshot()).isEqualTo(PNG);
    assertThat(sent.get(sent.size() - 1))
        .containsEntry("method", "browsingContext.captureScreenshot")
        .containsEntry("params", Map.of("context", "tab-1"));
  }

  @Test
  void capturesTheWindowTheSessionSwitchedTo() {
    BiDiPageData page = BiDiPageData.start(connect(), trace);

    page.switchedTo("tab-2");
    page.screenshot();

    assertThat(sent.get(sent.size() - 1).get("params")).isEqualTo(Map.of("context", "tab-2"));
  }

  @Test
  void recordsConsoleMessages() {
    BiDiPageData.start(connect(), trace);

    event(
        "log.entryAdded",
        Map.of(
            "type", "console",
            "method", "warn",
            "level", "warn",
            "text", "careful",
            "timestamp", 1_200,
            "source", Map.of("realm", "r1"),
            "stackTrace",
                Map.of(
                    "callFrames",
                    List.of(
                        Map.of(
                            "url",
                            "https://example.com/app.js",
                            "functionName",
                            "",
                            "lineNumber",
                            4,
                            "columnNumber",
                            2)))));

    awaitUntil(() -> trace.console().size() == 1);
    Trace.Console message = trace.console().get(0);
    assertThat(message.type).isEqualTo("warning");
    assertThat(message.text).isEqualTo("careful");
    assertThat(message.url).isEqualTo("https://example.com/app.js");
    assertThat(message.line).isEqualTo(4);
    assertThat(message.time).isEqualTo(1_200);
  }

  @Test
  void recordsJavaScriptErrorsAsErrors() {
    BiDiPageData.start(connect(), trace);

    event(
        "log.entryAdded",
        Map.of(
            "type",
            "javascript",
            "level",
            "error",
            "text",
            "boom",
            "timestamp",
            1_300,
            "source",
            Map.of("realm", "r1")));

    awaitUntil(() -> trace.console().size() == 1);
    assertThat(trace.console().get(0).type).isEqualTo("error");
  }

  @Test
  void recordsResponsesWithSecretHeadersHidden() {
    BiDiPageData.start(connect(), trace);

    event(
        "network.responseCompleted",
        Map.of(
            "context",
            "tab-1",
            "isBlocked",
            false,
            "redirectCount",
            0,
            "timestamp",
            1_500,
            "request",
            Map.of(
                "request", "req-1",
                "url", "https://user:pw@example.com/",
                "method", "GET",
                "headers", List.of(header("Cookie", "sid=1"), header("Accept", "text/html")),
                "timings", Map.of("requestTime", 100.0, "responseEnd", 130.0)),
            "response",
            Map.of(
                "url",
                "https://example.com/",
                "status",
                200,
                "statusText",
                "OK",
                "headers",
                List.of(header("Set-Cookie", "sid=2")),
                "mimeType",
                "text/html",
                "bytesReceived",
                512)));

    awaitUntil(() -> trace.network().size() == 1);
    Trace.Response response = trace.network().get(0);
    assertThat(response.url).isEqualTo("https://example.com/");
    assertThat(response.status).isEqualTo(200);
    assertThat(response.requestHeaders)
        .containsExactly(Map.entry("Cookie", Redaction.HIDDEN), Map.entry("Accept", "text/html"));
    assertThat(response.responseHeaders).containsExactly(Map.entry("Set-Cookie", Redaction.HIDDEN));
    assertThat(response.duration).isEqualTo(30);
    assertThat(response.startTime).isEqualTo(1_470);
  }

  @Test
  void unsubscribesWhenStopped() {
    BiDiPageData page = BiDiPageData.start(connect(), trace);

    page.stop();

    assertThat(methods()).contains("session.unsubscribe");
  }

  // Events reach listeners on another thread.
  private static void awaitUntil(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("waiting for an event").isLessThan(deadline);
      Thread.onSpinWait();
    }
  }

  private static Map<String, Object> header(String name, String value) {
    return Map.of("name", name, "value", Map.of("type", "string", "value", value));
  }
}
