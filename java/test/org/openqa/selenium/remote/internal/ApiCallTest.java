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

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTests")
class ApiCallTest {

  private static final String DRIVER = "org.openqa.selenium.remote.RemoteWebDriver";
  private static final String ELEMENT = "org.openqa.selenium.remote.RemoteWebElement";

  private static StackTraceElement frame(String className, String method) {
    return new StackTraceElement(className, method, null, -1);
  }

  private static StackTraceElement user(String method, int line) {
    return new StackTraceElement("com.example.LoginFlow", method, "LoginFlow.java", line);
  }

  @Test
  void namesTheStepAfterThePublicMethodTheUserCalled() {
    Optional<ApiCall> call =
        ApiCall.from(
            List.of(
                frame(DRIVER, "execute"),
                frame(ELEMENT, "execute"),
                frame(ELEMENT, "click"),
                user("logsIn", 12)));

    assertThat(call).isPresent();
    assertThat(call.get().name()).isEqualTo("WebElement.click");
    assertThat(call.get().location()).isEqualTo(new Trace.Location("LoginFlow.java", 12, "logsIn"));
    assertThat(call.get().composite()).isFalse();
    assertThat(call.get().readsState()).isFalse();
  }

  @Test
  void namesInnerClassesAfterTheirOwnInterface() {
    Optional<ApiCall> call =
        ApiCall.from(
            List.of(
                frame(DRIVER, "execute"),
                frame(DRIVER + "$RemoteNavigation", "back"),
                user("goesBack", 3)));

    assertThat(call.map(ApiCall::name)).contains("Navigation.back");
  }

  @Test
  void namesBrowserDriversAfterTheWebDriverInterface() {
    Optional<ApiCall> call =
        ApiCall.from(
            List.of(
                frame(DRIVER, "execute"),
                frame(DRIVER, "quit"),
                frame("org.openqa.selenium.chromium.ChromiumDriver", "quit"),
                user("tearsDown", 50)));

    assertThat(call.map(ApiCall::name)).contains("WebDriver.quit");
    assertThat(call.map(ApiCall::composite)).contains(false);
  }

  @Test
  void usesTheOutermostSeleniumCallForHelpersThatCallOtherPublicMethods() {
    Optional<ApiCall> call =
        ApiCall.from(
            List.of(
                frame(DRIVER, "execute"),
                frame(ELEMENT, "execute"),
                frame(ELEMENT, "click"),
                frame("org.openqa.selenium.support.ui.Select", "setSelected"),
                frame("org.openqa.selenium.support.ui.Select", "selectByVisibleText"),
                user("picksCountry", 30)));

    assertThat(call.map(ApiCall::name)).contains("Select.selectByVisibleText");
    assertThat(call.get().composite()).isTrue();
  }

  @Test
  void looksThroughReflectionProxiesAndDecorators() {
    Optional<ApiCall> call =
        ApiCall.from(
            List.of(
                frame(DRIVER, "execute"),
                frame(DRIVER, "get"),
                frame("jdk.internal.reflect.DirectMethodHandleAccessor", "invoke"),
                frame("java.lang.reflect.Method", "invoke"),
                frame("org.openqa.selenium.support.decorators.WebDriverDecorator", "call"),
                frame("jdk.proxy2.$Proxy12", "get"),
                user("opensPage", 8)));

    assertThat(call.map(ApiCall::name)).contains("WebDriver.get");
    assertThat(call.get().location())
        .isEqualTo(new Trace.Location("LoginFlow.java", 8, "opensPage"));
  }

  @Test
  void treatsSeleniumTestClassesAsUserCode() {
    Optional<ApiCall> call =
        ApiCall.from(
            List.of(
                frame(DRIVER, "execute"),
                frame(DRIVER, "get"),
                new StackTraceElement(
                    "org.openqa.selenium.chrome.ChromeRecordingTest",
                    "recordsSteps",
                    "ChromeRecordingTest.java",
                    55)));

    assertThat(call.map(ApiCall::name)).contains("WebDriver.get");
    assertThat(call.get().location().file()).isEqualTo("ChromeRecordingTest.java");
  }

  @Test
  void marksGettersPredicatesAndConstructorsAsReads() {
    assertThat(read("getTitle")).isTrue();
    assertThat(read("isDisplayed")).isTrue();
    assertThat(read("<init>")).isTrue();
    assertThat(read("get")).isFalse();
    assertThat(read("findElement")).isFalse();
    assertThat(read("quit")).isFalse();
  }

  @Test
  void ignoresCallsWithoutUserCode() {
    assertThat(ApiCall.from(List.of(frame(DRIVER, "execute"), frame(DRIVER, "quit")))).isEmpty();
  }

  private static boolean read(String method) {
    return ApiCall.from(List.of(frame(DRIVER, "execute"), frame(DRIVER, method), user("t", 1)))
        .orElseThrow()
        .readsState();
  }
}
