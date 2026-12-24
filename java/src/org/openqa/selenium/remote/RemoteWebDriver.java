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

import static java.util.Collections.singleton;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.logging.Level.SEVERE;
import static org.openqa.selenium.remote.CapabilityType.PLATFORM_NAME;

import com.google.common.net.MediaType;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.openqa.selenium.AcceptedW3CCapabilityKeys;
import org.openqa.selenium.Alert;
import org.openqa.selenium.Beta;
import org.openqa.selenium.By;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.Dimension;
import org.openqa.selenium.HasCapabilities;
import org.openqa.selenium.HasDownloads;
import org.openqa.selenium.ImmutableCapabilities;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.MutableCapabilities;
import org.openqa.selenium.NoAlertPresentException;
import org.openqa.selenium.NoSuchFrameException;
import org.openqa.selenium.NoSuchWindowException;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.Pdf;
import org.openqa.selenium.Platform;
import org.openqa.selenium.Point;
import org.openqa.selenium.PrintsPage;
import org.openqa.selenium.SearchContext;
import org.openqa.selenium.SessionNotCreatedException;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.WindowType;
import org.openqa.selenium.bidi.BiDi;
import org.openqa.selenium.bidi.BiDiException;
import org.openqa.selenium.bidi.Connection;
import org.openqa.selenium.bidi.Handle;
import org.openqa.selenium.bidi.HasBiDi;
import org.openqa.selenium.devtools.DevTools;
import org.openqa.selenium.devtools.HasDevTools;
import org.openqa.selenium.federatedcredentialmanagement.FederatedCredentialManagementDialog;
import org.openqa.selenium.federatedcredentialmanagement.HasFederatedCredentialManagement;
import org.openqa.selenium.interactions.Interactive;
import org.openqa.selenium.interactions.Sequence;
import org.openqa.selenium.internal.Css;
import org.openqa.selenium.internal.Debug;
import org.openqa.selenium.internal.Require;
import org.openqa.selenium.io.Zip;
import org.openqa.selenium.logging.Logs;
import org.openqa.selenium.print.PrintOptions;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.remote.http.ConnectionFailedException;
import org.openqa.selenium.remote.http.Contents;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.jdk.ConnectionException;
import org.openqa.selenium.remote.internal.ApiCall;
import org.openqa.selenium.remote.internal.BiDiPageData;
import org.openqa.selenium.remote.internal.Trace;
import org.openqa.selenium.remote.internal.TraceArchive;
import org.openqa.selenium.remote.internal.TraceRecorder;
import org.openqa.selenium.remote.tracing.TracedHttpClient;
import org.openqa.selenium.remote.tracing.opentelemetry.OpenTelemetryTracer;
import org.openqa.selenium.virtualauthenticator.Credential;
import org.openqa.selenium.virtualauthenticator.HasVirtualAuthenticator;
import org.openqa.selenium.virtualauthenticator.VirtualAuthenticator;
import org.openqa.selenium.virtualauthenticator.VirtualAuthenticatorOptions;
import org.openqa.selenium.webextension.HasWebExtensions;
import org.openqa.selenium.webextension.WebExtension;
import org.openqa.selenium.webextension.WebExtensionOptions;

