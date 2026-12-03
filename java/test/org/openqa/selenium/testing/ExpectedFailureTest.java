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

package org.openqa.selenium.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openqa.selenium.Platform.ANY;
import static org.openqa.selenium.Platform.MAC;
import static org.openqa.selenium.Platform.WINDOWS;
import static org.openqa.selenium.testing.drivers.Browser.CHROME;
import static org.openqa.selenium.testing.drivers.Browser.FIREFOX;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

@ExpectedFailure(value = CHROME, platforms = ANY, reason = "class-level match")
class ExpectedFailureTest {
  private static final String BROWSER_VERSION_PROPERTY = "selenium.browser.version";

  @Test
  @ExpectedFailure(value = CHROME, platforms = ANY, reason = "browser match")
  void browserAliasMatches() {
    assertThat(ExpectedFailureMatcher.matches(annotation("browserAliasMatches"), CHROME)).isTrue();
  }

  @Test
  @ExpectedFailure(value = FIREFOX, platforms = ANY, reason = "browser match")
  void firefoxBrowserMatches() {
    assertThat(ExpectedFailureMatcher.matches(annotation("firefoxBrowserMatches"), FIREFOX))
        .isTrue();
  }

  @Test
  @ExpectedFailure(value = CHROME, platforms = WINDOWS, reason = "repeatable match")
  @ExpectedFailure(value = CHROME, platforms = MAC, reason = "repeatable match")
  void repeatedAnnotationsMatch() throws NoSuchMethodException {
    assertThat(
            getClass()
                .getDeclaredMethod("repeatedAnnotationsMatch")
                .getAnnotationsByType(ExpectedFailure.class))
        .hasSize(2);
  }

  @Test
  @ExpectedFailure(value = CHROME, platforms = WINDOWS, reason = "platform match", issue = "SE-123")
  void platformMismatchDoesNotMatch() {
    assertThat(
            ExpectedFailureMatcher.matches(annotation("platformMismatchDoesNotMatch"), CHROME, MAC))
        .isFalse();
  }

  @Test
  @ExpectedFailure(
      value = CHROME,
      platforms = ANY,
      minVersion = "149.0",
      maxVersion = "149.2",
      reason = "version match")
  void versionRangeMatches() {
    System.setProperty(BROWSER_VERSION_PROPERTY, "149.1");
    try {
      assertThat(ExpectedFailureMatcher.matches(annotation("versionRangeMatches"), CHROME))
          .isTrue();
    } finally {
      System.clearProperty(BROWSER_VERSION_PROPERTY);
    }
  }

  @Test
  @ExpectedFailure(value = CHROME, platforms = ANY, minVersion = "149.0", reason = "version match")
  void versionRangeRejectsMissingProperty() {
    assertThat(
            ExpectedFailureMatcher.matches(
                annotation("versionRangeRejectsMissingProperty"), CHROME))
        .isFalse();
  }

  @Test
  void versionRangesAreComparedNumerically() {
    assertThat(ExpectedFailureMatcher.compareVersions("149.1", "149.0")).isGreaterThan(0);
    assertThat(ExpectedFailureMatcher.compareVersions("148.12", "149.0")).isLessThan(0);
  }

  private ExpectedFailure annotation(String methodName) {
    try {
      Method method = getClass().getDeclaredMethod(methodName);
      return method.getAnnotation(ExpectedFailure.class);
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
  }
}
