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

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNullElse;
import static java.util.UUID.randomUUID;
import static org.junit.platform.commons.util.AnnotationUtils.findAnnotation;
import static org.junit.platform.commons.util.AnnotationUtils.findRepeatableAnnotations;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.junit.jupiter.api.extension.TestWatcher;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.HasCapabilities;
import org.openqa.selenium.NoSuchSessionException;
import org.openqa.selenium.NoSuchWindowException;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.internal.Require;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.openqa.selenium.support.ui.Wait;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.openqa.selenium.testing.drivers.Browser;
import org.openqa.selenium.testing.drivers.WebDriverBuilder;

public class SeleniumExtension
    implements BeforeEachCallback,
        AfterEachCallback,
        TestWatcher,
        ExecutionCondition,
        TestExecutionExceptionHandler {

  private static final ThreadLocal<SeleniumExtension.Instances> instances = new ThreadLocal<>();
  private static final Logger LOG = Logger.getLogger(SeleniumExtension.class.getName());
  private static final Namespace EXPECTED_FAILURE_NAMESPACE =
      Namespace.create(SeleniumExtension.class);
  private static final String EXPECTED_FAILURE_KEY = "failedWithExpectedFailure";
  protected static final ThreadLocal<String> testName = new ThreadLocal<>();

  private final Duration regularWait;
  private final Duration shortWait;
  private boolean nullDriver = false;
  private final TestIgnorance ignorance;
  private final CaptureLoggingRule captureLoggingRule = new CaptureLoggingRule();
  private boolean failedWithNotYetImplemented = false;
  private boolean failedWithRemoteBuild = false;

  public SeleniumExtension() {
    this(Duration.ofSeconds(10), Duration.ofSeconds(5));
  }

  public SeleniumExtension(Duration regularWait, Duration shortWait) {
    this.regularWait = Require.nonNull("Regular wait duration", regularWait);
    this.shortWait = Require.nonNull("Short wait duration", shortWait);

    this.ignorance =
        new TestIgnorance(Optional.ofNullable(Browser.detect()).orElse(Browser.CHROME));
  }

  @Override
  public void beforeEach(ExtensionContext context) throws Exception {
    captureLoggingRule.startLogCapture();
    nullDriver = false;
    testName.set(displayName(context));
    context.getStore(EXPECTED_FAILURE_NAMESPACE).put(EXPECTED_FAILURE_KEY, false);

    // ManageDriverRule.starting
    Browser current = Objects.requireNonNull(Browser.detect());
    Optional<Method> testMethod = context.getTestMethod();
    Optional<NoDriverBeforeTest> noDriverBeforeTest =
        findAnnotation(testMethod, NoDriverBeforeTest.class);

    if (noDriverBeforeTest.isPresent()) {
      NoDriverBeforeTest annotation = noDriverBeforeTest.get();
      if (current.matches(annotation.value())) {
        LOG.info(() -> "Destroying driver before test " + displayName(context));
        removeDriver();
        nullDriver = true;
        return;
      }
    }
    Optional<NeedsFreshDriver> needsFreshDriver =
        findAnnotation(testMethod, NeedsFreshDriver.class);
    if (needsFreshDriver.isPresent()) {
      NeedsFreshDriver annotation = needsFreshDriver.get();
      if (current.matches(annotation.value())) {
        LOG.info(() -> "Restarting driver before test " + displayName(context));
        removeDriver();
      }
    }

    // TraceMethodNameRule.starting
    LOG.info(() -> ">>> Starting " + displayName(context));

    // NotYetImplementedRule
    failedWithNotYetImplemented = false;

    // Remote builds
    failedWithRemoteBuild = false;
  }

  @NonNull
  private static String displayName(ExtensionContext context) {
    return context
        .getTestClass()
        .map(testClass -> testClass.getSimpleName() + '.' + context.getDisplayName())
        .orElse(context.getDisplayName());
  }

  @Override
  public void afterEach(ExtensionContext context) throws Exception {
    testName.remove();

    // SwitchToTopRule
    SwitchToTopRule switchToTopRule = new SwitchToTopRule(context);
    switchToTopRule.apply();

    CloseExtraWindowsRule closeExtraWindowsRule = new CloseExtraWindowsRule(context);
    closeExtraWindowsRule.apply();

    Level logLevel =
        context.getExecutionException().map(testFailed -> Level.ALL).orElse(Level.WARNING);
    captureLoggingRule.endLogCapture(logLevel);

    LOG.info(() -> "<<< Finished  " + displayName(context));

    // ExpectedFailureRule
    Optional<ExpectedFailure> matchingExpectedFailure =
        ExpectedFailureMatcher.findMatch(context, currentCapabilities());
    if (context.getExecutionException().isEmpty()
        && matchingExpectedFailure.isPresent()
        && !failedWithExpectedFailure(context)) {
      Optional<Class<?>> testClass = context.getTestClass();
      Optional<Method> testMethod = context.getTestMethod();
      Browser current = Objects.requireNonNull(Browser.detect());
      ExpectedFailure annotation = matchingExpectedFailure.get();
      throw new Exception(
          String.format(
              "%s.%s matched @ExpectedFailure for %s but already works! Reason: %s%s",
              testClass.map(Class::getName).orElse(""),
              testMethod.map(Method::getName).orElse(""),
              current,
              annotation.reason(),
              annotation.issue().isEmpty() ? "" : " Issue: " + annotation.issue()));
    }

    // NotYetImplementedRule
    NotYetImplementedRule notYetImplementedRule = new NotYetImplementedRule(context);
    boolean isNotYetImplemented = notYetImplementedRule.check();

    if (isNotYetImplemented && !failedWithNotYetImplemented) {
      Optional<Class<?>> testClass = context.getTestClass();
      Optional<Method> testMethod = context.getTestMethod();
      Browser current = Objects.requireNonNull(Browser.detect());
      throw new Exception(
          String.format(
              "%s.%s is marked as not yet implemented with %s but already works!",
              testClass.map(Class::getName).orElse(""),
              testMethod.map(Method::getName).orElse(""),
              current));
    }

    NotWorkingInRemoteBazelBuildsRule notWorkingInRemoteBuilds =
        new NotWorkingInRemoteBazelBuildsRule(context);
    boolean isNotExpectedToWork = notWorkingInRemoteBuilds.check();

    if (isNotExpectedToWork && !failedWithRemoteBuild) {
      Optional<Class<?>> testClass = context.getTestClass();
      Optional<Method> testMethod = context.getTestMethod();
      throw new Exception(
          String.format(
              "%s.%s is not yet expected to work on remote builds using %s, but it already works!",
              testClass.map(Class::getName).orElse(""),
              testMethod.map(Method::getName).orElse(""),
              Browser.detect()));
    }
  }

  @Override
  public void testSuccessful(ExtensionContext context) {
    TestWatcher.super.testSuccessful(context);

    // ManageDriverRule.succeeded
    Browser current = Objects.requireNonNull(Browser.detect());
    Optional<Method> testMethod = context.getTestMethod();
    Optional<NoDriverAfterTest> noDriverAfterTest =
        findAnnotation(testMethod, NoDriverAfterTest.class);
    if (noDriverAfterTest.isPresent()) {
      NoDriverAfterTest annotation = noDriverAfterTest.get();
      if ((!annotation.failedOnly() || failedWithExpectedFailure(context))
          && current.matches(annotation.value())) {
        System.out.println("Restarting driver after succeeded test " + context.getDisplayName());
        removeDriver();
      }
    }
  }

  @Override
  public void testFailed(ExtensionContext context, Throwable cause) {
    TestWatcher.super.testFailed(context, cause);

    // ManageDriverRule.failed
    Browser current = Objects.requireNonNull(Browser.detect());
    Optional<Method> testMethod = context.getTestMethod();
    Optional<NoDriverAfterTest> noDriverAfterTest =
        findAnnotation(testMethod, NoDriverAfterTest.class);
    if (noDriverAfterTest.isPresent()) {
      NoDriverAfterTest annotation = noDriverAfterTest.get();
      if (current.matches(annotation.value())) {
        System.out.println("Restarting driver after failed test " + context.getDisplayName());
        removeDriver();
      }
    } else {
      logWebdriverDetails(context);
    }

    captureLoggingRule.endLogCapture(Level.ALL);
  }

  @Override
  public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
    if (ignorance.isIgnored(context)) {
      return ConditionEvaluationResult.disabled("Test disabled");
    }
    return ConditionEvaluationResult.enabled("Test enabled");
  }

  private static boolean isAbortedExecution(Throwable throwable) {
    Throwable cause = throwable;
    while (cause != null) {
      String className = cause.getClass().getName();
      if (className.equals("org.opentest4j.TestAbortedException")
          || className.equals("org.junit.AssumptionViolatedException")
          || className.equals("org.junit.jupiter.api.extension.TestAbortedException")) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  @Override
  public void handleTestExecutionException(ExtensionContext context, Throwable throwable)
      throws Throwable {
    if (isAbortedExecution(throwable)) {
      throw throwable;
    }

    // ExpectedFailureRule
    if (ExpectedFailureMatcher.matches(context, currentCapabilities())) {
      context.getStore(EXPECTED_FAILURE_NAMESPACE).put(EXPECTED_FAILURE_KEY, true);
    }

    // NotYetImplementedRule
    NotYetImplementedRule notYetImplementedRule = new NotYetImplementedRule(context);
    if (notYetImplementedRule.check()) {
      failedWithNotYetImplemented = true;
    }

    NotWorkingInRemoteBazelBuildsRule notWorkingInRemoteBuilds =
        new NotWorkingInRemoteBazelBuildsRule(context);
    if (notWorkingInRemoteBuilds.check()) {
      failedWithRemoteBuild = true;
    }

    if (failedWithExpectedFailure(context)
        || failedWithNotYetImplemented
        || failedWithRemoteBuild) {
      // Expected failures.
      return;
    }

    throw throwable;
  }

  private static boolean failedWithExpectedFailure(ExtensionContext context) {
    return Boolean.TRUE.equals(
        context.getStore(EXPECTED_FAILURE_NAMESPACE).get(EXPECTED_FAILURE_KEY, Boolean.class));
  }

  private static Optional<Capabilities> currentCapabilities() {
    Instances current = instances.get();
    if (current != null && current.driver instanceof HasCapabilities) {
      return Optional.of(((HasCapabilities) current.driver).getCapabilities());
    }
    return Optional.empty();
  }

  public <T> T waitUntil(Function<? super WebDriver, T> condition) {
    getDriver();
    return instances.get().regularWait.until(condition);
  }

  public <T> T shortWaitUntil(Function<? super WebDriver, T> condition) {
    getDriver();
    return instances.get().shortWait.until(condition);
  }

  public WebDriver getDriver() {
    if (nullDriver) {
      return null;
    }

    LOG.info(() -> "CREATING DRIVER");
    WebDriver driver = actuallyCreateDriver();
    LOG.info(() -> "CREATED " + driver);
    return driver;
  }

  public WebDriver createNewDriver(Capabilities capabilities) {
    removeDriver();
    return actuallyCreateDriver(capabilities);
  }

  private WebDriver actuallyCreateDriver() {
    return actuallyCreateDriver(Objects.requireNonNull(Browser.detect()).getCapabilities());
  }

  private WebDriver actuallyCreateDriver(Capabilities capabilities) {
    Instances current = instances.get();

    if (current == null
        || current.driver == null
        || (current.driver instanceof RemoteWebDriver
            && ((RemoteWebDriver) current.driver).getSessionId() == null)) {
      StaticResources.ensureAvailable();
      WebDriver driver = new WebDriverBuilder().get(capabilities);
      nullDriver = false;
      instances.set(new Instances(driver, driver.getWindowHandle(), regularWait, shortWait));
    }
    return instances.get().driver;
  }

  public void removeDriver() {
    if (Boolean.getBoolean("webdriver.singletestsuite.leaverunning")) {
      return;
    }

    Instances current = instances.get();

    if (current == null) {
      return;
    }

    if (current.driver != null) {
      try {
        current.driver.quit();
      } catch (NoSuchSessionException e) {
        // Driver already quit
      } catch (RuntimeException e) {
        LOG.log(Level.SEVERE, "Failed to quit browser: ", e);
        // fall through
      }
    }

    instances.remove();
  }

  public String currentTest() {
    return testName.get();
  }

  public static void closeExtraWindows(WebDriver driver, String initialWindowHandle) {
    Set<String> handles = driver.getWindowHandles();
    if (handles.isEmpty()) {
      return;
    }
    String keep =
        handles.contains(initialWindowHandle) ? initialWindowHandle : handles.iterator().next();
    for (String handle : handles) {
      if (!handle.equals(keep)) {
        driver.switchTo().window(handle).close();
      }
    }
    driver.switchTo().window(keep);
  }

  private static class Instances {
    public final WebDriver driver;
    public final String initialWindowHandle;
    public final Wait<WebDriver> regularWait;
    public final Wait<WebDriver> shortWait;

    public Instances(
        WebDriver driver, String initialWindowHandle, Duration regularWait, Duration shortWait) {
      this.driver = driver;
      this.initialWindowHandle = initialWindowHandle;
      this.regularWait = new WebDriverWait(driver, regularWait, Duration.ofMillis(20));
      this.shortWait = new WebDriverWait(driver, shortWait, Duration.ofMillis(20));
    }
  }

  private static class NotYetImplementedRule {

    ExtensionContext context;

    public NotYetImplementedRule(ExtensionContext context) {
      this.context = context;
    }

    private final Browser current = Objects.requireNonNull(Browser.detect());

    private boolean notImplemented(Optional<NotYetImplementedList> list) {
      return list.isPresent() && notImplemented(Stream.of(list.get().value()));
    }

    private boolean notImplemented(Stream<NotYetImplemented> nyi) {
      return nyi.anyMatch(driver -> current.matches(driver.value()));
    }

    public boolean check() {
      Optional<AnnotatedElement> element = context.getElement();
      Optional<NotYetImplementedList> notYetImplementedList =
          findAnnotation(element, NotYetImplementedList.class);
      List<NotYetImplemented> notYetImplemented =
          findRepeatableAnnotations(element, NotYetImplemented.class);
      return notImplemented(notYetImplementedList) || notImplemented(notYetImplemented.stream());
    }
  }

  private static class NotWorkingInRemoteBazelBuildsRule {
    ExtensionContext context;
    private final Browser current = Objects.requireNonNull(Browser.detect());

    public NotWorkingInRemoteBazelBuildsRule(ExtensionContext context) {
      this.context = context;
    }

    private boolean notWorkingYet(Optional<NotWorkingInRemoteBazelBuilds> list) {
      return list.isPresent() && notWorkingYet(Stream.of(list.get()));
    }

    private boolean notWorkingYet(Stream<NotWorkingInRemoteBazelBuilds> value) {
      return value.anyMatch(notWorking -> current.matches(notWorking.value()));
    }

    public boolean check() {
      if (!Objects.equals("1", System.getenv("REMOTE_BUILD"))) {
        return false;
      }

      Optional<AnnotatedElement> element = context.getElement();
      Optional<NotWorkingInRemoteBazelBuilds> notWorkingList =
          findAnnotation(element, NotWorkingInRemoteBazelBuilds.class);
      List<NotWorkingInRemoteBazelBuilds> notWorking =
          findRepeatableAnnotations(element, NotWorkingInRemoteBazelBuilds.class);
      return notWorkingYet(notWorkingList) || notWorkingYet(notWorking.stream());
    }
  }

  private static class CloseExtraWindowsRule {
    ExtensionContext context;

    public CloseExtraWindowsRule(ExtensionContext context) {
      this.context = context;
    }

    protected void apply() {
      if (findAnnotation(context.getTestClass(), CloseExtraWindowsAfterTest.class).isEmpty()
          && findAnnotation(context.getTestMethod(), CloseExtraWindowsAfterTest.class).isEmpty()) {
        return;
      }
      Instances currentInstances = instances.get();
      if (currentInstances == null) {
        return;
      }
      try {
        closeExtraWindows(currentInstances.driver, currentInstances.initialWindowHandle);
      } catch (NoSuchSessionException e) {
        LOG.log(Level.FINE, "No session left to clean up after " + displayName(context), e);
      } catch (WebDriverException e) {
        LOG.log(Level.WARNING, "Unable to close extra windows after " + displayName(context), e);
      }
    }
  }

  private static class SwitchToTopRule {
    ExtensionContext context;

    public SwitchToTopRule(ExtensionContext context) {
      this.context = context;
    }

    protected void apply() {
      Optional<Method> testMethod = context.getTestMethod();

      if (findAnnotation(testMethod, SwitchToTopAfterTest.class).isPresent()) {
        Instances currentInstances = instances.get();
        if (currentInstances == null) {
          return;
        }
        currentInstances.driver.switchTo().defaultContent();
      }
    }
  }

  private void logWebdriverDetails(ExtensionContext context) {
    try {
      Optional.ofNullable(instances.get())
          .ifPresent((Instances current) -> {
            System.err.println();
            System.err.println("Test failure details:");
            System.err.printf("  URL: %s%n", safely(current.driver::getCurrentUrl));
            System.err.printf("  Title: %s%n", safely(current.driver::getTitle));
            System.err.printf("  Page source: %s%n", savePageSource(current.driver, context));
            System.err.printf("  Screenshot: %s%n", saveScreenshot(current.driver, context));
          });
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Failed to log webdriver details: " + e.getMessage(), e);
    }
  }

  private String safely(Supplier<String> lambda) {
    try {
      return lambda.get();
    } catch (NoSuchWindowException closed) {
      return String.format("? (%s)", closed.getMessage());
    }
  }

  private File artifact(ExtensionContext context, String suffix, byte[] content)
      throws IOException {
    File parent = new File("build/failures/java/" + Browser.detect());
    File testClassFolder =
        new File(parent, context.getTestClass().map(Class::getName).orElse("-").replace('.', '/'));
    if (!testClassFolder.exists()) {
      if (!testClassFolder.mkdirs()) {
        throw new IOException("Cannot create folder " + testClassFolder);
      }
    }
    File result =
        new File(
            testClassFolder,
            context.getTestMethod().map(Method::getName).orElse(randomUUID().toString()) + suffix);
    try (FileOutputStream out = new FileOutputStream(result)) {
      out.write(content);
    }
    return result;
  }

  private String savePageSource(WebDriver driver, ExtensionContext context) {
    try {
      String pageSource = requireNonNullElse(driver.getPageSource(), "");
      return toURL(artifact(context, ".html", pageSource.getBytes(UTF_8)));
    } catch (IOException | RuntimeException e) {
      return String.format("- (%s)", e);
    }
  }

  private String saveScreenshot(WebDriver driver, ExtensionContext context) {
    if (!(driver instanceof TakesScreenshot)) {
      return "-";
    }
    try {
      byte[] screenshot = ((TakesScreenshot) driver).getScreenshotAs(OutputType.BYTES);
      return toURL(artifact(context, ".png", screenshot));
    } catch (IOException | RuntimeException e) {
      return String.format("- (%s)", e);
    }
  }

  private String toURL(File artifact) {
    try {
      return artifact.getCanonicalFile().toURI().toURL().toExternalForm();
    } catch (IOException e) {
      return artifact.getAbsolutePath();
    }
  }
}
