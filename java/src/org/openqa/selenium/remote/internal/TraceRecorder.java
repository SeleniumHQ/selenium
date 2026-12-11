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

import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Turns the commands a driver sends into steps of a {@link Trace}: one step per call to the public
 * API, ended when the call ends, with a screenshot of the page afterwards.
 */
public final class TraceRecorder {

  /** Captures the page that the last step acted on. */
  @FunctionalInterface
  public interface Page {
    /**
     * @return a PNG image, or {@code null} if no screenshot could be taken
     */
    byte @Nullable [] screenshot();
  }

  private final Trace trace;
  private final Page page;
  private final LongSupplier clock;

  // A helper's step stays open across its commands, and ends when a command of another call
  // starts, so its screenshot shows the page after the whole helper ran.
  private Trace.@Nullable Step open;
  private @Nullable ApiCall openCall;
  private long openEnd;
  private @Nullable String openError;
  private boolean commandInStep;
  // Set while the recorder takes a screenshot, whose own commands are not steps.
  private boolean capturing;

  public TraceRecorder(Trace trace, Page page, LongSupplier clock) {
    this.trace = trace;
    this.page = page;
    this.clock = clock;
  }

  public Trace trace() {
    return trace;
  }

  /**
   * @param call the public call that sends the command, if user code made it
   * @param params the command's arguments
   */
  public synchronized void beforeCommand(Optional<ApiCall> call, Map<String, ?> params) {
    if (capturing) {
      return;
    }
    commandInStep = false;
    if (call.isEmpty()) {
      return;
    }
    ApiCall apiCall = call.get();
    if (open != null && sameCall(openCall, apiCall)) {
      commandInStep = true;
      return;
    }
    endOpenStep();
    if (apiCall.readsState()) {
      return;
    }
    long now = clock.getAsLong();
    open = trace.startStep(apiCall.name(), Redaction.params(params), apiCall.location(), now);
    openCall = apiCall;
    openEnd = now;
    openError = null;
    commandInStep = true;
  }

  /**
   * @param error the error message if the command failed
   */
  public synchronized void afterCommand(@Nullable String error) {
    if (capturing || !commandInStep || open == null || openCall == null) {
      return;
    }
    commandInStep = false;
    openEnd = clock.getAsLong();
    if (error != null) {
      openError = error;
    }
    if (!openCall.composite()) {
      endOpenStep();
    }
  }

  /** Ends the step that is still open, such as before the session ends. */
  public synchronized void endOpenStep() {
    Trace.Step step = open;
    ApiCall call = openCall;
    if (step == null || call == null) {
      return;
    }
    open = null;
    openCall = null;
    step.end(openEnd, openError);
    if (changesThePage(call)) {
      capturing = true;
      try {
        byte[] png = page.screenshot();
        if (png != null) {
          step.screenshot(png, clock.getAsLong());
        }
      } finally {
        capturing = false;
      }
    }
  }

  private static boolean sameCall(@Nullable ApiCall a, ApiCall b) {
    return a != null
        && a.composite()
        && a.name().equals(b.name())
        && a.location().equals(b.location());
  }

  private static boolean changesThePage(ApiCall call) {
    String name = call.name();
    String method = name.substring(name.lastIndexOf('.') + 1);
    return !method.startsWith("find") && !"quit".equals(method) && !"close".equals(method);
  }
}
