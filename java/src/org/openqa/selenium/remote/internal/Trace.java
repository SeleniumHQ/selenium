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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** What a recorded session collected, kept in memory until it is written as a trace archive. */
public final class Trace {

  private final String browserName;
  private final String platform;
  private final long startTime;
  private final List<Step> steps = new ArrayList<>();
  private final List<Console> console = new ArrayList<>();
  private final List<Response> network = new ArrayList<>();

  public Trace(String browserName, String platform, long startTime) {
    this.browserName = browserName;
    this.platform = platform;
    this.startTime = startTime;
  }

  public synchronized Step startStep(
      String name, Map<String, ?> params, @Nullable Location location, long time) {
    Step step = new Step(name, new LinkedHashMap<>(params), location, time);
    steps.add(step);
    return step;
  }

  public synchronized void console(
      String type, String text, @Nullable String url, long line, long column, long time) {
    console.add(new Console(type, text, url, line, column, time));
  }

  public synchronized void network(Response response) {
    network.add(response);
  }

  String browserName() {
    return browserName;
  }

  String platform() {
    return platform;
  }

  long startTime() {
    return startTime;
  }

  synchronized List<Step> steps() {
    return new ArrayList<>(steps);
  }

  synchronized List<Console> console() {
    return new ArrayList<>(console);
  }

  synchronized List<Response> network() {
    return new ArrayList<>(network);
  }

  /** One call to the public API, and what happened while it ran. */
  public static final class Step {
    private final String name;
    private final Map<String, Object> params;
    private final @Nullable Location location;
    private final long startTime;
    private long endTime = -1;
    private @Nullable String error;
    private byte @Nullable [] screenshot;
    private long screenshotTime;

    private Step(String name, Map<String, Object> params, @Nullable Location location, long time) {
      this.name = name;
      this.params = params;
      this.location = location;
      this.startTime = time;
    }

    public synchronized void end(long time, @Nullable String error) {
      this.endTime = time;
      this.error = error;
    }

    public synchronized void screenshot(byte[] png, long time) {
      this.screenshot = png;
      this.screenshotTime = time;
    }

    public String name() {
      return name;
    }

    Map<String, Object> params() {
      return Collections.unmodifiableMap(params);
    }

    @Nullable Location location() {
      return location;
    }

    long startTime() {
      return startTime;
    }

    synchronized long endTime() {
      return Math.max(endTime, startTime);
    }

    synchronized @Nullable String error() {
      return error;
    }

    synchronized byte @Nullable [] screenshotPng() {
      return screenshot;
    }

    synchronized long screenshotTime() {
      return screenshotTime;
    }
  }

  /** Where in the user's code a step was called. */
  public static final class Location {
    private final String file;
    private final int line;
    private final String function;

    public Location(String file, int line, String function) {
      this.file = file;
      this.line = line;
      this.function = function;
    }

    public String file() {
      return file;
    }

    public int line() {
      return line;
    }

    public String function() {
      return function;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Location)) {
        return false;
      }
      Location that = (Location) o;
      return line == that.line && file.equals(that.file) && function.equals(that.function);
    }

    @Override
    public int hashCode() {
      return Objects.hash(file, line, function);
    }

    @Override
    public String toString() {
      return function + " (" + file + ":" + line + ")";
    }
  }

  static final class Console {
    final String type;
    final String text;
    final @Nullable String url;
    final long line;
    final long column;
    final long time;

    Console(String type, String text, @Nullable String url, long line, long column, long time) {
      this.type = type;
      this.text = text;
      this.url = url;
      this.line = line;
      this.column = column;
      this.time = time;
    }
  }

  /** A network response, with headers already redacted. */
  public static final class Response {
    final String method;
    final String url;
    final long status;
    final String statusText;
    final List<Map.Entry<String, String>> requestHeaders;
    final List<Map.Entry<String, String>> responseHeaders;
    final String mimeType;
    final long bodySize;
    final long startTime;
    final long duration;

    public Response(
        String method,
        String url,
        long status,
        String statusText,
        List<Map.Entry<String, String>> requestHeaders,
        List<Map.Entry<String, String>> responseHeaders,
        String mimeType,
        long bodySize,
        long startTime,
        long duration) {
      this.method = method;
      this.url = url;
      this.status = status;
      this.statusText = statusText;
      this.requestHeaders = List.copyOf(requestHeaders);
      this.responseHeaders = List.copyOf(responseHeaders);
      this.mimeType = mimeType;
      this.bodySize = bodySize;
      this.startTime = startTime;
      this.duration = duration;
    }
  }
}
