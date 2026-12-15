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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openqa.selenium.Platform.ANY;
import static org.openqa.selenium.Platform.MAC;
import static org.openqa.selenium.Platform.WINDOWS;
import static org.openqa.selenium.testing.drivers.Browser.ALL;
import static org.openqa.selenium.testing.drivers.Browser.CHROME;
import static org.openqa.selenium.testing.drivers.Browser.FIREFOX;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.openqa.selenium.Platform;

@ExpectedFailure(value = CHROME, platforms = ANY, reason = "class-level match")
class ExpectedFailureTest {
  private static final String BROWSER_VERSION_PROPERTY = "selenium.browser.version";
  private static final String BROWSER_PROPERTY = "selenium.browser";
  private String originalBrowser;
  private String originalBrowserVersion;

  @BeforeEach
  void setUpBrowser() {
    originalBrowser = System.getProperty(BROWSER_PROPERTY);
    originalBrowserVersion = System.getProperty(BROWSER_VERSION_PROPERTY);
    System.setProperty(BROWSER_PROPERTY, "chrome");
  }

  @AfterEach
  void restoreBrowser() {
    restoreProperty(BROWSER_PROPERTY, originalBrowser);
    restoreProperty(BROWSER_VERSION_PROPERTY, originalBrowserVersion);
  }

