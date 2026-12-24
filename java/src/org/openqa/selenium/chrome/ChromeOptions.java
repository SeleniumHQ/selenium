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

package org.openqa.selenium.chrome;

import static org.openqa.selenium.remote.Browser.CHROME;

import java.time.Duration;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.PageLoadStrategy;
import org.openqa.selenium.Proxy;
import org.openqa.selenium.UnexpectedAlertBehaviour;
import org.openqa.selenium.chromium.ChromiumOptions;
import org.openqa.selenium.internal.Require;
import org.openqa.selenium.remote.CapabilityType;

/**
 * Class to manage options specific to {@link ChromeDriver}.
 *
 * <p>Example usage:
 *
 * <pre><code>
 * ChromeOptions options = new ChromeOptions()
 * options.addExtensions(new File("/path/to/extension.crx"))
 * options.setBinary(new File("/path/to/chrome"));
 *
 * // For use with ChromeDriver:
 * ChromeDriver driver = new ChromeDriver(options);
 *
 * // For use with RemoteWebDriver:
 * RemoteWebDriver driver = new RemoteWebDriver(
 *     new URL("http://localhost:4444/"),
 *     new ChromeOptions());
 * </code></pre>
 *
 * @since Since chromedriver v17.0.963.0
 */
public class ChromeOptions extends ChromiumOptions<ChromeOptions> {

  /** Key used to store a set of ChromeOptions in a {@link Capabilities} object. */
  public static final String CAPABILITY = "goog:chromeOptions";

  @SuppressWarnings("unused")
  public static final String LOGGING_PREFS = "goog:loggingPrefs";

  public ChromeOptions() {
    super(CapabilityType.BROWSER_NAME, CHROME.browserName(), CAPABILITY);
  }

  @Override
  public ChromeOptions setBrowserVersion(String browserVersion) {
    super.setBrowserVersion(browserVersion);
    return this;
  }

  @Override
  public ChromeOptions setPlatformName(String platformName) {
    super.setPlatformName(platformName);
    return this;
  }

  @Override
  public ChromeOptions setImplicitWaitTimeout(Duration timeout) {
    super.setImplicitWaitTimeout(timeout);
    return this;
  }

  @Override
  public ChromeOptions setPageLoadTimeout(Duration timeout) {
    super.setPageLoadTimeout(timeout);
    return this;
  }

  @Override
  public ChromeOptions setScriptTimeout(Duration timeout) {
    super.setScriptTimeout(timeout);
    return this;
  }

  @Override
  public ChromeOptions setPageLoadStrategy(PageLoadStrategy strategy) {
    super.setPageLoadStrategy(strategy);
    return this;
  }

  @Override
  public ChromeOptions setUnhandledPromptBehaviour(UnexpectedAlertBehaviour behaviour) {
    super.setUnhandledPromptBehaviour(behaviour);
    return this;
  }

  @Override
  public ChromeOptions setAcceptInsecureCerts(boolean acceptInsecureCerts) {
    super.setAcceptInsecureCerts(acceptInsecureCerts);
    return this;
  }

  @Override
  public ChromeOptions setStrictFileInteractability(boolean strictFileInteractability) {
    super.setStrictFileInteractability(strictFileInteractability);
    return this;
  }

  @Override
  public ChromeOptions setProxy(Proxy proxy) {
    super.setProxy(proxy);
    return this;
  }

  @Override
  public ChromeOptions setEnableDownloads(boolean enableDownloads) {
    super.setEnableDownloads(enableDownloads);
    return this;
  }

  @Override
  public ChromeOptions merge(Capabilities extraCapabilities) {
    Require.nonNull("Capabilities to merge", extraCapabilities);

    ChromeOptions newInstance = new ChromeOptions();
    newInstance.mergeInPlace(this);
    newInstance.mergeInPlace(extraCapabilities);
    newInstance.mergeInOptionsFromCaps(CAPABILITY, extraCapabilities);

    return keepLocalSettings(newInstance, extraCapabilities);
  }
}
