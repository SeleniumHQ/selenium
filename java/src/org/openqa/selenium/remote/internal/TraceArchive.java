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

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.json.JsonOutput;

/**
 * Writes a {@link Trace} as a Playwright trace archive: {@code trace.trace} and {@code
 * trace.network} (one JSON object per line) and the screenshots in {@code resources/}.
 */
public final class TraceArchive {

  /**
   * The newest schema that every target viewer reads: Playwright upgrades older schemas when it
   * loads them, and the Vibium record player accepts versions 6 to 8 only.
   */
  static final int SCHEMA_VERSION = 8;

  private static final Json JSON = new Json();
  private static final int MAX_INLINE_JSON = 4096;
  private static final int DEFAULT_WIDTH = 1280;
  private static final int DEFAULT_HEIGHT = 720;
  private static final DateTimeFormatter HAR_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private TraceArchive() {}

  public static void write(Trace trace, Path archive) throws IOException {
    Path parent = archive.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    String pageId = "page@1";
    List<Timed> timeline = new ArrayList<>();
    int width = DEFAULT_WIDTH;
    int height = DEFAULT_HEIGHT;
    boolean viewportKnown = false;

    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
      List<Trace.Step> steps = trace.steps();
      for (int i = 0; i < steps.size(); i++) {
        Trace.Step step = steps.get(i);
        String callId = "call@" + (i + 1);
        long start = relative(trace, step.startTime());
        long end = relative(trace, step.endTime());
        timeline.add(new Timed(start, before(callId, start, pageId, step)));
        timeline.add(new Timed(end, after(callId, end, step)));

        byte[] png = step.screenshotPng();
        if (png != null) {
          // Viewers look frames up as resources/<sha1>; the name only has to be unique in the
          // archive and keep an extension that tells the image type.
          String resource = "page-1-" + (i + 1) + ".png";
          zip.putNextEntry(new ZipEntry("resources/" + resource));
          zip.write(png);
          zip.closeEntry();
          int[] size = pngSize(png);
          if (size[0] > 0 && !viewportKnown) {
            width = size[0];
            height = size[1];
            viewportKnown = true;
          }
          long time = relative(trace, step.screenshotTime());
          Map<String, Object> frame = new LinkedHashMap<>();
          frame.put("type", "screencast-frame");
          frame.put("pageId", pageId);
          frame.put("sha1", resource);
          frame.put("width", size[0] > 0 ? size[0] : DEFAULT_WIDTH);
          frame.put("height", size[0] > 0 ? size[1] : DEFAULT_HEIGHT);
          frame.put("timestamp", time);
          timeline.add(new Timed(time, frame));
        }
      }

      for (Trace.Console message : trace.console()) {
        long time = relative(trace, message.time);
        Map<String, Object> location = new LinkedHashMap<>();
        location.put("url", message.url == null ? "" : message.url);
        location.put("lineNumber", message.line);
        location.put("columnNumber", message.column);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "console");
        event.put("time", time);
        event.put("pageId", pageId);
        event.put("messageType", message.type);
        event.put("text", message.text);
        event.put("location", location);
        timeline.add(new Timed(time, event));
      }

      // A stable sort keeps each before/after pair in order when they share a time.
      timeline.sort(Comparator.comparingLong(t -> t.time));
      StringBuilder events = new StringBuilder();
      line(events, contextOptions(trace, width, height));
      for (Timed timed : timeline) {
        line(events, timed.event);
      }
      putText(zip, "trace.trace", events);

