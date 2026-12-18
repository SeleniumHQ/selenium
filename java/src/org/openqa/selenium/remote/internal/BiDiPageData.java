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

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;
import org.openqa.selenium.bidi.BiDi;
import org.openqa.selenium.bidi.Command;
import org.openqa.selenium.bidi.Event;

/**
 * Page data for a recorded session, taken from the session's bidirectional connection: console
 * messages, network responses and screenshots of the window the session works in.
 *
 * <p>The recorder subscribes on its own, next to any listeners of the user. Known limitation:
 * clearing listeners by event, as {@code LogInspector.close()} does, unsubscribes by event name, so
 * the browser also ends the recorder's subscription to that event.
 */
public final class BiDiPageData implements TraceRecorder.Page {

  private static final Logger LOG = Logger.getLogger(BiDiPageData.class.getName());

  private final BiDi bidi;
  private final Trace trace;
  private final List<String> subscriptions = new ArrayList<>();
  // Window handles are browsing context ids, so switching windows names the context to capture.
  private volatile @Nullable String context;

  private BiDiPageData(BiDi bidi, Trace trace) {
    this.bidi = bidi;
    this.trace = trace;
  }

  public static BiDiPageData start(BiDi bidi, Trace trace) {
    BiDiPageData page = new BiDiPageData(bidi, trace);
    page.context = page.topLevelContext();
    page.subscriptions.add(
        bidi.addListener(new Event<>("log.entryAdded", params -> params), page::console));
    page.subscriptions.add(
        bidi.addListener(
            new Event<>("network.responseCompleted", params -> params), page::response));
    return page;
  }

  public void switchedTo(String context) {
    this.context = context;
  }

  @Override
  public byte @Nullable [] screenshot() {
    String current = context;
    if (current == null) {
      return null;
    }
    try {
      Object data =
          bidi.send(
              new Command<>(
                  "browsingContext.captureScreenshot",
                  Map.of("context", current),
                  result -> result instanceof Map ? ((Map<?, ?>) result).get("data") : null));
      return data instanceof String ? Base64.getMimeDecoder().decode((String) data) : null;
    } catch (RuntimeException e) {
      // The window may have been closed by the step; the step stays without a screenshot.
      LOG.log(Level.FINE, "Could not take a screenshot for the trace", e);
      return null;
    }
  }

  public void stop() {
    for (String id : subscriptions) {
      try {
        bidi.removeListener(id);
      } catch (RuntimeException e) {
        LOG.log(Level.FINE, "Could not unsubscribe the trace recorder", e);
      }
    }
    subscriptions.clear();
  }

  private @Nullable String topLevelContext() {
    try {
      Object contexts =
          bidi.send(
              new Command<>(
                  "browsingContext.getTree",
                  Map.of("maxDepth", 0),
                  result -> result instanceof Map ? ((Map<?, ?>) result).get("contexts") : null));
      if (contexts instanceof List && !((List<?>) contexts).isEmpty()) {
        Object first = ((List<?>) contexts).get(0);
        return first instanceof Map ? string(((Map<?, ?>) first).get("context")) : null;
      }
    } catch (RuntimeException e) {
      LOG.log(Level.FINE, "Could not find the window of the session", e);
    }
    return null;
  }

  private void console(Map<String, Object> entry) {
    String type =
        "console".equals(entry.get("type")) ? consoleType(string(entry.get("method"))) : "error";
    String url = null;
    long line = 0;
    long column = 0;
    Object stack = entry.get("stackTrace");
    if (stack instanceof Map) {
      Object frames = ((Map<?, ?>) stack).get("callFrames");
      if (frames instanceof List && !((List<?>) frames).isEmpty()) {
        Map<?, ?> top = (Map<?, ?>) ((List<?>) frames).get(0);
        url = Redaction.url(String.valueOf(top.get("url")));
        line = number(top.get("lineNumber"));
        column = number(top.get("columnNumber"));
      }
    }
    trace.console(
        type, String.valueOf(entry.get("text")), url, line, column, number(entry.get("timestamp")));
  }

  // Playwright names console types after the console method, except warn, which it calls warning.
  private static String consoleType(@Nullable String method) {
    if (method == null) {
      return "log";
    }
    return "warn".equals(method) ? "warning" : method;
  }

  private void response(Map<String, Object> event) {
    Map<?, ?> request = map(event.get("request"));
    Map<?, ?> response = map(event.get("response"));
    Map<?, ?> timings = map(request.get("timings"));
    long duration =
        Math.max(0, number(timings.get("responseEnd")) - number(timings.get("requestTime")));
    trace.network(
        new Trace.Response(
            String.valueOf(request.get("method")),
            Redaction.url(String.valueOf(response.get("url"))),
            number(response.get("status")),
            String.valueOf(response.get("statusText")),
            Redaction.headers(headers(request.get("headers"))),
            Redaction.headers(headers(response.get("headers"))),
            String.valueOf(response.get("mimeType")),
            number(response.get("bytesReceived")),
            number(event.get("timestamp")) - duration,
            duration));
  }

  private static List<Map.Entry<String, String>> headers(@Nullable Object raw) {
    List<Map.Entry<String, String>> headers = new ArrayList<>();
    if (raw instanceof List) {
      for (Object header : (List<?>) raw) {
        Map<?, ?> fields = map(header);
        // Binary header values have no text form worth keeping in a trace.
        Map<?, ?> value = map(fields.get("value"));
        if (fields.get("name") != null && "string".equals(value.get("type"))) {
          headers.add(
              Map.entry(String.valueOf(fields.get("name")), String.valueOf(value.get("value"))));
        }
      }
    }
    return headers;
  }

  private static Map<?, ?> map(@Nullable Object value) {
    return value instanceof Map ? (Map<?, ?>) value : Map.of();
  }

  private static long number(@Nullable Object value) {
    return value instanceof Number ? Math.round(((Number) value).doubleValue()) : 0;
  }

  private static @Nullable String string(@Nullable Object value) {
    return value instanceof String ? (String) value : null;
  }
}
