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

package org.openqa.selenium.remote.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.openqa.selenium.remote.CapabilityType.BROWSER_VERSION;
import static org.openqa.selenium.remote.http.Contents.string;
import static org.openqa.selenium.remote.http.Contents.utf8String;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.MutableCapabilities;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeDriverService;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.edge.EdgeDriver;
import org.openqa.selenium.edge.EdgeDriverService;
import org.openqa.selenium.edge.EdgeOptions;
import org.openqa.selenium.firefox.FirefoxDriver;
import org.openqa.selenium.firefox.FirefoxDriverService;
import org.openqa.selenium.firefox.FirefoxOptions;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.manager.SeleniumManager;
import org.openqa.selenium.manager.SeleniumManagerOutput.Result;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.remote.http.HttpResponse;

@Tag("UnitTests")
class LocalDriverOptionsTest {
  @TempDir Path tempDir;

  @Test
  void chromeKeepsCallerOptions() throws IOException {
    ChromeOptions options = new ChromeOptions().addArguments("--headless");
    assertManagerResolution(
        options,
        ChromeOptions.CAPABILITY,
        "--headless",
        config ->
            new ChromeDriver(driverService(ChromeDriverService.class, null), options, config));
  }

  @Test
  void edgeKeepsCallerOptions() throws IOException {
    EdgeOptions options = new EdgeOptions().addArguments("--headless");
    assertManagerResolution(
        options,
        EdgeOptions.CAPABILITY,
        "--headless",
        config -> new EdgeDriver(driverService(EdgeDriverService.class, null), options, config));
  }

  @Test
  void firefoxKeepsCallerOptions() throws IOException {
    FirefoxOptions options = new FirefoxOptions().addArguments("-headless");
    assertManagerResolution(
        options,
        FirefoxOptions.FIREFOX_OPTIONS,
        "-headless",
        config ->
            new FirefoxDriver(driverService(FirefoxDriverService.class, null), options, config));
  }

  @Test
  void explicitBinaryAndVersionAreKeptWhenDriverPathIsSupplied() throws IOException {
    Path driver = executable("driver");
    String binary = executable("browser").toString();
    ChromeOptions options = new ChromeOptions().setBinary(binary);
    options.setBrowserVersion("157");
    Map<String, Object> original = new Json().toType(new Json().toJson(options), Json.MAP_TYPE);

    SeleniumManager manager = mock(SeleniumManager.class);
    Logger logger = Logger.getLogger(DriverFinder.class.getName());
    try (var mocked = mockStatic(SeleniumManager.class)) {
      mocked.when(SeleniumManager::getInstance).thenReturn(manager);
      List<LogRecord> records = new ArrayList<>();
      Map<?, ?> capabilities =
          captureLogs(
              logger,
              records,
              () ->
                  handshake(
                      options.getBrowserName(),
                      config ->
                          new ChromeDriver(
                              driverService(ChromeDriverService.class, driver), options, config)));
      assertThat(capabilities.get(BROWSER_VERSION)).isEqualTo("157");
      assertThat(vendorOptions(capabilities, ChromeOptions.CAPABILITY).get("binary"))
          .isEqualTo(binary);
      assertThat(options.asMap()).isEqualTo(original);
      assertThat(records).noneMatch(record -> record.getMessage().contains("browserVersion"));
      org.mockito.Mockito.verifyNoInteractions(manager);
    }
  }

