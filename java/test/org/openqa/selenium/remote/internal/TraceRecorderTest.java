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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTests")
class TraceRecorderTest {

  private static final String DRIVER = "org.openqa.selenium.remote.RemoteWebDriver";
  private static final String ELEMENT = "org.openqa.selenium.remote.RemoteWebElement";
  private static final String SELECT = "org.openqa.selenium.support.ui.Select";
  private static final byte[] PNG = {1, 2, 3};

  private final AtomicLong clock = new AtomicLong(1_000);
  private final List<Long> screenshots = new ArrayList<>();
  private final Trace trace = new Trace("chrome", "linux", 1_000);
  private final TraceRecorder recorder =
      new TraceRecorder(
          trace,
          () -> {
            screenshots.add(clock.get());
            return PNG;
          },
          clock::get);

  private static Optional<ApiCall> call(int line, String... classAndMethod) {
    List<StackTraceElement> frames = new ArrayList<>();
    frames.add(new StackTraceElement(DRIVER, "execute", null, -1));
    for (int i = 0; i < classAndMethod.length; i += 2) {
      frames.add(new StackTraceElement(classAndMethod[i], classAndMethod[i + 1], null, -1));
    }
    frames.add(new StackTraceElement("com.example.Checkout", "pays", "Checkout.java", line));
    return ApiCall.from(frames);
  }

  private void command(Optional<ApiCall> call, Map<String, ?> params, String error) {
    recorder.beforeCommand(call, params);
    clock.addAndGet(10);
    recorder.afterCommand(error);
    clock.addAndGet(5);
  }

  @Test
  void recordsACallAsOneStepWithAScreenshotWhenItEnds() {
    command(call(10, ELEMENT, "click"), Map.of(), null);

    List<Trace.Step> steps = trace.steps();
    assertThat(steps).hasSize(1);
    assertThat(steps.get(0).name()).isEqualTo("WebElement.click");
    assertThat(steps.get(0).startTime()).isEqualTo(1_000);
    assertThat(steps.get(0).endTime()).isEqualTo(1_010);
    assertThat(steps.get(0).screenshotPng()).isEqualTo(PNG);
    assertThat(screenshots).containsExactly(1_010L);
  }

  @Test
  void leavesOutCallsThatOnlyReadState() {
    command(call(10, DRIVER, "getTitle"), Map.of(), null);

    assertThat(trace.steps()).isEmpty();
    assertThat(screenshots).isEmpty();
  }

  @Test
  void leavesOutCommandsWithoutUserCode() {
    command(Optional.empty(), Map.of(), null);

    assertThat(trace.steps()).isEmpty();
  }

  @Test
  void groupsTheCommandsOfAHelperIntoOneStep() {
    command(call(20, DRIVER, "findElements", SELECT, "selectByVisibleText"), Map.of(), null);
    command(call(20, ELEMENT, "click", SELECT, "selectByVisibleText"), Map.of(), null);
    assertThat(screenshots).as("taken when the helper ends").isEmpty();

    command(call(21, ELEMENT, "click"), Map.of(), null);

    List<Trace.Step> steps = trace.steps();
    assertThat(steps)
        .extracting(Trace.Step::name)
        .containsExactly("Select.selectByVisibleText", "WebElement.click");
    assertThat(steps.get(0).endTime()).isEqualTo(1_025);
    assertThat(screenshots).hasSize(2);
  }

  @Test
  void endsAnOpenHelperStepOnRequest() {
    command(call(20, ELEMENT, "click", SELECT, "selectByIndex"), Map.of(), null);

    recorder.endOpenStep();

    assertThat(trace.steps().get(0).screenshotPng()).isEqualTo(PNG);
  }

  @Test
  void takesNoScreenshotAfterLookupsOrQuitting() {
    command(call(10, DRIVER, "findElement"), Map.of(), null);
    command(call(11, DRIVER, "quit"), Map.of(), null);

    assertThat(trace.steps())
        .extracting(Trace.Step::name)
        .containsExactly("WebDriver.findElement", "WebDriver.quit");
    assertThat(screenshots).isEmpty();
  }

  @Test
  void recordsTheErrorOfAFailedCall() {
    command(call(10, ELEMENT, "click"), Map.of(), "element not interactable");

    assertThat(trace.steps().get(0).error()).isEqualTo("element not interactable");
  }

  @Test
  void redactsTheArgumentsOfAStep() {
    command(
        call(10, DRIVER + "$RemoteWebDriverOptions", "addCookie"),
        Map.of("cookie", Map.of("name", "sid", "value", "s3cr3t")),
        null);

    assertThat(trace.steps().get(0).params())
        .containsEntry("cookie", Map.of("name", "sid", "value", Redaction.HIDDEN));
  }
}
