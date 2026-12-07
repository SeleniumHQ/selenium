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

package org.openqa.selenium.grid.node.local;

import static org.openqa.selenium.remote.http.HttpMethod.DELETE;

import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.ImmutableCapabilities;
import org.openqa.selenium.NoSuchSessionException;
import org.openqa.selenium.RetrySessionRequestException;
import org.openqa.selenium.SessionNotCreatedException;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.events.EventBus;
import org.openqa.selenium.grid.data.CreateSessionRequest;
import org.openqa.selenium.grid.data.NodeId;
import org.openqa.selenium.grid.data.SessionClosedData;
import org.openqa.selenium.grid.data.SessionClosedEvent;
import org.openqa.selenium.grid.data.SessionClosedReason;
import org.openqa.selenium.grid.node.ActiveSession;
import org.openqa.selenium.grid.node.SessionFactory;
import org.openqa.selenium.grid.node.relay.RelaySessionFactory;
import org.openqa.selenium.internal.Either;
import org.openqa.selenium.internal.Require;
import org.openqa.selenium.remote.SessionId;
import org.openqa.selenium.remote.WebDriverInfo;
import org.openqa.selenium.remote.http.HttpHandler;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;

public class SessionSlot
    implements HttpHandler,
        Function<CreateSessionRequest, Either<WebDriverException, ActiveSession>>,
        Predicate<Capabilities> {

  private static final Logger LOG = Logger.getLogger(SessionSlot.class.getName());
  private final EventBus bus;
  private final UUID id;
  private final Capabilities stereotype;
  private final SessionFactory factory;
  private final AtomicBoolean reserved = new AtomicBoolean(false);
  private final boolean supportingCdp;
  private final boolean supportingBiDi;
  private final AtomicLong connectionCounter;
  // volatile ensures memory visibility across threads when session is set after reservation
  private volatile @Nullable ActiveSession currentSession;

  public SessionSlot(EventBus bus, Capabilities stereotype, SessionFactory factory) {
    this.bus = Require.nonNull("Event bus", bus);
    this.id = UUID.randomUUID();
    this.stereotype = ImmutableCapabilities.copyOf(Require.nonNull("Stereotype", stereotype));
    this.factory = Require.nonNull("Session factory", factory);
    this.supportingCdp = isSlotSupportingCdp(this.stereotype);
    this.supportingBiDi = isSlotSupportingBiDi(this.stereotype);
    this.connectionCounter = new AtomicLong();
  }

  public UUID getId() {
    return id;
  }

  public Capabilities getStereotype() {
    return stereotype;
  }

  public void reserve() {
    if (reserved.getAndSet(true)) {
      throw new IllegalStateException("Attempt to reserve a slot that is already reserved");
    }
  }

  /**
   * Atomically attempts to reserve this slot if it's available and matches the given capabilities.
   * This method is thread-safe and eliminates the need for external synchronization.
   *
   * @param capabilities the capabilities to test against this slot's stereotype
   * @return true if the slot was successfully reserved, false if already reserved or capabilities
   *     don't match
   */
  public boolean tryReserve(Capabilities capabilities) {
    // First check capabilities without reserving (fast path for non-matching slots)
    if (!test(capabilities)) {
      return false;
    }
    // Atomically try to reserve - only succeeds if currently unreserved
    return reserved.compareAndSet(false, true);
  }

  public void release() {
    reserved.set(false);
  }

  public boolean isAvailable() {
    return !reserved.get();
  }

  @Nullable
  public ActiveSession getSession() {
    if (isAvailable()) {
      throw new NoSuchSessionException("Session is not running");
    }

    return currentSession;
  }

  public void stop() {
    stop(SessionClosedReason.QUIT_COMMAND);
  }

  public void stop(SessionClosedReason reason) {
    stop(reason, null, null);
  }

  /**
   * Stops the session with full context for sidecar services.
   *
   * @param reason the reason for closing the session
   * @param nodeId the ID of the node where the session was running (may be null for backward
   *     compatibility)
   * @param nodeUri the URI of the node where the session was running (may be null for backward
   *     compatibility)
   */
  public void stop(SessionClosedReason reason, @Nullable NodeId nodeId, @Nullable URI nodeUri) {
    if (isAvailable()) {
      return;
    }

    // Capture session data before clearing
    SessionId id = currentSession.getId();
    Capabilities capabilities = currentSession.getCapabilities();
    Instant startTime = currentSession.getStartTime();
    Instant endTime = Instant.now();

    LOG.info(String.format("Stopping session %s (reason: %s)", id, reason));
    try {
      currentSession.stop();
      LOG.info(String.format("Session stopped successfully: %s", id));
    } catch (Exception e) {
      LOG.log(Level.WARNING, String.format("Unable to cleanly close session %s", id), e);
    }
    currentSession = null;
    connectionCounter.set(0);
    release();

    // Fire event with full context for sidecar services
    SessionClosedData closedData =
        new SessionClosedData(id, reason, nodeId, nodeUri, capabilities, startTime, endTime);
    bus.fire(new SessionClosedEvent(closedData));
  }

  @Override
  public HttpResponse execute(HttpRequest req) throws UncheckedIOException {
    if (currentSession == null) {
      throw new NoSuchSessionException("No session currently running: " + req.getUri());
    }

    return currentSession.execute(req);
  }

  @Override
  public boolean test(Capabilities capabilities) {
    return factory.test(capabilities);
  }

  @Override
  public Either<WebDriverException, ActiveSession> apply(CreateSessionRequest sessionRequest) {
    if (currentSession != null) {
      return Either.left(new RetrySessionRequestException("Slot is busy. Try another slot."));
    }

    if (!test(sessionRequest.getDesiredCapabilities())) {
      return Either.left(
          new SessionNotCreatedException(
              "New session request capabilities do not " + "match the stereotype."));
    }

    try {
      Either<WebDriverException, ActiveSession> possibleSession = factory.apply(sessionRequest);
      if (possibleSession.isRight()) {
        ActiveSession session = possibleSession.right();
        if (isBiDiRequested(sessionRequest.getDesiredCapabilities())
            && !(session.getCapabilities().getCapability("webSocketUrl") instanceof String)) {
          stopUnusableSession(session);
          return Either.left(
              new SessionNotCreatedException(
                  "WebDriver BiDi was requested (webSocketUrl: true) but the driver did not"
                      + " return a webSocketUrl"));
        }
        currentSession = session;
        connectionCounter.set(0);
        return Either.right(session);
      } else {
        return Either.left(possibleSession.left());
      }
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Unable to create session", e);
      return Either.left(new SessionNotCreatedException(e.getMessage()));
    }
  }

  static boolean isBiDiRequested(Capabilities capabilities) {
    Object webSocketUrl = capabilities.getCapability("webSocketUrl");
    return webSocketUrl != null && Boolean.parseBoolean(webSocketUrl.toString());
  }

  private static void stopUnusableSession(ActiveSession session) {
    try {
      // stop() alone only closes the client for Relay sessions, leaving the remote session open
      HttpResponse response =
          session.execute(new HttpRequest(DELETE, "/session/" + session.getId()));
      if (!response.isSuccessful()) {
        LOG.warning(
            String.format(
                "Unable to delete session %s: HTTP %d", session.getId(), response.getStatus()));
      }
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Unable to delete session " + session.getId(), e);
    }
    try {
      session.stop();
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Unable to cleanly close session " + session.getId(), e);
    }
  }

  public boolean isSupportingCdp() {
    return supportingCdp;
  }

  public boolean isSupportingBiDi() {
    return supportingBiDi;
  }

  private boolean isSlotSupportingCdp(Capabilities stereotype) {
    return StreamSupport.stream(ServiceLoader.load(WebDriverInfo.class).spliterator(), false)
        .filter(webDriverInfo -> webDriverInfo.isSupporting(stereotype))
        .anyMatch(WebDriverInfo::isSupportingCdp);
  }

  private boolean isSlotSupportingBiDi(Capabilities stereotype) {
    return StreamSupport.stream(ServiceLoader.load(WebDriverInfo.class).spliterator(), false)
        .filter(webDriverInfo -> webDriverInfo.isSupporting(stereotype))
        .anyMatch(WebDriverInfo::isSupportingBiDi);
  }

  public boolean hasRelayFactory() {
    return factory instanceof RelaySessionFactory;
  }

  public boolean isRelayServiceUp() {
    return hasRelayFactory() && ((RelaySessionFactory) factory).isServiceUp();
  }

  public AtomicLong getConnectionCounter() {
    return connectionCounter;
  }
}
