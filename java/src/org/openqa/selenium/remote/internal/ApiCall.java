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
import java.util.List;
import java.util.Optional;

/**
 * The public Selenium method that the user's code called, worked out from the call stack of a
 * command. The step is named after that method, so it does not depend on how the method talks to
 * the browser.
 */
public final class ApiCall {

  private static final String SELENIUM = "org.openqa.selenium.";

  // Frames that sit between the user's code and Selenium without being either: reflection,
  // dynamic proxies, and Selenium's own decorators, which forward the user's call unchanged.
  private static final List<String> TRANSPARENT =
      List.of(
          "java.",
          "javax.",
          "jdk.",
          "sun.",
          "com.sun.",
          SELENIUM + "support.decorators.",
          SELENIUM + "support.events.");

  private final String name;
  private final Trace.Location location;
  private final boolean composite;
  private final boolean readsState;

  private ApiCall(String name, Trace.Location location, boolean composite, boolean readsState) {
    this.name = name;
    this.location = location;
    this.composite = composite;
    this.readsState = readsState;
  }

  /**
   * @param frames the call stack of a command, innermost frame first
   * @return the public call, or empty if no user code is on the stack
   */
  public static Optional<ApiCall> from(List<StackTraceElement> frames) {
    List<StackTraceElement> selenium = new ArrayList<>();
    for (StackTraceElement frame : frames) {
      String className = frame.getClassName();
      if (startsWithAny(className, TRANSPARENT)) {
        continue;
      }
      if (isSelenium(className)) {
        selenium.add(frame);
        continue;
      }
      if (selenium.isEmpty()) {
        return Optional.empty();
      }
      StackTraceElement api = selenium.get(selenium.size() - 1);
      String file = frame.getFileName() == null ? className : frame.getFileName();
      return Optional.of(
          new ApiCall(
              name(api),
              new Trace.Location(file, frame.getLineNumber(), frame.getMethodName()),
              isComposite(api, selenium),
              readsState(api.getMethodName())));
    }
    return Optional.empty();
  }

  /** The step name, such as {@code WebElement.click}. */
  public String name() {
    return name;
  }

  public Trace.Location location() {
    return location;
  }

  /**
   * Whether the call goes through other public Selenium methods (such as a {@code Select} helper
   * that clicks), so that several commands make up one step.
   */
  public boolean composite() {
    return composite;
  }

  /** Whether the call only reads state, such as a getter; those are left out of the trace. */
  public boolean readsState() {
    return readsState;
  }

  private static boolean isSelenium(String className) {
    if (!className.startsWith(SELENIUM)) {
      return false;
    }
    // Selenium's own tests live in its packages, but they are user code here.
    String outer = outerClass(className);
    return !(outer.endsWith("Test") || outer.endsWith("Tests"));
  }

  // A helper is composite when, between it and the command, there is a method of another
  // package; plain commands only pass through the execute methods, their own package, and the
  // method they override (a browser driver's quit calls RemoteWebDriver's quit).
  private static boolean isComposite(StackTraceElement api, List<StackTraceElement> selenium) {
    String apiPackage = packageOf(api.getClassName());
    for (StackTraceElement frame : selenium.subList(0, selenium.size() - 1)) {
      if (!"execute".equals(frame.getMethodName())
          && !frame.getMethodName().equals(api.getMethodName())
          && !packageOf(frame.getClassName()).equals(apiPackage)) {
        return true;
      }
    }
    return false;
  }

  private static boolean readsState(String method) {
    return "<init>".equals(method)
        || (method.startsWith("get") && method.length() > 3)
        || (method.startsWith("is")
            && method.length() > 2
            && Character.isUpperCase(method.charAt(2)));
  }

  // RemoteWebDriver$RemoteNavigation.back becomes Navigation.back and ChromeDriver.get becomes
  // WebDriver.get: users program against the interfaces, whatever implementation runs.
  private static String name(StackTraceElement frame) {
    String simple = frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1);
    String[] parts = simple.split("\\$");
    String type = parts[0];
    for (int i = parts.length - 1; i > 0; i--) {
      if (!parts[i].isEmpty() && !Character.isDigit(parts[i].charAt(0))) {
        type = parts[i];
        break;
      }
    }
    if (type.startsWith("Remote") && type.length() > 6 && Character.isUpperCase(type.charAt(6))) {
      type = type.substring(6);
    }
    if (parts.length == 1 && type.endsWith("Driver")) {
      type = "WebDriver";
    }
    return type + "." + frame.getMethodName();
  }

  private static String outerClass(String className) {
    String simple = className.substring(className.lastIndexOf('.') + 1);
    int inner = simple.indexOf('$');
    return inner < 0 ? simple : simple.substring(0, inner);
  }

  private static String packageOf(String className) {
    int dot = className.lastIndexOf('.');
    return dot < 0 ? "" : className.substring(0, dot);
  }

  private static boolean startsWithAny(String value, List<String> prefixes) {
    for (String prefix : prefixes) {
      if (value.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }
}