      StringBuilder network = new StringBuilder();
      for (Trace.Response response : trace.network()) {
        line(network, resourceSnapshot(trace, pageId, response));
      }
      putText(zip, "trace.network", network);
    }
  }

  private static Map<String, Object> contextOptions(Trace trace, int width, int height) {
    Map<String, Object> options = new LinkedHashMap<>();
    options.put("version", SCHEMA_VERSION);
    options.put("type", "context-options");
    options.put("origin", "library");
    options.put("browserName", trace.browserName());
    options.put("platform", trace.platform());
    options.put("wallTime", trace.startTime());
    options.put("monotonicTime", 0);
    options.put("sdkLanguage", "java");
    options.put("contextId", "context@1");
    options.put("options", Map.of("viewport", Map.of("width", width, "height", height)));
    return options;
  }

  private static Map<String, Object> before(
      String callId, long start, String pageId, Trace.Step step) {
    String name = step.name();
    int dot = name.lastIndexOf('.');
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", "before");
    event.put("callId", callId);
    event.put("stepId", callId);
    event.put("startTime", start);
    event.put("title", name);
    event.put("class", dot > 0 ? name.substring(0, dot) : name);
    event.put("method", dot > 0 ? name.substring(dot + 1) : name);
    event.put("params", bounded(step.params()));
    event.put("pageId", pageId);
    Trace.Location location = step.location();
    if (location != null) {
      Map<String, Object> frame = new LinkedHashMap<>();
      frame.put("file", location.file());
      frame.put("line", location.line());
      frame.put("function", location.function());
      event.put("stack", List.of(frame));
    }
    return event;
  }

  private static Map<String, Object> after(String callId, long end, Trace.Step step) {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", "after");
    event.put("callId", callId);
    event.put("endTime", end);
    String error = step.error();
    if (error != null) {
      event.put("error", Map.of("name", "Error", "message", error));
    }
    return event;
  }

  private static Map<String, Object> resourceSnapshot(
      Trace trace, String pageId, Trace.Response response) {
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("method", response.method);
    request.put("url", response.url);
    request.put("httpVersion", "HTTP/1.1");
    request.put("cookies", List.of());
    request.put("headers", harHeaders(response.requestHeaders));
    request.put("queryString", List.of());
    request.put("headersSize", -1);
    request.put("bodySize", -1);

    Map<String, Object> received = new LinkedHashMap<>();
    received.put("status", response.status);
    received.put("statusText", response.statusText);
    received.put("httpVersion", "HTTP/1.1");
    received.put("cookies", List.of());
    received.put("headers", harHeaders(response.responseHeaders));
    received.put("content", Map.of("size", response.bodySize, "mimeType", response.mimeType));
    received.put("redirectURL", "");
    received.put("headersSize", -1);
    received.put("bodySize", response.bodySize);

    Map<String, Object> snapshot = new LinkedHashMap<>();
    snapshot.put("pageref", pageId);
    snapshot.put("startedDateTime", HAR_TIME.format(Instant.ofEpochMilli(response.startTime)));
    snapshot.put("time", response.duration);
    snapshot.put("_monotonicTime", relative(trace, response.startTime));
    snapshot.put("request", request);
    snapshot.put("response", received);
    snapshot.put("cache", Map.of());
    snapshot.put("timings", Map.of("send", -1, "wait", response.duration, "receive", -1));

    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", "resource-snapshot");
    event.put("snapshot", snapshot);
    return event;
  }

  private static List<Map<String, String>> harHeaders(List<Map.Entry<String, String>> headers) {
    return headers.stream()
        .map(header -> Map.of("name", header.getKey(), "value", header.getValue()))
        .collect(Collectors.toList());
  }

  /** Keeps large values, such as scripts, from bloating the trace. */
  private static Object bounded(Map<String, Object> params) {
    String text = toJson(params);
    return text.length() <= MAX_INLINE_JSON ? params : text.substring(0, MAX_INLINE_JSON) + "...";
  }

  /** Width and height from the IHDR chunk of a PNG, or zeros if it cannot be read. */
  static int[] pngSize(byte[] png) {
    if (png.length < 24 || png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
      return new int[] {0, 0};
    }
    return new int[] {readInt(png, 16), readInt(png, 20)};
  }

  private static int readInt(byte[] data, int offset) {
    return ((data[offset] & 0xff) << 24)
        | ((data[offset + 1] & 0xff) << 16)
        | ((data[offset + 2] & 0xff) << 8)
        | (data[offset + 3] & 0xff);
  }

  private static long relative(Trace trace, long time) {
    return Math.max(0, time - trace.startTime());
  }

  private static void line(StringBuilder out, Map<String, Object> event) {
    out.append(toJson(event)).append('\n');
  }

  private static String toJson(Object value) {
    StringBuilder json = new StringBuilder();
    try (JsonOutput out = JSON.newOutput(json).setPrettyPrint(false).writeClassName(false)) {
      out.write(value);
    }
    return json.toString();
  }

  private static void putText(ZipOutputStream zip, String name, CharSequence text)
      throws IOException {
    zip.putNextEntry(new ZipEntry(name));
    zip.write(text.toString().getBytes(UTF_8));
    zip.closeEntry();
  }

  private static final class Timed {
    final long time;
    final Map<String, Object> event;

    Timed(long time, Map<String, Object> event) {
      this.time = time;
      this.event = event;
    }
  }
}
