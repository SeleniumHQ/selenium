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

package org.openqa.selenium.bidi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.By;
import org.openqa.selenium.bidi.module.LogInspector;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.remote.AbstractDriverOptions;
import org.openqa.selenium.testing.JupiterTestBase;
import org.openqa.selenium.testing.NoDriverBeforeTest;
import org.openqa.selenium.testing.drivers.Browser;
import org.openqa.selenium.testing.drivers.WebDriverBuilder;

class TraceRecordingTest extends JupiterTestBase {

  @TempDir Path tempDir;

  @Test
  @NoDriverBeforeTest
  void recordsStepsScreenshotsConsoleAndNetwork() throws Exception {
    Path trace = traceFile();
    AbstractDriverOptions<?> options =
        ((AbstractDriverOptions<?>) Browser.detect().getCapabilities())
            .enableTraceRecording(trace.toString());
    localDriver = new WebDriverBuilder().get(options);

    localDriver.get(pages.formPage);
    localDriver.findElement(By.id("working")).sendKeys("Selenium");
    localDriver.findElement(By.id("checky")).click();
    localDriver.get(appServer.whereIs("bidi/logEntryAdded.html"));
    // The user's own BiDi listeners work alongside the recorder's.
    CompletableFuture<String> logged = new CompletableFuture<>();
    try (LogInspector inspector = new LogInspector(localDriver)) {
      inspector.onConsoleEntry(entry -> logged.complete(entry.getText()));
      localDriver.findElement(By.id("consoleLog")).click();
      assertThat(logged.get(5, TimeUnit.SECONDS)).isEqualTo("Hello, world!");
      localDriver.findElement(By.id("consoleError")).click();
    }
    localDriver.quit();
    localDriver = null;

    try (ZipFile zip = new ZipFile(trace.toFile())) {
      List<Map<String, Object>> events = lines(zip, "trace.trace");
      assertThat(events.get(0))
          .containsEntry("type", "context-options")
          .containsEntry("sdkLanguage", "java");

      List<Map<String, Object>> steps = ofType(events, "before");
      assertThat(steps)
          .extracting(step -> step.get("title"))
          .contains("WebDriver.get", "WebElement.sendKeys", "WebElement.click", "WebDriver.quit");
      assertThat(steps.get(0).get("stack").toString()).contains("TraceRecordingTest.java");

      List<Map<String, Object>> frames = ofType(events, "screencast-frame");
      assertThat(frames).isNotEmpty();
      for (Map<String, Object> frame : frames) {
        ZipEntry image = zip.getEntry("resources/" + frame.get("sha1"));
        assertThat(image).as("screenshot %s", frame.get("sha1")).isNotNull();
        assertThat(image.getSize()).isPositive();
      }

      assertThat(ofType(events, "console"))
          .extracting(event -> event.get("text"))
          .contains("Hello, world!", "I am console error");

      assertThat(lines(zip, "trace.network"))
          .extracting(entry -> entry.get("snapshot").toString())
          .anyMatch(snapshot -> snapshot.contains("logEntryAdded.html"));
    }
  }

  // SELENIUM_TRACE_DIR keeps the trace after the test, to open it in a viewer.
  private Path traceFile() {
    String dir = System.getenv("SELENIUM_TRACE_DIR");
    Path parent = dir == null || dir.isEmpty() ? tempDir : Path.of(dir);
    String where = Boolean.getBoolean("selenium.browser.remote") ? "-remote" : "";
    Path trace = parent.resolve("TraceRecordingTest-" + Browser.detect() + where + ".zip");
    // A trace left by an earlier run must not pass for this one.
    try {
      Files.deleteIfExists(trace);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return trace.toAbsolutePath();
  }

  private static List<Map<String, Object>> ofType(List<Map<String, Object>> events, String type) {
    return events.stream()
        .filter(event -> type.equals(event.get("type")))
        .collect(Collectors.toList());
  }

  private static List<Map<String, Object>> lines(ZipFile zip, String name) throws IOException {
    ZipEntry entry = zip.getEntry(name);
    assertThat(entry).as(name).isNotNull();
    String content;
    try (InputStream in = zip.getInputStream(entry)) {
      content = new String(in.readAllBytes(), UTF_8);
    }
    List<Map<String, Object>> lines = new ArrayList<>();
    for (String line : content.split("\n")) {
      if (!line.isBlank()) {
        lines.add(new Json().toType(line, Json.MAP_TYPE));
      }
    }
    return lines;
  }
}
