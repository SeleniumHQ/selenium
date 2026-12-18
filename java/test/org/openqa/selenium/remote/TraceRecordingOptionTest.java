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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.openqa.selenium.ImmutableCapabilities;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.chrome.ElectronOptions;
import org.openqa.selenium.edge.EdgeOptions;
import org.openqa.selenium.firefox.FirefoxOptions;
import org.openqa.selenium.ie.InternetExplorerOptions;
import org.openqa.selenium.safari.SafariOptions;

@Tag("UnitTests")
class TraceRecordingOptionTest {

  static Stream<Supplier<AbstractDriverOptions<?>>> options() {
    return Stream.<Supplier<AbstractDriverOptions<?>>>of(
        () -> new ChromeOptions(),
        () -> new EdgeOptions(),
        () -> new ElectronOptions(new File("electron")),
        () -> new FirefoxOptions(),
        () -> new InternetExplorerOptions(),
        () -> new SafariOptions());
  }

  @ParameterizedTest
  @MethodSource("options")
  void isNotACapability(Supplier<AbstractDriverOptions<?>> options) {
    AbstractDriverOptions<?> recording = options.get().enableTraceRecording("/traces/run.zip");

    assertThat(recording.asMap().toString()).doesNotContain("/traces/run.zip");
    assertThat(recording).isEqualTo(options.get());
  }

  @ParameterizedTest
  @MethodSource("options")
  void survivesMergingOtherCapabilities(Supplier<AbstractDriverOptions<?>> options) {
    AbstractDriverOptions<?> recording = options.get().enableTraceRecording("/traces/run.zip");

    AbstractDriverOptions<?> merged =
        (AbstractDriverOptions<?>) recording.merge(new ImmutableCapabilities("se:name", "x"));

    assertThat(merged.getTraceRecordingPath()).isEqualTo("/traces/run.zip");
  }

  @ParameterizedTest
  @MethodSource("options")
  void isTakenFromTheMergedOptions(Supplier<AbstractDriverOptions<?>> options) {
    AbstractDriverOptions<?> recording = options.get().enableTraceRecording("/traces/run.zip");

    AbstractDriverOptions<?> merged = (AbstractDriverOptions<?>) options.get().merge(recording);

    assertThat(merged.getTraceRecordingPath()).isEqualTo("/traces/run.zip");
  }
}