  private void assertManagerResolution(
      MutableCapabilities options,
      String vendorKey,
      String argument,
      Function<ClientConfig, RemoteWebDriver> start)
      throws IOException {
    Path driver = executable("driver");
    Path firstBrowser = executable("first-browser");
    Path secondBrowser = executable("second-browser");
    SeleniumManager manager = mock(SeleniumManager.class);
    List<List<String>> managerArgs = new ArrayList<>();
    when(manager.getBinaryPaths(anyList()))
        .thenAnswer(invocation -> {
          managerArgs.add(List.copyOf(invocation.getArgument(0)));
          Path browser = managerArgs.size() == 1 ? firstBrowser : secondBrowser;
          return new Result(0, "", driver.toString(), browser.toString());
        });
    List<LogRecord> records = new ArrayList<>();

    try (var mocked = mockStatic(SeleniumManager.class)) {
      mocked.when(SeleniumManager::getInstance).thenReturn(manager);
      Logger logger = Logger.getLogger(DriverFinder.class.getName());
      captureLogs(
          logger,
          records,
          () -> {
            for (String version : List.of("157", "156")) {
              options.setCapability(BROWSER_VERSION, version);
              Map<?, ?> capabilities = handshake(options.getBrowserName(), start);
              Path expected = version.equals("157") ? firstBrowser : secondBrowser;
              assertThat(capabilities.get(BROWSER_VERSION)).isNull();
              assertThat(vendorOptions(capabilities, vendorKey).get("binary"))
                  .isEqualTo(expected.toString());
              assertThat(vendorOptions(capabilities, vendorKey).get("args"))
                  .isEqualTo(List.of(argument));

              assertThat(options.getBrowserVersion()).isEqualTo(version);
              assertThat(vendorOptions(options.asMap(), vendorKey).get("binary")).isNull();
            }
            options.setCapability(BROWSER_VERSION, (String) null);
            handshake(options.getBrowserName(), start);
            return null;
          });
    }

    assertThat(managerArgs).hasSize(3);
    assertThat(managerArgs.get(0))
        .containsSequence("--browser-version", "157")
        .doesNotContain("--browser-path");
    assertThat(managerArgs.get(1))
        .containsSequence("--browser-version", "156")
        .doesNotContain("--browser-path");
    assertThat(managerArgs.get(2)).doesNotContain("--browser-version", "--browser-path");
    assertThat(records.stream().filter(record -> record.getMessage().contains("browserVersion")))
        .hasSize(2)
        .allSatisfy(record -> assertThat(record.getLevel()).isEqualTo(Level.FINE));
  }

  private static Map<?, ?> vendorOptions(Map<?, ?> capabilities, String key) {
    return (Map<?, ?>) capabilities.get(key);
  }

  private static <T> T captureLogs(Logger logger, List<LogRecord> records, Supplier<T> run) {
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            records.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Level previous = logger.getLevel();
    logger.setLevel(Level.FINE);
    logger.addHandler(handler);
    try {
      return run.get();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previous);
    }
  }

  private Path executable(String name) throws IOException {
    Path path = Files.createFile(tempDir.resolve(name));
    assertThat(path.toFile().setExecutable(true)).isTrue();
    return path;
  }

  private static <T extends DriverService> T driverService(Class<T> serviceType, Path executable) {
    T service = mock(serviceType);
    when(service.getUrl()).thenAnswer(invocation -> URI.create("http://localhost:1").toURL());
    when(service.getDriverName()).thenReturn("test-driver");
    when(service.getDriverProperty()).thenReturn("test.webdriver.options.driver.path");
    when(service.getDriverEnvironmentVariable()).thenReturn("TEST_WEBDRIVER_OPTIONS_DRIVER_PATH");
    if (executable != null) {
      when(service.getExecutable()).thenReturn(executable.toString());
    }
    return service;
  }

  private static Map<?, ?> handshake(
      String browser, Function<ClientConfig, RemoteWebDriver> start) {
    List<Map<?, ?>> payloads = new ArrayList<>();
    Json json = new Json();
    ClientConfig config =
        ClientConfig.defaultConfig()
            .withFilter(ignored ->
                request -> {
                  assertThat(request.getUri()).endsWith("/session");
                  payloads.add(json.toType(string(request), Json.MAP_TYPE));
                  return new HttpResponse()
                      .setStatus(200)
                      .setHeader("Content-Type", "application/json")
                      .setContent(
                          utf8String(
                              json.toJson(
                                  Map.of(
                                      "value",
                                      Map.of(
                                          "sessionId",
                                          "session-id",
                                          "capabilities",
                                          Map.of(
                                              "browserName", browser, "browserVersion", "157"))))));
                });
    RemoteWebDriver driver = start.apply(config);
    try {
      assertThat(payloads).hasSize(1);
      Map<?, ?> w3c = (Map<?, ?>) payloads.get(0).get("capabilities");
      return (Map<?, ?>) ((List<?>) w3c.get("firstMatch")).get(0);
    } finally {
      ((DriverCommandExecutor) driver.getCommandExecutor()).close();
    }
  }
}
