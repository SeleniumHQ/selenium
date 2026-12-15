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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.util.AnnotationUtils;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.Platform;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.testing.drivers.Browser;

final class ExpectedFailureMatcher {
  private static final Pattern VERSION_PATTERN =
      Pattern.compile("^(\\d+(?:\\.\\d+)*)(?:b(\\d+))?$");

  private ExpectedFailureMatcher() {}

  static boolean matches(ExtensionContext context) {
    return matches(context, Optional.empty());
  }

  static Optional<ExpectedFailure> findMatch(ExtensionContext context) {
    return findMatch(context, Optional.empty());
  }

  static boolean matches(ExtensionContext context, Optional<Capabilities> capabilities) {
    return findMatch(context, capabilities).isPresent();
  }

  static Optional<ExpectedFailure> findMatch(
      ExtensionContext context, Optional<Capabilities> capabilities) {
    List<ExpectedFailure> annotations = new ArrayList<>();

    context
        .getTestClass()
        .ifPresent(testClass ->
            annotations.addAll(
                AnnotationUtils.findRepeatableAnnotations(testClass, ExpectedFailure.class)));

    context
        .getElement()
        .ifPresent(element ->
            annotations.addAll(
                AnnotationUtils.findRepeatableAnnotations(element, ExpectedFailure.class)));

    Browser currentBrowser = Browser.detect();
    if (currentBrowser == null) {
      return Optional.empty();
    }

    Optional<Platform> currentPlatform = capabilities.flatMap(ExpectedFailureMatcher::getPlatform);
    Optional<String> currentVersion =
        capabilities
            .map(Capabilities::getBrowserVersion)
            .filter(version -> version != null && !version.isBlank());

    if (TestUtilities.isLocal()) {
      if (currentPlatform.isEmpty()) {
        currentPlatform = Optional.of(Platform.getCurrent());
      }
      if (currentVersion.isEmpty()) {
        currentVersion =
            Optional.ofNullable(System.getProperty("selenium.browser.version"))
                .map(String::trim)
                .filter(version -> !version.isEmpty());
      }
    }

    Optional<Platform> matchingPlatform = currentPlatform;
    Optional<String> matchingVersion = currentVersion;
    return annotations.stream()
        .filter(failure -> matches(failure, currentBrowser, matchingPlatform, matchingVersion))
        .findFirst();
  }

  static boolean matches(ExpectedFailure failure, Browser currentBrowser) {
    return matches(
        failure,
        currentBrowser,
        Optional.of(Platform.getCurrent()),
        Optional.ofNullable(System.getProperty("selenium.browser.version")));
  }

  static boolean matches(
      ExpectedFailure failure, Browser currentBrowser, Platform currentPlatform) {
    return matches(
        failure,
        currentBrowser,
        Optional.of(currentPlatform),
        Optional.ofNullable(System.getProperty("selenium.browser.version")));
  }

  static boolean matches(
      ExpectedFailure failure,
      Browser currentBrowser,
      Optional<Platform> currentPlatform,
      Optional<String> currentVersion) {
    if (!currentBrowser.matches(failure.value())) {
      return false;
    }

    boolean platformMatches =
        Arrays.stream(failure.platforms())
            .anyMatch(platform -> {
              if (platform == Platform.ANY) {
                return true;
              }
              return currentPlatform.map(platform::is).orElse(false);
            });
    if (!platformMatches) {
      return false;
    }

    if (!failure.minVersion().isEmpty() || !failure.maxVersion().isEmpty()) {
      Optional<ParsedVersion> minVersion = parseVersion(failure.minVersion());
      Optional<ParsedVersion> maxVersion = parseVersion(failure.maxVersion());
      if ((!failure.minVersion().isEmpty() && minVersion.isEmpty())
          || (!failure.maxVersion().isEmpty() && maxVersion.isEmpty())) {
        throw new IllegalArgumentException(
            "Invalid @ExpectedFailure version range: minVersion="
                + failure.minVersion()
                + ", maxVersion="
                + failure.maxVersion());
      }
      Optional<ParsedVersion> parsedCurrentVersion =
          currentVersion.flatMap(ExpectedFailureMatcher::parseVersion);
      if (parsedCurrentVersion.isEmpty()) {
        return false;
      }
      if (minVersion.isPresent()
          && compareVersions(parsedCurrentVersion.get(), minVersion.get()) < 0) {
        return false;
      }
      if (maxVersion.isPresent()
          && compareVersions(parsedCurrentVersion.get(), maxVersion.get()) > 0) {
        return false;
      }
    }

    return true;
  }

  private static Optional<Platform> getPlatform(Capabilities capabilities) {
    try {
      return Optional.ofNullable(capabilities.getPlatformName())
          .filter(platform -> platform != Platform.ANY);
    } catch (WebDriverException e) {
      return Optional.empty();
    }
  }

  static int compareVersions(String left, String right) {
    ParsedVersion leftVersion =
        parseVersion(left)
            .orElseThrow(() -> new IllegalArgumentException("Invalid browser version: " + left));
    ParsedVersion rightVersion =
        parseVersion(right)
            .orElseThrow(() -> new IllegalArgumentException("Invalid browser version: " + right));
    return compareVersions(leftVersion, rightVersion);
  }

  private static int compareVersions(ParsedVersion left, ParsedVersion right) {
    int length = Math.max(left.parts.length, right.parts.length);
    for (int i = 0; i < length; i++) {
      int leftPart = i < left.parts.length ? left.parts[i] : 0;
      int rightPart = i < right.parts.length ? right.parts[i] : 0;
      int result = Integer.compare(leftPart, rightPart);
      if (result != 0) {
        return result;
      }
    }
    if (left.beta == null) {
      return right.beta == null ? 0 : 1;
    }
    if (right.beta == null) {
      return -1;
    }
    return Integer.compare(left.beta, right.beta);
  }

  private static Optional<ParsedVersion> parseVersion(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    Matcher matcher = VERSION_PATTERN.matcher(value);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    try {
      int[] parts =
          Arrays.stream(matcher.group(1).split("\\.")).mapToInt(Integer::parseInt).toArray();
      Integer beta = matcher.group(2) == null ? null : Integer.parseInt(matcher.group(2));
      return Optional.of(new ParsedVersion(parts, beta));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  private static class ParsedVersion {
    private final int[] parts;
    private final Integer beta;

    private ParsedVersion(int[] parts, Integer beta) {
      this.parts = parts;
      this.beta = beta;
    }
  }
}
