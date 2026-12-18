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
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.json.Json;

@Tag("UnitTests")
class TraceArchiveTest {

  private static final Json JSON = new Json();

  // A 2x1 PNG: the archive reads the size from the IHDR chunk.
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

  private Trace sampleTrace() {
    Trace trace = new Trace("chrome", "linux", 1_000L);
    Trace.Step navigate =
        trace.startStep(
            "WebDriver.get",
            Map.of("url", "https://example.com"),
            new Trace.Location("/src/ExampleTest.java", 42, "opensPage"),
            1_010L);
    navigate.screenshot(PNG, 1_060L);
    navigate.end(1_050L, null);
    Trace.Step click = trace.startStep("WebElement.click", Map.of(), null, 1_100L);
    click.end(1_120L, "no such element: Unable to locate element");
    trace.console("log", "hello", "https://example.com/app.js", 3, 7, 1_070L);
    trace.network(
        new Trace.Response(
            "GET",
            "https://example.com/",
            200,
            "OK",
            List.of(Map.entry("Accept", "text/html")),
            List.of(Map.entry("Content-Type", "text/html")),
            "text/html",
            512,
            1_020L,
            30));
    return trace;
  }

  @Test
  void writesSchemaVersion8ContextOptionsFirst() throws IOException {
    Path archive = dir.resolve("trace.zip");
    TraceArchive.write(sampleTrace(), archive);

    List<Map<String, Object>> events = events(archive, "trace.trace");
    Map<String, Object> first = events.get(0);
    assertThat(first)
        .containsEntry("type", "context-options")
        .containsEntry("version", 8L)
        .containsEntry("browserName", "chrome")
        .containsEntry("platform", "linux")
        .containsEntry("sdkLanguage", "java")
        .containsEntry("wallTime", 1_000L)
        .containsEntry("monotonicTime", 0L);
  }

  @Test
  void writesStepsAsBeforeAndAfterEventsWithTheCallerLocation() throws IOException {
    Path archive = dir.resolve("trace.zip");
    TraceArchive.write(sampleTrace(), archive);

    List<Map<String, Object>> events = events(archive, "trace.trace");
    Map<String, Object> before = find(events, "before", "call@1");
    assertThat(before)
        .containsEntry("title", "WebDriver.get")
        .containsEntry("startTime", 10L)
        .containsEntry("params", Map.of("url", "https://example.com"))
        .containsEntry(
            "stack",
            List.of(Map.of("file", "/src/ExampleTest.java", "line", 42L, "function", "opensPage")));
    assertThat(find(events, "after", "call@1")).containsEntry("endTime", 50L);
    assertThat(find(events, "after", "call@2"))
        .containsEntry(
            "error",
            Map.of("name", "Error", "message", "no such element: Unable to locate element"));
  }

  @Test
  void storesScreenshotsAsResourcesReferencedByScreencastFrames() throws IOException {
    Path archive = dir.resolve("trace.zip");
    TraceArchive.write(sampleTrace(), archive);

    Map<String, Object> frame =
        events(archive, "trace.trace").stream()
            .filter(e -> "screencast-frame".equals(e.get("type")))
            .findFirst()
            .orElseThrow();
    assertThat(frame).containsEntry("width", 2L).containsEntry("height", 1L);
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      ZipEntry resource = zip.getEntry("resources/" + frame.get("sha1"));
      assertThat(resource).isNotNull();
      try (InputStream in = zip.getInputStream(resource)) {
        assertThat(in.readAllBytes()).isEqualTo(PNG);
      }
    }
  }

  @Test
  void writesConsoleMessagesAndNetworkResponses() throws IOException {
    Path archive = dir.resolve("trace.zip");
    TraceArchive.write(sampleTrace(), archive);

    Map<String, Object> console =
        events(archive, "trace.trace").stream()
            .filter(e -> "console".equals(e.get("type")))
            .findFirst()
            .orElseThrow();
    assertThat(console).containsEntry("messageType", "log").containsEntry("text", "hello");

    Map<String, Object> snapshot = events(archive, "trace.network").get(0);
    assertThat(snapshot).containsEntry("type", "resource-snapshot");
    @SuppressWarnings("unchecked")
    Map<String, Object> har = (Map<String, Object>) snapshot.get("snapshot");
    assertThat(har).containsEntry("startedDateTime", "1970-01-01T00:00:01.020Z");
    assertThat(har.get("response").toString()).contains("status=200");
  }

  @Test
  void overwritesAnExistingArchive() throws IOException {
    Path archive = dir.resolve("trace.zip");
    Files.writeString(archive, "old");

    TraceArchive.write(sampleTrace(), archive);

    assertThat(events(archive, "trace.trace")).isNotEmpty();
  }

  private static Map<String, Object> find(
      List<Map<String, Object>> events, String type, String callId) {
    Optional<Map<String, Object>> event =
        events.stream()
            .filter(e -> type.equals(e.get("type")) && callId.equals(e.get("callId")))
            .findFirst();
    assertThat(event).as("%s event for %s", type, callId).isPresent();
    return event.get();
  }

  private static List<Map<String, Object>> events(Path archive, String name) throws IOException {
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      ZipEntry entry = zip.getEntry(name);
      assertThat(entry).as(name).isNotNull();
      String text;
      try (InputStream in = zip.getInputStream(entry)) {
        text = new String(in.readAllBytes(), UTF_8);
      }
      List<Map<String, Object>> events = new ArrayList<>();
      for (String line : text.split("\n")) {
        if (!line.isBlank()) {
          events.add(JSON.toType(line, Json.MAP_TYPE));
        }
      }
      return events;
    }
  }
}