  private static void restoreProperty(String name, String value) {
    if (value == null) {
      System.clearProperty(name);
    } else {
      System.setProperty(name, value);
    }
  }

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
    assertThat(ExpectedFailureMatcher.compareVersions("162.0b1", "162.0b2")).isLessThan(0);
    assertThat(ExpectedFailureMatcher.compareVersions("162.0b5", "162.0")).isLessThan(0);
  }

  @Test
  @ExpectedFailure(value = CHROME, platforms = ANY, maxVersion = "149.2", reason = "version match")
  void unknownCurrentVersionDoesNotMatchMaxOnlyRange() {
    assertThat(
            ExpectedFailureMatcher.matches(
                annotation("unknownCurrentVersionDoesNotMatchMaxOnlyRange"),
                CHROME,
                Optional.of(Platform.WINDOWS),
                Optional.empty()))
        .isFalse();
  }

  @Test
  @ExpectedFailure(value = CHROME, platforms = ANY, minVersion = "149.x", reason = "bad bound")
  void malformedAnnotationVersionBoundsAreRejected() {
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() ->
            ExpectedFailureMatcher.matches(
                annotation("malformedAnnotationVersionBoundsAreRejected"),
                CHROME,
                Optional.of(Platform.WINDOWS),
                Optional.of("149.1")));
  }

  @Test
  @ExpectedFailure(
      value = CHROME,
      platforms = MAC,
      minVersion = "149.0",
      maxVersion = "149.2",
      reason = "capability matching")
  void remoteCapabilitiesDrivePlatformAndVersionMatching() throws NoSuchMethodException {
    ExpectedFailure failure =
        ExpectedFailureTest.class
            .getDeclaredMethod("remoteCapabilitiesDrivePlatformAndVersionMatching")
            .getAnnotation(ExpectedFailure.class);
    assertThat(
            ExpectedFailureMatcher.matches(
                failure, CHROME, Optional.of(Platform.MAC), Optional.of("149.1")))
        .isTrue();
    assertThat(
            ExpectedFailureMatcher.matches(
                failure, CHROME, Optional.of(Platform.WINDOWS), Optional.of("149.1")))
        .isFalse();
    assertThat(
            ExpectedFailureMatcher.matches(
                failure, CHROME, Optional.of(Platform.MAC), Optional.of("unknown")))
        .isFalse();
  }

  @Test
  void classLevelAnnotationsAreDiscoveredByTheExtensionContext() {
    assertThat(
            ExpectedFailureMatcher.findMatch(
                context(ClassLevelExpectedFailureFixture.class, "failingTest").extensionContext,
                Optional.empty()))
        .isPresent();
  }

  @Test
  void repeatedAnnotationsAreDiscoveredByTheExtensionContext() {
    assertThat(
            ExpectedFailureMatcher.findMatch(
                context(RepeatedExpectedFailureFixture.class, "failingTest").extensionContext,
                Optional.empty()))
        .isPresent();
  }

  @Test
  void abortedTestsAreNotSwallowedOrReportedAsUnexpectedPasses() throws Exception {
    SeleniumExtension extension = new SeleniumExtension();
    TestExtensionContext context = context(AbortedExpectedFailureFixture.class, "abortedTest");
    extension.beforeEach(context.extensionContext);

    Throwable aborted;
    try {
      Assumptions.abort("test deliberately aborted");
      throw new AssertionError("Assumptions.abort should throw");
    } catch (Throwable throwable) {
      aborted = throwable;
    }

    assertThatThrownBy(
            () -> extension.handleTestExecutionException(context.extensionContext, aborted))
        .isSameAs(aborted);
    context.executionException = Optional.of(aborted);
    assertThatCode(() -> extension.afterEach(context.extensionContext)).doesNotThrowAnyException();
  }

  @Test
  void setupFailuresAreNotReportedAsUnexpectedPasses() throws Exception {
    SeleniumExtension extension = new SeleniumExtension();
    TestExtensionContext context = context(SetupFailureFixture.class, "test");
    extension.beforeEach(context.extensionContext);
    context.executionException = Optional.of(new AssertionError("setup failed"));

    assertThatCode(() -> extension.afterEach(context.extensionContext)).doesNotThrowAnyException();
  }

  @Test
  void expectedFailureStateDoesNotLeakAcrossInvocations() throws Exception {
    SeleniumExtension extension = new SeleniumExtension();
    TestExtensionContext failedInvocation =
        context(ExpectedFailureStateFixture.class, "expectedFailure");
    extension.beforeEach(failedInvocation.extensionContext);
    assertThatCode(() ->
            extension.handleTestExecutionException(
                failedInvocation.extensionContext, new AssertionError("expected failure")))
        .doesNotThrowAnyException();
    assertThatCode(() -> extension.afterEach(failedInvocation.extensionContext))
        .doesNotThrowAnyException();

    TestExtensionContext successfulInvocation =
        context(ExpectedFailureStateFixture.class, "unexpectedPass");
    extension.beforeEach(successfulInvocation.extensionContext);
    assertThatThrownBy(() -> extension.afterEach(successfulInvocation.extensionContext))
        .hasMessageContaining("already works");
  }

  @Test
  void failedOnlyCleanupRunsAfterAHandledExpectedFailure() throws Exception {
    RecordingSeleniumExtension extension = new RecordingSeleniumExtension();
    TestExtensionContext context = context(CleanupExpectedFailureFixture.class, "failingTest");
    extension.beforeEach(context.extensionContext);
    assertThatCode(() ->
            extension.handleTestExecutionException(
                context.extensionContext, new AssertionError("expected failure")))
        .doesNotThrowAnyException();
    assertThatCode(() -> extension.afterEach(context.extensionContext)).doesNotThrowAnyException();

    extension.testSuccessful(context.extensionContext);
    assertThat(extension.driverRemovals).isEqualTo(1);
  }

  private TestExtensionContext context(Class<?> testClass, String methodName) {
    try {
      return new TestExtensionContext(testClass, testClass.getDeclaredMethod(methodName));
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
  }

  private ExpectedFailure annotation(String methodName) {
    try {
      Method method = getClass().getDeclaredMethod(methodName);
      return method.getAnnotation(ExpectedFailure.class);
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
  }

  @ExpectedFailure(value = ALL, reason = "class-level expected failure")
  static class ClassLevelExpectedFailureFixture {
    @NoDriverBeforeTest
    void failingTest() {}
  }

  static class RepeatedExpectedFailureFixture {
    @ExpectedFailure(value = ALL, reason = "first repeated expected failure")
    @ExpectedFailure(value = ALL, reason = "second repeated expected failure")
    void failingTest() {}
  }

  static class AbortedExpectedFailureFixture {
    @NoDriverBeforeTest
    @ExpectedFailure(value = ALL, reason = "aborted test")
    void abortedTest() {}
  }

  static class SetupFailureFixture {
    @NoDriverBeforeTest
    @ExpectedFailure(value = ALL, reason = "setup failure")
    void test() {}
  }

  static class ExpectedFailureStateFixture {
    @NoDriverBeforeTest
    @ExpectedFailure(value = ALL, reason = "first invocation")
    void expectedFailure() {}

    @NoDriverBeforeTest
    @ExpectedFailure(value = ALL, reason = "second invocation")
    @NoDriverAfterTest(failedOnly = true)
    void unexpectedPass() {}
  }

  static class CleanupExpectedFailureFixture {
    @ExpectedFailure(value = ALL, reason = "cleanup expected failure")
    @NoDriverAfterTest(failedOnly = true)
    void failingTest() {}
  }

  private static class RecordingSeleniumExtension extends SeleniumExtension {
    private int driverRemovals;

    @Override
    public void removeDriver() {
      driverRemovals++;
    }
  }

  private static class TestExtensionContext implements InvocationHandler {
    private final Class<?> testClass;
    private final Method testMethod;
    private final Map<Namespace, Map<Object, Object>> stores = new HashMap<>();
    private Optional<Throwable> executionException = Optional.empty();
    private final ExtensionContext extensionContext;

    private TestExtensionContext(Class<?> testClass, Method testMethod) {
      this.testClass = testClass;
      this.testMethod = testMethod;
      this.extensionContext =
          (ExtensionContext)
              Proxy.newProxyInstance(
                  ExtensionContext.class.getClassLoader(),
                  new Class<?>[] {ExtensionContext.class},
                  this);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
      switch (method.getName()) {
        case "getTestClass":
        case "getRequiredTestClass":
          return method.getName().equals("getTestClass") ? Optional.of(testClass) : testClass;
        case "getTestMethod":
        case "getRequiredTestMethod":
          return method.getName().equals("getTestMethod") ? Optional.of(testMethod) : testMethod;
        case "getElement":
          return Optional.of(testMethod);
        case "getExecutionException":
          return executionException;
        case "getDisplayName":
          return testMethod.getName();
        case "getUniqueId":
          return testMethod.toGenericString();
        case "getTags":
          return Set.of();
        case "getTestInstance":
        case "getTestInstances":
        case "getParent":
        case "getTestInstanceLifecycle":
          return Optional.empty();
        case "getConfigurationParameter":
          return Optional.empty();
        case "getRoot":
          return proxy;
        case "getStore":
          Namespace namespace = (Namespace) args[0];
          return store(stores.computeIfAbsent(namespace, ignored -> new HashMap<>()));
        case "publishReportEntry":
          return null;
        case "toString":
          return testMethod.toGenericString();
        default:
          throw new UnsupportedOperationException("Unsupported ExtensionContext method " + method);
      }
    }

    private ExtensionContext.Store store(Map<Object, Object> values) {
      return (ExtensionContext.Store)
          Proxy.newProxyInstance(
              ExtensionContext.Store.class.getClassLoader(),
              new Class<?>[] {ExtensionContext.Store.class},
              (proxy, method, args) -> {
                switch (method.getName()) {
                  case "put":
                    values.put(args[0], args[1]);
                    return null;
                  case "get":
                    Object value = values.get(args[0]);
                    return args.length == 2 && value != null
                        ? ((Class<?>) args[1]).cast(value)
                        : value;
                  case "remove":
                    Object removed = values.remove(args[0]);
                    return args.length == 2 && removed != null
                        ? ((Class<?>) args[1]).cast(removed)
                        : removed;
                  case "toString":
                    return values.toString();
                  default:
                    throw new UnsupportedOperationException(
                        "Unsupported ExtensionContext.Store method " + method);
                }
              });
    }
  }
}
