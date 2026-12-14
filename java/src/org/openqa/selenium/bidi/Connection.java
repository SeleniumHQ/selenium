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

package org.openqa.selenium.bidi;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.openqa.selenium.json.Json.MAP_TYPE;
import static org.openqa.selenium.remote.http.HttpMethod.GET;

import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;
import org.openqa.selenium.Beta;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.bidi.protocol.errors.BiDiErrors;
import org.openqa.selenium.internal.Either;
import org.openqa.selenium.internal.Require;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.json.JsonOutput;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.WebSocket;

@Beta
@ApiStatus.Internal
public class Connection implements Closeable {

  private static final Logger LOG = Logger.getLogger(Connection.class.getName());
  private static final Json JSON = new Json();
  private static final Executor EXECUTOR =
      Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "BiDi Connection");
        thread.setDaemon(true);
        return thread;
      });
  private static final AtomicLong NEXT_ID = new AtomicLong(1L);
  private final Map<Long, Consumer<Either<Throwable, @Nullable Object>>> methodCallbacks =
      new ConcurrentHashMap<>();
  // Per connection, because a callback for one session holds only that connection's callbacks
  private final ThreadLocal<Boolean> dispatchingEvents = ThreadLocal.withInitial(() -> false);
  private final ReadWriteLock callbacksLock = new ReentrantReadWriteLock(true);
  private final Map<Event<?>, Map<String, Consumer<?>>> eventCallbacks = new HashMap<>();
  private final HttpClient client;
  private final WebSocket socket;
  private final AtomicBoolean underlyingSocketClosed = new AtomicBoolean(false);

  public Connection(HttpClient client, String url) {
    Require.nonNull("HTTP client", client);
    Require.nonNull("URL to connect to", url);

    this.client = client;
    this.socket = this.client.openSocket(new HttpRequest(GET, url), new Listener());
  }

  // Carries an error response to sendAndWait, which builds the typed exception on the caller's
  // thread so its stack trace shows where the command was sent from rather than the socket
  // listener. A caller of send() gets this BiDiException as-is.
  private static final class ErrorResponse extends BiDiException {

    private static final Set<String> MESSAGE_FIELDS = Set.of("type", "id", "error", "message");

    private final String code;
    // Fields such as the remote stacktrace are only shown as additional information, so the
    // diagnostics the browser sent survive the conversion to a typed exception.
    private final Map<String, String> details = new LinkedHashMap<>();

    private ErrorResponse(Map<String, Object> response) {
      super(response.get("error") + ": " + response.get("message"));
      this.code = String.valueOf(response.get("error"));
      response.forEach((key, value) -> {
        if (value != null && !MESSAGE_FIELDS.contains(key)) {
          details.put(key, value instanceof String ? (String) value : JSON.toJson(value));
        }
      });
      details.forEach(this::addInfo);
    }

    private WebDriverException toException() {
      String message = String.valueOf(getRawMessage());
      WebDriverException typed = BiDiErrors.fromCode(code, message);
      WebDriverException thrown = typed != null ? typed : new BiDiException(message);
      details.forEach(thrown::addInfo);
      return thrown;
    }
  }

  private static class NamedConsumer<X> implements Consumer<X> {

    private final String name;
    private final Consumer<X> delegate;

    private NamedConsumer(String name, Consumer<X> delegate) {
      this.name = name;
      this.delegate = delegate;
    }

    public static <X> Consumer<X> of(String name, Consumer<X> delegate) {
      return new NamedConsumer<>(name, delegate);
    }

    @Override
    public void accept(X x) {
      delegate.accept(x);
    }

    @Override
    public String toString() {
      return "Consumer for " + name;
    }
  }

  public <X> CompletableFuture<@Nullable X> send(Command<X> command) {
    long id = NEXT_ID.getAndIncrement();

    CompletableFuture<@Nullable X> result = new CompletableFuture<>();
    if (command.getSendsResponse()) {
      methodCallbacks.put(
          id,
          NamedConsumer.of(
              command.getMethod(),
              inputOrException -> {
                if (inputOrException.isRight()) {
                  try {
                    X value = command.getMapper().apply(inputOrException.right());
                    result.complete(value);
                  } catch (Exception e) {
                    LOG.log(
                        Level.WARNING,
                        String.format("Unable to map result for %s", command.getMethod()),
                        e);
                    result.completeExceptionally(e);
                  }
                } else {
                  result.completeExceptionally(inputOrException.left());
                }
              }));
    }

    Map<String, Object> serialized =
        Map.of(
            "id", id,
            "method", command.getMethod(),
            "params", command.getParams());

    StringBuilder json = new StringBuilder();
    try (JsonOutput out = JSON.newOutput(json).writeClassName(false)) {
      out.write(serialized);
    }
    LOG.log(Level.FINE, "-> {0}", json);
    socket.sendText(json);

    if (!command.getSendsResponse()) {
      result.complete(null);
    }

    return result;
  }

  public <X> X sendAndWait(Command<X> command, Duration timeout) {
    try {
      CompletableFuture<X> future = send(command);
      return future.get(timeout.toMillis(), MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Thread has been interrupted", e);
    } catch (ExecutionException e) {
      Throwable cause = e;
      if (e.getCause() != null) {
        cause = e.getCause();
      }
      if (cause instanceof ErrorResponse) {
        throw ((ErrorResponse) cause).toException();
      }
      throw new BiDiException(cause);
    } catch (TimeoutException e) {
      throw new org.openqa.selenium.TimeoutException(e);
    }
  }

  public <X> void addListener(String subscriptionId, Event<X> event, Consumer<X> handler) {
    Require.nonNull("Subscription id", subscriptionId);
    Require.nonNull("Event to listen for", event);
    Require.nonNull("Handler to call", handler);

    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      eventCallbacks.computeIfAbsent(event, key -> new HashMap<>()).put(subscriptionId, handler);
    } finally {
      lock.unlock();
    }
  }

  public <X> void clearListener(Event<X> event) {
    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      eventCallbacks.remove(event);
    } finally {
      lock.unlock();
    }
  }

  public void removeListener(String id) {
    Require.nonNull("Subscription id", id);

    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      List<Event<?>> list = new ArrayList<>();
      eventCallbacks.forEach((k, v) -> {
        v.remove(id);
        if (v.isEmpty()) {
          list.add(k);
        }
      });

      list.forEach(eventCallbacks::remove);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Removes the callbacks for an event and returns them so they can be put back with {@link
   * #restoreListeners(Map)} if unsubscribing from the remote end fails.
   */
  Map<Event<?>, Map<String, Consumer<?>>> detachListeners(Event<?> event) {
    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      Map<String, Consumer<?>> removed = eventCallbacks.remove(event);
      return removed == null ? Map.of() : Map.of(event, removed);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Removes the callback registered under a subscription id and returns it, keyed by event, so it
   * can be put back with {@link #restoreListeners(Map)} if unsubscribing from the remote end fails.
   */
  Map<Event<?>, Map<String, Consumer<?>>> detachListeners(String id) {
    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      Map<Event<?>, Map<String, Consumer<?>>> removed = new HashMap<>();
      eventCallbacks.forEach((event, handlers) -> {
        Consumer<?> handler = handlers.remove(id);
        if (handler != null) {
          removed.put(event, Map.of(id, handler));
        }
      });
      eventCallbacks.values().removeIf(Map::isEmpty);
      return removed;
    } finally {
      lock.unlock();
    }
  }

  void restoreListeners(Map<Event<?>, Map<String, Consumer<?>>> detached) {
    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      detached.forEach((event, handlers) ->
          eventCallbacks.computeIfAbsent(event, key -> new HashMap<>()).putAll(handlers));
    } finally {
      lock.unlock();
    }
  }

  /** Whether the current thread is running event callbacks, and so holds them against changes. */
  boolean isDispatchingEventsOnCurrentThread() {
    return dispatchingEvents.get();
  }

  public boolean isSubscribed(String id) {
    Lock lock = callbacksLock.readLock();
    lock.lock();
    try {
      return eventCallbacks.values().stream().anyMatch(listeners -> listeners.containsKey(id));
    } finally {
      lock.unlock();
    }
  }

  public <X> boolean isEventSubscribed(Event<X> event) {
    Lock lock = callbacksLock.readLock();
    lock.lock();
    try {
      return eventCallbacks.containsKey(event);
    } finally {
      lock.unlock();
    }
  }

  public void clearListeners() {
    Lock lock = callbacksLock.writeLock();
    lock.lock();
    try {
      List<String> events =
          eventCallbacks.keySet().stream().map(Event::getMethod).collect(Collectors.toList());

      // If WebDriver close() is called, it closes the session if it is the last browsing context.
      // It also closes the WebSocket from the remote end.
      // If we try to now send commands, depending on the underlying web socket implementation, it
      // will throw errors.
      // Ideally, such errors should not prevent freeing up resources.
      if (!underlyingSocketClosed.get()) {
        send(new Command<>("session.unsubscribe", Map.of("events", events)));
      }

      eventCallbacks.clear();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void close() {
    if (!underlyingSocketClosed.get()) {
      underlyingSocketClosed.set(true);
      socket.close();
    }
    client.close();
  }

  private class Listener implements WebSocket.Listener {

    @Override
    public void onText(CharSequence data) {
      EXECUTOR.execute(() -> {
        try {
          handle(data);
        } catch (RuntimeException e) {
          throw new BiDiException("Unable to process BiDi response: " + data, e);
        }
      });
    }

    @Override
    public void onClose(int code, String reason) {
      LOG.log(
          Level.FINE,
          () ->
              String.format(
                  "BiDi connection websocket closed (code: %s, reason: \"%s\")", code, reason));
      underlyingSocketClosed.set(true);
    }
  }

  private void handle(CharSequence data) {
    // Parse the incoming message once, here, into a Map. A response then passes its "result"
    // value to the command's mapper and an event passes its "params" Map to the event's mapper;
    // neither re-parses the message text.
    String asString = String.valueOf(data);
    LOG.log(Level.FINE, "<- {0}", asString);

    Map<String, Object> raw = JSON.toType(asString, MAP_TYPE);
    if (raw.get("id") instanceof Number
        && (raw.get("result") != null || raw.get("error") != null)) {
      handleResponse(raw);
    } else if (raw.get("method") instanceof String && raw.get("params") instanceof Map) {
      handleEventResponse(raw);
    } else {
      LOG.warning(() -> "Unhandled type BiDi response type: " + data);
    }
  }

  private void handleResponse(Map<String, Object> rawDataMap) {
    Consumer<Either<Throwable, @Nullable Object>> consumer =
        methodCallbacks.remove(((Number) rawDataMap.get("id")).longValue());
    if (consumer == null) {
      return;
    }

    if (rawDataMap.get("error") != null) {
      consumer.accept(Either.left(new ErrorResponse(rawDataMap)));
    } else {
      consumer.accept(Either.right(rawDataMap.get("result")));
    }
  }

  private void handleEventResponse(Map<String, Object> rawDataMap) {
    LOG.log(
        Level.FINE,
        () ->
            String.format(
                "Method %s called with %s callbacks available",
                rawDataMap.get("method"), eventCallbacks.size()));
    boolean wasDispatching = dispatchingEvents.get();
    dispatchingEvents.set(true);
    try {
      dispatchEvent(rawDataMap);
    } finally {
      // Removed rather than reset so pooled threads keep no entry for closed connections
      if (!wasDispatching) {
        dispatchingEvents.remove();
      }
    }
  }

  private void dispatchEvent(Map<String, Object> rawDataMap) {
    Lock lock = callbacksLock.readLock();
    // A waiting writer will block a reader to enter the lock, even if there are currently other
    // readers holding the lock. TryLock will bypass the waiting writers and acquire the read lock.
    // A thread processing an event (and holding the read-lock) might wait for another event before
    // continue processing the event (and releasing the read-lock). Without tryLock this would end
    // in a deadlock, as soon as a writer will try to acquire a write-lock.
    if (!lock.tryLock()) {
      lock.lock();
    }
    try {
      eventCallbacks.entrySet().stream()
          .filter(event -> {
            LOG.log(
                Level.FINE,
                "Matching {0} with {1}",
                new Object[] {rawDataMap.get("method"), event.getKey().getMethod()});
            return rawDataMap.get("method").equals(event.getKey().getMethod());
          })
          .forEach(event -> {
            Map<String, Object> params = (Map<String, Object>) rawDataMap.get("params");
            Object value = null;
            if (params != null) {
              value = event.getKey().getMapper().apply(params);
            }
            if (value == null) {
              return;
            }

            final Object finalValue = value;

            for (Consumer<?> action : event.getValue().values()) {
              @SuppressWarnings("unchecked")
              Consumer<Object> obj = (Consumer<Object>) action;
              LOG.log(
                  Level.FINE,
                  "Calling callback for {0} using {1} being passed {2}",
                  new Object[] {event.getKey(), obj, finalValue});
              obj.accept(finalValue);
            }
          });
    } finally {
      lock.unlock();
    }
  }
}