@Augmentable
public class RemoteWebDriver
    implements WebDriver,
        HasBiDi,
        JavascriptExecutor,
        HasCapabilities,
        HasDownloads,
        HasFederatedCredentialManagement,
        HasVirtualAuthenticator,
        Interactive,
        PrintsPage,
        TakesScreenshot,
        HasWebExtensions {

  // Configure before subclass constructor arguments can trigger driver discovery logs.
  static {
    Debug.configureLogger();
  }

  private static final Logger LOG = Logger.getLogger(RemoteWebDriver.class.getName());
  static final HttpClient.Factory DEFAULT_CLIENT_FACTORY = HttpClient.Factory.createDefault();

  /** Boolean system property that defines whether the tracing is enabled or not. */
  private static final String WEBDRIVER_REMOTE_ENABLE_TRACING = "webdriver.remote.enableTracing";

  private final ElementLocation elementLocation = new ElementLocation();
  private Level level = Level.FINE;
  private ErrorHandler errorHandler = new ErrorHandler();
  private final HttpClient.Factory clientFactory;
  private final ClientConfig clientConfig;
  private CommandExecutor executor;
  protected Capabilities capabilities;
  private @Nullable SessionId sessionId;
  private FileDetector fileDetector = new UselessFileDetector();
  private final ExecuteMethod executeMethod = new RemoteExecuteMethod(this);

  private JsonToWebElementConverter converter = new JsonToWebElementConverter(this);

  private final Logs remoteLogs = new RemoteLogs(executeMethod);

  @Nullable private Script remoteScript;

  @Nullable private Network remoteNetwork;

  private Optional<BiDi> biDi = Optional.empty();

  @Nullable private HasWebExtensions webExtensions;

  @Nullable private String traceRecordingPath;

  @Nullable private TraceRecorder recorder;

  @Nullable private BiDiPageData pageData;

  // For cglib
  @SuppressWarnings("DataFlowIssue")
  protected RemoteWebDriver() {
    this.capabilities = new ImmutableCapabilities();
    this.clientFactory = DEFAULT_CLIENT_FACTORY;
    this.clientConfig = ClientConfig.defaultConfig();
    this.executor = null;
  }

  public RemoteWebDriver(Capabilities capabilities) {
    this(getDefaultServerURL(), capabilities);
  }

  public RemoteWebDriver(Capabilities capabilities, boolean enableTracing) {
    this(getDefaultServerURL(), capabilities, enableTracing);
  }

  public RemoteWebDriver(URL remoteAddress, Capabilities capabilities) {
    this(remoteAddress, capabilities, ClientConfig.defaultConfig());
  }

  public RemoteWebDriver(URL remoteAddress, Capabilities capabilities, ClientConfig clientConfig) {
    this(
        remoteAddress,
        capabilities,
        clientConfig,
        Boolean.parseBoolean(System.getProperty(WEBDRIVER_REMOTE_ENABLE_TRACING, "true")));
  }

  // private to ensure the clientFactory is already wrapped into a TracedHttpClient.Factory in case
  // the enableTracing is true
  private RemoteWebDriver(
      Capabilities capabilities,
      HttpClient.Factory clientFactory,
      ClientConfig clientConfig,
      boolean enableTracing) {
    this(
        enableTracing
            ? new TracedCommandExecutor(
                new HttpCommandExecutor(
                    clientFactory.createClient(clientConfig), clientConfig.baseUrl()),
                OpenTelemetryTracer.getInstance())
            : new HttpCommandExecutor(
                clientFactory.createClient(clientConfig), clientConfig.baseUrl()),
        capabilities,
        clientFactory,
        clientConfig);
  }

  public RemoteWebDriver(URL remoteAddress, Capabilities capabilities, boolean enableTracing) {
    this(remoteAddress, capabilities, ClientConfig.defaultConfig(), enableTracing);
  }

  public RemoteWebDriver(
      URL remoteAddress,
      Capabilities capabilities,
      ClientConfig clientConfig,
      boolean enableTracing) {
    this(
        capabilities,
        enableTracing
            ? new TracedHttpClient.Factory(
                OpenTelemetryTracer.getInstance(), DEFAULT_CLIENT_FACTORY)
            : DEFAULT_CLIENT_FACTORY,
        clientConfig.baseUrl(remoteAddress),
        enableTracing);
  }

  // ignore WEBDRIVER_REMOTE_ENABLE_TRACING here, to allow extended external control
  public RemoteWebDriver(CommandExecutor executor, Capabilities capabilities) {
    this(executor, capabilities, DEFAULT_CLIENT_FACTORY, ClientConfig.defaultConfig());
  }

  // ignore WEBDRIVER_REMOTE_ENABLE_TRACING here, to allow extended external control
  public RemoteWebDriver(
      CommandExecutor executor, Capabilities capabilities, ClientConfig clientConfig) {
    this(executor, capabilities, DEFAULT_CLIENT_FACTORY, clientConfig);
  }

  /**
   * Creates a driver and starts a new session through the given executor.
   *
   * <p>Before the session starts, the current Selenium debug switches ({@code selenium.debug},
   * {@code selenium.webdriver.verbose} and {@code SE_DEBUG}) are applied to Selenium's logger, so a
   * switch set after this class was loaded still takes effect for this driver.
   *
   * @param executor the executor that sends commands to the remote end
   * @param capabilities the capabilities requested for the new session
   * @param clientFactory the factory used to create HTTP clients for this driver
   * @param clientConfig the HTTP client configuration used by this driver
   * @throws IllegalArgumentException if any argument is {@code null}
   * @throws SessionNotCreatedException if the remote end cannot start a session
   */
  // ignore WEBDRIVER_REMOTE_ENABLE_TRACING here, to allow extended external control
  public RemoteWebDriver(
      CommandExecutor executor,
      Capabilities capabilities,
      HttpClient.Factory clientFactory,
      ClientConfig clientConfig) {
    this.clientFactory = Require.nonNull("Client factory", clientFactory);
    this.clientConfig = Require.nonNull("Client config", clientConfig);
    this.executor = Require.nonNull("Command executor", executor);
    this.capabilities = Require.nonNull("Capabilities", capabilities);
    Debug.configureLogger();

    try {
      startSession(capabilities);
    } catch (RuntimeException e) {
      try {
        quit();
      } catch (Exception ignored) {
        // Ignore the clean-up exception. We'll propagate the original failure.
      }

      throw e;
    }
  }

  private static URL getDefaultServerURL() {
    try {
      return new URL(System.getProperty("webdriver.remote.server", "http://localhost:4444/"));
    } catch (MalformedURLException e) {
      throw new WebDriverException(e);
    }
  }

  @Beta
  public static RemoteWebDriverBuilder builder() {
    return new RemoteWebDriverBuilder();
  }

  @Nullable
  public SessionId getSessionId() {
    return sessionId;
  }

  protected void setSessionId(String opaqueKey) {
    sessionId = new SessionId(opaqueKey);
  }

  private Capabilities addRemoteUrl(Capabilities capabilities) {
    URI baseUri = clientConfig.baseUri();
    if (baseUri == null) {
      return capabilities;
    }
    MutableCapabilities withRemoteUrl = new MutableCapabilities(capabilities);
    withRemoteUrl.setCapability("se:remoteUrl", baseUri.toString());
    return withRemoteUrl;
  }

  protected void startSession(Capabilities capabilities) {
    checkNonW3CCapabilities(capabilities);
    checkChromeW3CFalse(capabilities);
    // Before any copy of the capabilities: the trace path is kept by the options object only.
    capabilities = prepareRecording(capabilities);
    capabilities = addRemoteUrl(capabilities);

    try {
      Response response = execute(DriverCommand.NEW_SESSION(singleton(capabilities)));

      if (response == null) {
        throw new SessionNotCreatedException(
            "The underlying command executor returned a null response.");
      }

      Object responseValue = response.getValue();

      if (responseValue == null) {
        throw new SessionNotCreatedException(
            "The underlying command executor returned a response without payload: " + response);
      }

      if (!(responseValue instanceof Map)) {
        throw new SessionNotCreatedException(
            "The underlying command executor returned a response with a non well formed payload: "
                + response);
      }

      @SuppressWarnings("unchecked")
      Map<String, Object> rawCapabilities = (Map<String, Object>) responseValue;
      MutableCapabilities returnedCapabilities = new MutableCapabilities(rawCapabilities);
      returnedCapabilities.setCapability(PLATFORM_NAME, resolvePlatform(rawCapabilities));

      this.capabilities = returnedCapabilities;
      sessionId = new SessionId(response.getSessionId());
      this.biDi = createBiDi();
      startRecording();
    } catch (Exception e) {
      // Without a session id quit() is a no-op, so this is the only chance to release the
      // executor's HTTP client and threads; with one, the constructor's quit() must still be able
      // to end the remote session before it closes the executor
      if (sessionId == null) {
        closeExecutor();
      }
      throw e;
    }
  }

  static Platform resolvePlatform(Map<String, Object> rawCapabilities) {
    String platformString = (String) rawCapabilities.get(PLATFORM_NAME);
    try {
      if (platformString == null || platformString.isEmpty()) {
        return Platform.ANY;
      } else {
        return Platform.fromString(platformString);
      }
    } catch (WebDriverException e) {
      // The server probably responded with a name matching the os.name
      // system property. Try to recover and parse this.
      return Platform.extractFromSysProperty(platformString);
    }
  }

  public ErrorHandler getErrorHandler() {
    return errorHandler;
  }

  public void setErrorHandler(ErrorHandler handler) {
    this.errorHandler = handler;
  }

  public ClientConfig getClientConfig() {
    return clientConfig;
  }

  /**
   * Returns the factory this driver uses to create HTTP clients, for example the BiDi WebSocket
   * client. Subclasses can use it to create their own clients with the same configuration (and
   * tracing, when enabled).
   *
   * @return the HTTP client factory of this driver
   */
  protected HttpClient.Factory getClientFactory() {
    return clientFactory;
  }

  public CommandExecutor getCommandExecutor() {
    return executor;
  }

  protected void setCommandExecutor(CommandExecutor executor) {
    this.executor = executor;
  }

  @Override
  public Capabilities getCapabilities() {
    return capabilities;
  }

  @Override
  public void get(String url) {
    execute(DriverCommand.GET(url));
  }

  @Override
  public String getTitle() {
    Response response = execute(DriverCommand.GET_TITLE);
    Object value = response.getValue();
    return value == null ? "" : value.toString();
  }

  @Override
  public String getCurrentUrl() {
    Response response = execute(DriverCommand.GET_CURRENT_URL);
    if (response == null || response.getValue() == null) {
      throw new WebDriverException("Remote browser did not respond to getCurrentUrl");
    }
    return response.getValue().toString();
  }

  @Override
  public <X> X getScreenshotAs(OutputType<X> outputType) throws WebDriverException {
    Response response = execute(DriverCommand.SCREENSHOT);
    Object result = response.getValue();
    if (result instanceof String) {
      String base64EncodedPng = (String) result;
      return outputType.convertFromBase64Png(base64EncodedPng);
    } else if (result instanceof byte[]) {
      return outputType.convertFromPngBytes((byte[]) result);
    } else {
      throw new RuntimeException(
          String.format(
              "Unexpected result for %s command: %s",
              DriverCommand.SCREENSHOT,
              result == null ? "null" : result.getClass().getName() + " instance"));
    }
  }

  @Override
  public Pdf print(PrintOptions printOptions) throws WebDriverException {
    Response response = execute(DriverCommand.PRINT_PAGE(printOptions));

    Object result = response.getValue();
    return new Pdf((String) requireNonNull(result));
  }

  private HasWebExtensions webExtensions() {
    if (webExtensions == null) {
      webExtensions = new RemoteWebExtensions(this);
    }
    return webExtensions;
  }

  @Override
  public WebExtension installWebExtension(Path path) {
    return webExtensions().installWebExtension(path);
  }

  @Override
  public WebExtension installWebExtension(Path path, WebExtensionOptions options) {
    return webExtensions().installWebExtension(path, options);
  }

  @Override
  public WebExtension installWebExtension(String base64Encoded) {
    return webExtensions().installWebExtension(base64Encoded);
  }

  @Override
  public WebExtension installWebExtension(String base64Encoded, WebExtensionOptions options) {
    return webExtensions().installWebExtension(base64Encoded, options);
  }

  @Override
  public void uninstallWebExtension(WebExtension extension) {
    webExtensions().uninstallWebExtension(extension);
  }

  @Override
  public WebElement findElement(By locator) {
    Require.nonNull("Locator", locator);

    return findElement(this, DriverCommand::FIND_ELEMENT, locator);
  }

  WebElement findElement(
      SearchContext context, BiFunction<String, Object, CommandPayload> findCommand, By locator) {

    return elementLocation.findElement(this, context, findCommand, locator);
  }

  @Override
  public List<WebElement> findElements(By locator) {
    Require.nonNull("Locator", locator);

    return findElements(this, DriverCommand::FIND_ELEMENTS, locator);
  }

  public List<WebElement> findElements(
      SearchContext context, BiFunction<String, Object, CommandPayload> findCommand, By locator) {

    return elementLocation.findElements(this, context, findCommand, locator);
  }

  protected void setFoundBy(SearchContext context, WebElement element, String by, String using) {
    if (element instanceof RemoteWebElement) {
      RemoteWebElement remoteElement = (RemoteWebElement) element;
      remoteElement.setFoundBy(context, by, using);
      remoteElement.setFileDetector(getFileDetector());
    }
  }

  @Override
  public String getPageSource() {
    return (String) execute(DriverCommand.GET_PAGE_SOURCE).getValue();
  }

  private Capabilities prepareRecording(Capabilities capabilities) {
    if (!(capabilities instanceof AbstractDriverOptions)) {
      return capabilities;
    }
    traceRecordingPath = ((AbstractDriverOptions<?>) capabilities).getTraceRecordingPath();
    if (traceRecordingPath == null || capabilities.getCapability("webSocketUrl") != null) {
      return capabilities;
    }
    // Console and network data come from the bidirectional connection, so ask for it.
    MutableCapabilities withBiDi = new MutableCapabilities(capabilities);
    withBiDi.setCapability("webSocketUrl", true);
    return withBiDi;
  }

  private void startRecording() {
    if (traceRecordingPath == null) {
      return;
    }
    Platform platform = capabilities.getPlatformName();
    Trace trace =
        new Trace(
            capabilities.getBrowserName(),
            platform == null ? "" : platform.toString().toLowerCase(Locale.ROOT),
            System.currentTimeMillis());
    if (biDi.isPresent()) {
      try {
        pageData = BiDiPageData.start(biDi.get(), trace);
      } catch (RuntimeException e) {
        LOG.log(Level.FINE, "Could not subscribe to page data for the trace", e);
      }
    }
    if (pageData == null) {
      LOG.warning(
          "The session is recorded without console and network data, because the browser did not"
              + " open a bidirectional connection.");
    }
    BiDiPageData page = pageData;
    recorder =
        new TraceRecorder(
            trace, page == null ? this::recordScreenshot : page, System::currentTimeMillis);
  }

  // Ends the last step while the browser can still be captured, before the session closes.
  private void stopRecording() {
    TraceRecorder recording = recorder;
    if (recording != null) {
      recording.endOpenStep();
    }
    BiDiPageData page = pageData;
    pageData = null;
    if (page != null) {
      page.stop();
    }
  }

  private byte @Nullable [] recordScreenshot() {
    try {
      Object base64 = execute(DriverCommand.SCREENSHOT).getValue();
      return base64 instanceof String ? Base64.getMimeDecoder().decode((String) base64) : null;
    } catch (RuntimeException e) {
      // Some pages cannot be captured, such as while an alert is open; the step stays without one.
      LOG.log(Level.FINE, "Could not take a screenshot for the trace", e);
      return null;
    }
  }

  private void writeRecording() {
    TraceRecorder finished = recorder;
    String path = traceRecordingPath;
    recorder = null;
    if (finished == null || path == null) {
      return;
    }
    finished.endOpenStep();
    try {
      TraceArchive.write(finished.trace(), Path.of(path));
      LOG.info("Trace written to " + path);
    } catch (IOException | RuntimeException e) {
      LOG.log(Level.WARNING, "Could not write the trace to " + path, e);
    }
  }

  private Optional<BiDi> createBiDi() {
    Object rawUrl = this.capabilities.getCapability("webSocketUrl");
    if (!(rawUrl instanceof String)) {
      return Optional.empty();
    }
    String webSocketUrl = ((String) rawUrl).trim();
    URI wsUri;
    try {
      wsUri = new URI(webSocketUrl);
    } catch (URISyntaxException e) {
      LOG.log(
          Level.WARNING,
          "BiDi was requested but the remote end returned an invalid webSocketUrl.",
          e);
      return Optional.empty();
    }
    String scheme = wsUri.getScheme();
    if (scheme == null || (!scheme.equalsIgnoreCase("ws") && !scheme.equalsIgnoreCase("wss"))) {
      LOG.warning("BiDi was requested but the remote end did not return a valid webSocketUrl.");
      return Optional.empty();
    }
    ClientConfig wsConfig = this.clientConfig.baseUri(wsUri);
    HttpClient wsClient = this.clientFactory.createClient(wsConfig);
    try {
      Connection biDiConnection = new Connection(wsClient, wsUri.toString());
      return Optional.of(new BiDi(biDiConnection, wsConfig.wsTimeout()));
    } catch (RuntimeException e) {
      wsClient.close();
      LOG.log(
          Level.WARNING,
          "BiDi was requested but the WebSocket connection could not be established.",
          e);
      return Optional.empty();
    }
  }

  @Deprecated(since = "4.46", forRemoval = true)
  @Override
  public Optional<BiDi> maybeGetBiDi() {
    return biDi;
  }

  // Calls maybeGetBiDi() rather than reading the private field directly so that subclasses
  // that override maybeGetBiDi() (e.g. AppiumDriver) are not broken before they migrate to
  // overriding getHandle(). Remove the @SuppressWarnings and switch to the field once
  // maybeGetBiDi() is deleted.
  @SuppressWarnings("deprecation")
  @Override
  public Handle getHandle() {
    return maybeGetBiDi()
        .map(BiDi::asHandle)
        .orElseThrow(() ->
            new BiDiException(
                "Check if this browser version supports BiDi and if the"
                    + " 'webSocketUrl: true' capability is set."));
  }

  // Misc

  @Override
  public void close() {
    if (this instanceof HasDevTools) {
      // This is a brute force approach to "solving" the problem of a hanging
      // CDP connection. Take a look at
      // https://github.com/aslushnikov/getting-started-with-cdp#session-hierarchy
      // to get up to speed, but essentially if the page session of the
      // first browser window is closed, the next CDP command will hang
      // indefinitely. To prevent that from happening, we close the current
      // connection. The next CDP command _should_ make us reconnect

      try {
        ((HasDevTools) this).maybeGetDevTools().ifPresent(DevTools::disconnectSession);
      } catch (ConnectionFailedException unableToEstablishWebsocketConnection) {
        LOG.log(
            SEVERE, "Failed to disconnect DevTools session", unableToEstablishWebsocketConnection);
      }
    }

    Response response = execute(DriverCommand.CLOSE);
    Object value = response.getValue();
    List<String> windowHandles = (ArrayList<String>) value;

    if (windowHandles.isEmpty()) {
      // If no top-level browsing contexts are open after calling close, it indicates that the
      // WebDriver session is closed.
      // If the WebDriver session is closed, the BiDi session also needs to be closed.
      biDi.ifPresent(BiDi::close);
    }
  }

  @Override
  public void quit() {
    // no-op if session id is null. We're only going to make ourselves unhappy
    if (sessionId == null) {
      return;
    }

    try {
      if (this instanceof HasDevTools) {
        ((HasDevTools) this).maybeGetDevTools().ifPresent(DevTools::close);
      }

      stopRecording();
      biDi.ifPresent(BiDi::close);

      execute(DriverCommand.QUIT);
    } finally {
      sessionId = null;
      closeExecutor();
      writeRecording();
    }
  }

  private void closeExecutor() {
    if (!(executor instanceof Closeable)) {
      return;
    }
    try {
      ((Closeable) executor).close();
    } catch (Exception e) {
      // Never mask the failure (or success) of the operation that triggered the clean-up
      LOG.log(Level.FINE, "Failed to close the command executor", e);
    }
  }

  @Override
  @SuppressWarnings({"unchecked"})
  public Set<String> getWindowHandles() {
    Response response = execute(DriverCommand.GET_WINDOW_HANDLES);
    Object value = response.getValue();
    try {
      List<String> returnedValues = (List<String>) value;
      return new LinkedHashSet<>(returnedValues);
    } catch (ClassCastException ex) {
      throw new WebDriverException(
          "Returned value cannot be converted to List<String>: " + value, ex);
    }
  }

  @Override
  public String getWindowHandle() {
    return String.valueOf(execute(DriverCommand.GET_CURRENT_WINDOW_HANDLE).getValue());
  }

  @Override
  public @Nullable Object executeScript(String script, @Nullable Object... args) {
    List<Object> convertedArgs =
        Stream.of(args).map(new WebElementToJsonConverter()).collect(Collectors.toList());

    return execute(DriverCommand.EXECUTE_SCRIPT(script, convertedArgs)).getValue();
  }

  @Nullable
  @Override
  public Object executeAsyncScript(String script, @Nullable Object... args) {
    List<Object> convertedArgs =
        Stream.of(args).map(new WebElementToJsonConverter()).collect(Collectors.toList());

    return execute(DriverCommand.EXECUTE_ASYNC_SCRIPT(script, convertedArgs)).getValue();
  }

  @Override
  public TargetLocator switchTo() {
    return new RemoteTargetLocator();
  }

  @Override
  public Navigation navigate() {
    return new RemoteNavigation();
  }

  @Override
  public Options manage() {
    return new RemoteWebDriverOptions();
  }

  public Script script() {
    if (this.remoteScript == null) {
      this.remoteScript = new RemoteScript(this);
    }
    return this.remoteScript;
  }

  public Network network() {
    if (this.remoteNetwork == null) {
      this.remoteNetwork = new RemoteNetwork(this);
    }
    return this.remoteNetwork;
  }

  protected JsonToWebElementConverter getElementConverter() {
    return converter;
  }

  protected void setElementConverter(JsonToWebElementConverter converter) {
    this.converter = Require.nonNull("Element converter", converter);
  }

  /**
   * Sets the RemoteWebDriver's client log level.
   *
   * @param level The log level to use.
   */
  public void setLogLevel(Level level) {
    this.level = level;
    LOG.setLevel(level);
  }

  @Nullable
  protected Response execute(CommandPayload payload) {
    TraceRecorder recording = recorder;
    if (recording == null) {
      return send(payload);
    }
    recording.beforeCommand(
        ApiCall.from(
            StackWalker.getInstance()
                .walk(frames ->
                    frames
                        .map(StackWalker.StackFrame::toStackTraceElement)
                        .collect(Collectors.toList()))),
        payload.getParameters());
    String error = null;
    try {
      Response response = send(payload);
      BiDiPageData page = pageData;
      if (page != null && DriverCommand.SWITCH_TO_WINDOW.equals(payload.getName())) {
        page.switchedTo(String.valueOf(payload.getParameters().get("handle")));
      }
      return response;
    } catch (RuntimeException e) {
      error = firstLine(e.getMessage());
      throw e;
    } finally {
      recording.afterCommand(error);
    }
  }

  private static String firstLine(@Nullable String message) {
    if (message == null) {
      return "";
    }
    int end = message.indexOf('\n');
    return end < 0 ? message : message.substring(0, end);
  }

  @Nullable
  private Response send(CommandPayload payload) {
    Command command = new Command(sessionId, payload);
    Response response;

    long start = System.currentTimeMillis();
    String currentName = Thread.currentThread().getName();
    Thread.currentThread()
        .setName(
            String.format("Forwarding %s on session %s to remote", command.getName(), sessionId));
    try {
      log(sessionId, command.getName(), command, When.BEFORE);
      response = executor.execute(command);
      log(sessionId, command.getName(), response, When.AFTER);

      if (response == null) {
        return null;
      }

      // Unwrap the response value by converting any JSON objects of the form
      // {"ELEMENT": id} to RemoteWebElements.
      Object value = getElementConverter().apply(response.getValue());
      response.setValue(value);
    } catch (Throwable e) {
      log(sessionId, command.getName(), e.getMessage(), When.EXCEPTION);
      WebDriverException toThrow;
      if (command.getName().equals(DriverCommand.NEW_SESSION)) {
        if (e instanceof SessionNotCreatedException) {
          toThrow = (WebDriverException) e;
        } else {
          // When this exception comes from a remote end, the real cause is usually hidden in the
          // cause. Let's try to rescue it and display it at the top level.
          String cause = e.getCause() != null ? " " + e.getCause().getMessage() : "";
          toThrow =
              new SessionNotCreatedException(
                  "Possible causes are invalid address of the remote server or browser start-up"
                      + " failure."
                      + cause,
                  e);
        }
      } else if (e instanceof WebDriverException) {
        toThrow = (WebDriverException) e;
      } else if (e instanceof ConnectionException) {
        ConnectionException cause = (ConnectionException) e;
        toThrow =
            new UnreachableBrowserException(
                "Error communicating with the remote browser at " + cause.uri(), cause);
      } else {
        toThrow =
            new UnreachableBrowserException(
                "Error communicating with the remote browser. It may have died.", e);
      }
      populateWebDriverException(toThrow);
      // Showing full command information when user is debugging
      // Avoid leaking user/pwd values for authenticated Grids.
      if (toThrow instanceof UnreachableBrowserException && !Debug.isDebugging()) {
        toThrow.addInfo(
            "Command",
            "["
                + command.getSessionId()
                + ", "
                + command.getName()
                + " "
                + command.getParameters().keySet()
                + "]");
      } else {
        toThrow.addInfo("Command", command.toString());
      }
      throw toThrow;
    } finally {
      Thread.currentThread().setName(currentName);
    }

    try {
      errorHandler.throwIfResponseFailed(response, System.currentTimeMillis() - start);
    } catch (WebDriverException ex) {
      populateWebDriverException(ex);
      ex.addInfo("Command", command.toString());
      throw ex;
    }
    return response;
  }

  private void populateWebDriverException(WebDriverException ex) {
    ex.addInfo(WebDriverException.DRIVER_INFO, this.getClass().getName());
    if (getSessionId() != null) {
      ex.addInfo(WebDriverException.SESSION_ID, getSessionId().toString());
    }
    if (getCapabilities() != null) {
      ex.addInfo("Capabilities", getCapabilities().toString());
    }
  }

  protected Response execute(String driverCommand, Map<String, ?> parameters) {
    return execute(new CommandPayload(driverCommand, parameters));
  }

  protected Response execute(String command) {
    return execute(command, Map.of());
  }

  protected ExecuteMethod getExecuteMethod() {
    return executeMethod;
  }

  @Override
  public void perform(Collection<Sequence> actions) {
    execute(DriverCommand.ACTIONS(actions));
  }

  @Override
  public void resetInputState() {
    execute(DriverCommand.CLEAR_ACTIONS_STATE);
  }

  @Override
  public VirtualAuthenticator addVirtualAuthenticator(VirtualAuthenticatorOptions options) {
    String authenticatorId =
        (String) execute(DriverCommand.ADD_VIRTUAL_AUTHENTICATOR, options.toMap()).getValue();
    return new RemoteVirtualAuthenticator(authenticatorId);
  }

  @Override
  public void removeVirtualAuthenticator(VirtualAuthenticator authenticator) {
    execute(
        DriverCommand.REMOVE_VIRTUAL_AUTHENTICATOR,
        Map.of("authenticatorId", authenticator.getId()));
  }

  @Override
  public boolean isDownloadsEnabled() {
    return HasDownloads.isDownloadsEnabled(capabilities);
  }

  /**
   * Retrieves the names of the files downloaded by browser.
   *
   * @return A list containing the names of the downloaded files.
   * @throws WebDriverException if capability to enable downloads is not set
   * @deprecated Use method {@link #getDownloadedFiles()} instead
   */
  @Override
  @SuppressWarnings("unchecked")
  @Deprecated
  public List<String> getDownloadableFiles() {
    requireDownloadsEnabled(capabilities);

    Response response = execute(DriverCommand.GET_DOWNLOADABLE_FILES);
    Map<String, Object> value = (Map<String, Object>) response.getValue();
    return (List<String>) value.get("names");
  }

  /**
   * Retrieves the list of files downloaded by browser.
   *
   * @return A list containing the names, size etc. of the downloaded files.
   * @throws WebDriverException if capability to enable downloads is not set
   */
  @Override
  @SuppressWarnings("unchecked")
  public List<DownloadedFile> getDownloadedFiles() {
    requireDownloadsEnabled(capabilities);

    Response response = execute(DriverCommand.GET_DOWNLOADABLE_FILES);
    Map<String, Object> value = (Map<String, Object>) response.getValue();
    List<Map<String, Object>> files = (List<Map<String, Object>>) value.get("files");
    return files.stream()
        .map(file ->
            new DownloadedFile(
                (String) file.get("name"),
                (Long) file.get("creationTime"),
                (Long) file.get("lastModifiedTime"),
                (Long) file.get("size")))
        .collect(Collectors.toUnmodifiableList());
  }

  /**
   * Downloads a file from the specified location.
   *
   * @param fileName the name of the file to download
   * @param targetLocation the location where the file should be downloaded
   * @throws IOException if an I/O error occurs during the file download
   */
  @SuppressWarnings("unchecked")
  @Override
  public void downloadFile(String fileName, Path targetLocation) throws IOException {
    requireDownloadsEnabled(capabilities);

    Response response =
        execute(
            DriverCommand.DOWNLOAD_FILE,
            Map.of("name", fileName, "format", MediaType.OCTET_STREAM.toString()));
    if (response.getValue() instanceof Contents.Supplier) {
      // Selenium Grid 4.40.0 or newer
      Contents.Supplier content = (Contents.Supplier) response.getValue();
      try (InputStream fileContent = content.get()) {
        Files.createDirectories(targetLocation);
        Files.copy(new BufferedInputStream(fileContent), targetLocation.resolve(fileName));
      }
    } else if (response.getValue() instanceof Map) {
      // Selenium Grid 4.39.0 or older
      String contents = ((Map<String, String>) response.getValue()).get("contents");
      Zip.unzip(contents, targetLocation.toFile());
    } else {
      throw new UnsupportedOperationException("Unexpected grid response: " + response);
    }
  }

  /**
   * Deletes all downloadable files.
   *
   * @throws WebDriverException capability to enable downloads must be set
   */
  @Override
  public void deleteDownloadableFiles() {
    requireDownloadsEnabled(capabilities);

    execute(DriverCommand.DELETE_DOWNLOADABLE_FILES);
  }

  /**
   * Fires a custom session event to the remote server event bus. This allows test code to trigger
   * server-side utilities that subscribe to the event bus.
   *
   * <p>Example usage:
   *
   * <pre>{@code
   * // Simple event
   * driver.fireSessionEvent("test:started");
   *
   * // Event with payload
   * driver.fireSessionEvent("test:failed", Map.of(
   *     "testName", "LoginTest",
   *     "error", "Element not found"
   * ));
   * }</pre>
   *
   * @param eventType the type of event (e.g., "test:failed", "log:collect", "marker:add")
   * @param payload optional data to include with the event (maybe null or empty)
   * @return the response data from the server
   * @throws WebDriverException if the event cannot be fired
   */
  public Map<String, Object> fireSessionEvent(
      String eventType, @Nullable Map<String, Object> payload) {
    Response response = execute(DriverCommand.FIRE_SESSION_EVENT(eventType, payload));
    return (Map<String, Object>) response.getValue();
  }

  /**
   * Fires a custom session event to the remote server event bus without a payload.
   *
   * @param eventType the type of event (e.g., "test:started", "log:collect")
   * @return the response data from the server
   * @throws WebDriverException if the event cannot be fired
   * @see #fireSessionEvent(String, Map)
   */
  public Map<String, Object> fireSessionEvent(String eventType) {
    return fireSessionEvent(eventType, null);
  }

  @Override
  public void setDelayEnabled(boolean enabled) {
    execute(DriverCommand.SET_DELAY_ENABLED(enabled));
  }

  @Override
  public void resetCooldown() {
    execute(DriverCommand.RESET_COOLDOWN);
  }

  @Nullable
  @Override
  public FederatedCredentialManagementDialog getFederatedCredentialManagementDialog() {
    FederatedCredentialManagementDialog dialog = new FedCmDialogImpl(executeMethod);
    try {
      // As long as this does not throw, we're good.
      dialog.getDialogType();
      return dialog;
    } catch (NoAlertPresentException e) {
      return null;
    }
  }

  /**
   * Override this to be notified at key points in the execution of a command.
   *
   * @param sessionId the session id.
   * @param commandName the command that is being executed.
   * @param toLog any data that might be interesting.
   * @param when verb tense of "Execute" to prefix message
   */
  protected void log(@Nullable SessionId sessionId, String commandName, Object toLog, When when) {
    if (!LOG.isLoggable(level)) {
      return;
    }
    String text = String.valueOf(toLog);
    if (commandName.equals(DriverCommand.EXECUTE_SCRIPT)
        || commandName.equals(DriverCommand.EXECUTE_ASYNC_SCRIPT)) {
      if (text.length() > 100 && Boolean.getBoolean("webdriver.remote.shorten_log_messages")) {
        text = text.substring(0, 100) + "...";
      }
    } else if (commandName.equals(DriverCommand.NEW_SESSION) && toLog instanceof Response) {
      Response responseToLog = (Response) toLog;
      try {
        Map<String, Object> value = (Map<String, Object>) responseToLog.getValue();
        text = new MutableCapabilities(value).toString();
      } catch (ClassCastException ex) {
        // keep existing text
      }
    }

    // No need to log a base64 encoded responses.
    if ((commandName.equals(DriverCommand.SCREENSHOT)
            || commandName.equals(DriverCommand.ELEMENT_SCREENSHOT)
            || commandName.equals(DriverCommand.PRINT_PAGE)
            || commandName.equals("fullPageScreenshot"))
        && toLog instanceof Response) {
      Response responseToLog = (Response) toLog;
      Response copyToLog = new Response(new SessionId((responseToLog).getSessionId()));
      copyToLog.setValue(String.format("*%s response suppressed*", commandName));
      copyToLog.setState(responseToLog.getState());
      text = String.valueOf(copyToLog);
    }
    switch (when) {
      case BEFORE:
        LOG.log(level, "Executing: {0} {1}", new Object[] {commandName, text});
        break;
      case AFTER:
        LOG.log(level, "Executed: {0} {1}", new Object[] {commandName, text});
        break;
      case EXCEPTION:
        LOG.log(level, "Exception: {0} {1}", new Object[] {commandName, text});
        break;
      default:
        LOG.log(level, text);
        break;
    }
  }

  private void checkNonW3CCapabilities(Capabilities capabilities) {
    // Throwing warnings for non-W3C WebDriver compliant capabilities
    List<String> invalid =
        capabilities.asMap().keySet().stream()
            .filter(key -> !(new AcceptedW3CCapabilityKeys().test(key)))
            .collect(Collectors.toList());

    if (!invalid.isEmpty()) {
      LOG.log(
          Level.WARNING,
          () ->
              String.format(
                  "Support for Legacy Capabilities is deprecated; You are sending the following"
                      + " invalid capabilities: %s; Please update to W3C Syntax:"
                      + " https://www.selenium.dev/blog/2022/legacy-protocol-support/",
                  invalid));
    }
  }

  private void checkChromeW3CFalse(Capabilities capabilities) {
    // Throwing warnings when the user sets `w3c: false` inside `goog:chromeOptions`
    if (Browser.CHROME.is(capabilities) && capabilities.asMap().containsKey("goog:chromeOptions")) {
      Object capability = capabilities.getCapability("goog:chromeOptions");
      boolean w3c = true;
      if ((capability instanceof Map)) {
        Object rawW3C = ((Map<?, ?>) capability).get("w3c");
        w3c = rawW3C == null || Boolean.parseBoolean(String.valueOf(rawW3C));
      }
      if (!w3c) {
        throw new WebDriverException(
            "Setting 'w3c: false' inside 'goog:chromeOptions' will no longer be supported Please"
                + " update to W3C Syntax:"
                + " https://www.selenium.dev/blog/2022/legacy-protocol-support/");
      }
    }
  }

  public FileDetector getFileDetector() {
    return fileDetector;
  }

  /**
   * Set the file detector to be used when sending keyboard input. By default, this is set to a file
   * detector that does nothing.
   *
   * @param detector The detector to use. Must not be null.
   * @see FileDetector
   * @see LocalFileDetector
   * @see UselessFileDetector
   */
  public void setFileDetector(FileDetector detector) {
    Require.nonNull("File detector", detector);
    fileDetector = detector;
  }

  @Override
  public String toString() {
    Capabilities caps = getCapabilities();
    if (caps == null) {
      return super.toString();
    }

    Object platformName = caps.getCapability(PLATFORM_NAME);
    if (platformName == null) {
      platformName = "unknown";
    }

    return String.format(
        "%s: %s on %s (%s)",
        getClass().getSimpleName(), caps.getBrowserName(), platformName, getSessionId());
  }

  public enum When {
    BEFORE,
    AFTER,
    EXCEPTION
  }

  protected class RemoteWebDriverOptions implements Options {

    @Override
    @Beta
    public Logs logs() {
      return remoteLogs;
    }

    @Override
    public void addCookie(Cookie cookie) {
      cookie.validate();
      execute(DriverCommand.ADD_COOKIE(cookie));
    }

    @Override
    public void deleteCookieNamed(String name) {
      Require.nonBlank("Cookie name", name);
      execute(DriverCommand.DELETE_COOKIE(name));
    }

    @Override
    public void deleteCookie(Cookie cookie) {
      deleteCookieNamed(cookie.getName());
    }

    @Override
    public void deleteAllCookies() {
      execute(DriverCommand.DELETE_ALL_COOKIES);
    }

    @Override
    @SuppressWarnings({"unchecked"})
    public Set<Cookie> getCookies() {
      Object returned = execute(DriverCommand.GET_ALL_COOKIES).getValue();

      Set<Cookie> toReturn = new HashSet<>();

      if (!(returned instanceof Collection)) {
        return toReturn;
      }

      ((Collection<?>) returned)
          .stream()
              .map(o -> (Map<String, Object>) o)
              .map(rawCookie -> {
                // JSON object keys are defined in
                // https://w3c.github.io/webdriver/#dfn-table-for-cookie-conversion.
                Cookie.Builder builder =
                    new Cookie.Builder(
                            (String) rawCookie.get("name"), (String) rawCookie.get("value"))
                        .path((String) rawCookie.get("path"))
                        .domain((String) rawCookie.get("domain"))
                        .isSecure(
                            rawCookie.containsKey("secure") && (Boolean) rawCookie.get("secure"))
                        .isHttpOnly(
                            rawCookie.containsKey("httpOnly")
                                && (Boolean) rawCookie.get("httpOnly"))
                        .sameSite((String) rawCookie.get("sameSite"));

                Number expiryNum = (Number) rawCookie.get("expiry");
                builder.expiresOn(
                    expiryNum == null ? null : new Date(SECONDS.toMillis(expiryNum.longValue())));
                return builder.build();
              })
              .forEach(toReturn::add);

      return toReturn;
    }

    @Nullable
    @Override
    public Cookie getCookieNamed(String name) {
      Require.nonBlank("Cookie name", name);
      Set<Cookie> allCookies = getCookies();
      for (Cookie cookie : allCookies) {
        if (cookie.getName().equals(name)) {
          return cookie;
        }
      }
      return null;
    }

    @Override
    public Timeouts timeouts() {
      return new RemoteTimeouts();
    }

    @Override
    @Beta
    public Window window() {
      return new RemoteWindow();
    }

    protected class RemoteTimeouts implements Timeouts {

      @Override
      public Timeouts implicitlyWait(Duration duration) {
        execute(DriverCommand.SET_IMPLICIT_WAIT_TIMEOUT(duration));
        return this;
      }

      @Override
      public Duration getImplicitWaitTimeout() {
        Response response = execute(DriverCommand.GET_TIMEOUTS);
        Map<String, Object> rawSize = (Map<String, Object>) response.getValue();
        long timeout = ((Number) rawSize.get("implicit")).longValue();
        return Duration.ofMillis(timeout);
      }

      @Override
      public Timeouts scriptTimeout(Duration duration) {
        execute(DriverCommand.SET_SCRIPT_TIMEOUT(duration));
        return this;
      }

      @Override
      public Duration getScriptTimeout() {
        Response response = execute(DriverCommand.GET_TIMEOUTS);
        Map<String, Object> rawSize = (Map<String, Object>) response.getValue();
        long timeout = ((Number) rawSize.get("script")).longValue();
        return Duration.ofMillis(timeout);
      }

      @Override
      public Timeouts pageLoadTimeout(Duration duration) {
        execute(DriverCommand.SET_PAGE_LOAD_TIMEOUT(duration));
        return this;
      }

      @Override
      public Duration getPageLoadTimeout() {
        Response response = execute(DriverCommand.GET_TIMEOUTS);
        Map<String, Object> rawSize = (Map<String, Object>) response.getValue();
        long timeout = ((Number) rawSize.get("pageLoad")).longValue();
        return Duration.ofMillis(timeout);
      }
    } // timeouts class.

    @Beta
    protected class RemoteWindow implements Window {
      @Override
      @SuppressWarnings({"unchecked"})
      public Dimension getSize() {
        Response response = execute(DriverCommand.GET_CURRENT_WINDOW_SIZE);

        Map<String, Object> rawSize = (Map<String, Object>) response.getValue();

        int width = ((Number) rawSize.get("width")).intValue();
        int height = ((Number) rawSize.get("height")).intValue();

        return new Dimension(width, height);
      }

      @Override
      public void setSize(Dimension targetSize) {
        execute(DriverCommand.SET_CURRENT_WINDOW_SIZE(targetSize));
      }

      @Override
      @SuppressWarnings("unchecked")
      public Point getPosition() {
        Response response = execute(DriverCommand.GET_CURRENT_WINDOW_POSITION());
        Map<String, Object> rawPoint = (Map<String, Object>) response.getValue();

        int x = ((Number) rawPoint.get("x")).intValue();
        int y = ((Number) rawPoint.get("y")).intValue();

        return new Point(x, y);
      }

      @Override
      public void setPosition(Point targetPosition) {
        execute(DriverCommand.SET_CURRENT_WINDOW_POSITION(targetPosition));
      }

      @Override
      public void maximize() {
        execute(DriverCommand.MAXIMIZE_CURRENT_WINDOW);
      }

      @Override
      public void minimize() {
        execute(DriverCommand.MINIMIZE_CURRENT_WINDOW);
      }

      @Override
      public void fullscreen() {
        execute(DriverCommand.FULLSCREEN_CURRENT_WINDOW);
      }
    }
  }

  private class RemoteNavigation implements Navigation {

    @Override
    public void back() {
      execute(DriverCommand.GO_BACK);
    }

    @Override
    public void forward() {
      execute(DriverCommand.GO_FORWARD);
    }

    @Override
    public void to(String url) {
      get(url);
    }

    @Override
    public void to(URL url) {
      get(String.valueOf(url));
    }

    @Override
    public void refresh() {
      execute(DriverCommand.REFRESH);
    }
  }

  protected class RemoteTargetLocator implements TargetLocator {

    @Override
    public WebDriver frame(int frameIndex) {
      execute(DriverCommand.SWITCH_TO_FRAME(frameIndex));
      return RemoteWebDriver.this;
    }

    @Override
    public WebDriver frame(String frameName) {
      String name = Css.escape(frameName);
      List<WebElement> frameElements =
          RemoteWebDriver.this.findElements(
              By.cssSelector("frame[name='" + name + "'],iframe[name='" + name + "']"));
      if (frameElements.isEmpty()) {
        frameElements =
            RemoteWebDriver.this.findElements(By.cssSelector("frame#" + name + ",iframe#" + name));
      }
      if (frameElements.isEmpty()) {
        throw new NoSuchFrameException("No frame element found by name or id " + frameName);
      }
      return frame(frameElements.get(0));
    }

    @Override
    public WebDriver frame(WebElement frameElement) {
      Object elementAsJson = new WebElementToJsonConverter().apply(frameElement);
      execute(DriverCommand.SWITCH_TO_FRAME(elementAsJson));
      return RemoteWebDriver.this;
    }

    @Override
    public WebDriver parentFrame() {
      execute(DriverCommand.SWITCH_TO_PARENT_FRAME);
      return RemoteWebDriver.this;
    }

    @Override
    public WebDriver window(String windowHandleOrName) {
      try {
        execute(DriverCommand.SWITCH_TO_WINDOW(windowHandleOrName));
        return RemoteWebDriver.this;
      } catch (NoSuchWindowException nsw) {
        // simulate search by name
        String original = getWindowHandle();
        for (String handle : getWindowHandles()) {
          try {
            execute(DriverCommand.SWITCH_TO_WINDOW(handle));
            if (windowHandleOrName.equals(executeScript("return window.name"))) {
              return RemoteWebDriver.this; // found by name
            }
          } catch (NoSuchWindowException nswe) {
            // swallow
          }
        }
        execute(DriverCommand.SWITCH_TO_WINDOW(original));
        throw nsw;
      }
    }

    @Override
    public WebDriver newWindow(WindowType typeHint) {
      Response response = execute(DriverCommand.SWITCH_TO_NEW_WINDOW(typeHint));
      String newWindowHandle = ((Map<String, Object>) response.getValue()).get("handle").toString();
      switchTo().window(newWindowHandle);
      return RemoteWebDriver.this;
    }

    @Override
    public WebDriver defaultContent() {
      execute(DriverCommand.SWITCH_TO_FRAME(null));
      return RemoteWebDriver.this;
    }

    @Override
    public WebElement activeElement() {
      Response response = execute(DriverCommand.GET_ACTIVE_ELEMENT);
      return (WebElement) response.getValue();
    }

    @Override
    public Alert alert() {
      execute(DriverCommand.GET_ALERT_TEXT);
      return new RemoteAlert();
    }
  }

  private class RemoteAlert implements Alert {

    public RemoteAlert() {}

    @Override
    public void dismiss() {
      execute(DriverCommand.DISMISS_ALERT);
    }

    @Override
    public void accept() {
      execute(DriverCommand.ACCEPT_ALERT);
    }

    @Override
    public String getText() {
      return (String) execute(DriverCommand.GET_ALERT_TEXT).getValue();
    }

    /**
     * @param keysToSend character sequence to send to the alert
     * @throws IllegalArgumentException if keysToSend is null
     */
    @Override
    public void sendKeys(String keysToSend) {
      Require.nonNull("Keys to send", keysToSend, "should be a not null CharSequence");
      execute(DriverCommand.SET_ALERT_VALUE(keysToSend));
    }
  }

  private class RemoteVirtualAuthenticator implements VirtualAuthenticator {
    private final String id;

    public RemoteVirtualAuthenticator(final String id) {
      this.id = Require.nonNull("Id", id);
    }

    @Override
    public String getId() {
      return id;
    }

    @Override
    public void addCredential(Credential credential) {
      execute(
          DriverCommand.ADD_CREDENTIAL,
          Stream.concat(
                  credential.toMap().entrySet().stream(),
                  Stream.of(Map.entry("authenticatorId", id)))
              .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    @Override
    public List<Credential> getCredentials() {
      List<Map<String, Object>> response =
          (List<Map<String, Object>>)
              execute(DriverCommand.GET_CREDENTIALS, Map.of("authenticatorId", id)).getValue();
      return response.stream().map(Credential::fromMap).collect(Collectors.toList());
    }

    @Override
    public void removeCredential(byte[] credentialId) {
      removeCredential(Base64.getUrlEncoder().encodeToString(credentialId));
    }

    @Override
    public void removeCredential(String credentialId) {
      execute(
          DriverCommand.REMOVE_CREDENTIAL,
          Map.of("authenticatorId", id, "credentialId", credentialId));
    }

    @Override
    public void removeAllCredentials() {
      execute(DriverCommand.REMOVE_ALL_CREDENTIALS, Map.of("authenticatorId", id));
    }

    @Override
    public void setUserVerified(boolean verified) {
      execute(
          DriverCommand.SET_USER_VERIFIED,
          Map.of("authenticatorId", id, "isUserVerified", verified));
    }
  }
}
