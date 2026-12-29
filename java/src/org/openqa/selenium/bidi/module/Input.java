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

package org.openqa.selenium.bidi.module;

import java.lang.reflect.InvocationTargetException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.openqa.selenium.Beta;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.bidi.BiDi;
import org.openqa.selenium.bidi.Command;
import org.openqa.selenium.bidi.HasBiDi;
import org.openqa.selenium.bidi.script.RemoteReference;
import org.openqa.selenium.interactions.Sequence;

@Beta
public class Input {
  private static final long MAX_JS_UINT = 9_007_199_254_740_991L;
  private static final Set<String> POINTER_UP_ALLOWED_KEYS = Set.of("type", "button");

  private final BiDi bidi;

  public Input(WebDriver driver) {
    this.bidi = ((HasBiDi) driver).getBiDi();
  }

  // This will make porting from W3C WebDriver classic to BiDi seamless for Actions
  @SuppressWarnings("unchecked")
  public void perform(String browsingContext, Collection<Sequence> actions) {

    // This step is needed to map the origin if it's an element to the key expected by BiDi
    List<Map<String, Object>> encodedActions =
        actions.stream().map(Sequence::encode).collect(Collectors.toList());

    encodedActions.forEach(encodedAction -> {
      String type = (String) encodedAction.get("type");
      // Element as origin is only possible for input pointer or wheel
      if (type.equals("pointer") || type.equals("wheel")) {
        List<Map<String, Object>> actionList =
            (List<Map<String, Object>>) encodedAction.get("actions");

        for (Map<String, Object> action : actionList) {
          String actionType = (String) action.get("type");
          if (type.equals("pointer")) {
            normalizePointerAction(action, actionType);
          }

          // For pointer only pointerMove action can have element as origin
          if ((actionType.equals("pointerMove") || actionType.equals("scroll"))
              && action.get("origin") instanceof WebElement) {
            Object element = action.get("origin");
            try {
              // Using reflection because adding RemoteWebElement as a dependency creates
              // a circular dependency in Bazel
              String id = (String) element.getClass().getMethod("getId").invoke(element);
              // sharedId is required by BiDi, the reason for this step
              action.put("origin", Map.of("type", "element", "element", Map.of("sharedId", id)));
            } catch (NoSuchMethodException | InvocationTargetException | IllegalAccessException e) {
              throw new RuntimeException(e);
            }
          }
        }
      }
    });
    bidi.send(
        new Command<>(
            "input.performActions",
            Map.of(
                "context", browsingContext,
                "actions", encodedActions)));
  }

  private static void normalizePointerAction(Map<String, Object> action, String actionType) {
    if ("pointerCancel".equals(actionType)) {
      throw new IllegalArgumentException(
          "W3C BiDi input.performActions does not support pointerCancel");
    }
    if ("pointerUp".equals(actionType)) {
      for (String key : action.keySet()) {
        if (!POINTER_UP_ALLOWED_KEYS.contains(key)) {
          throw new IllegalArgumentException(
              "W3C BiDi input.performActions does not support pointer event properties on"
                  + " pointerUp: "
                  + key);
        }
      }
      return;
    }
    if (action.containsKey("tiltX") || action.containsKey("tiltY")) {
      throw new IllegalArgumentException(
          "W3C BiDi input.performActions does not support tiltX/tiltY");
    }
    normalizeJsUint(action, "width");
    normalizeJsUint(action, "height");
  }

  private static void normalizeJsUint(Map<String, Object> action, String key) {
    if (!action.containsKey(key)) {
      return;
    }
    Object raw = action.get(key);
    if (!(raw instanceof Number)) {
      throw new IllegalArgumentException(
          String.format("W3C BiDi %s must be a non-negative integer, got: %s", key, raw));
    }
    if (raw instanceof BigInteger) {
      BigInteger integer = (BigInteger) raw;
      if (integer.signum() < 0 || integer.compareTo(BigInteger.valueOf(MAX_JS_UINT)) > 0) {
        throw new IllegalArgumentException(
            String.format(
                "W3C BiDi %s must be between 0 and %d, got: %s", key, MAX_JS_UINT, integer));
      }
      action.put(key, integer.longValueExact());
      return;
    }
    if (raw instanceof BigDecimal) {
      BigDecimal decimal = ((BigDecimal) raw).stripTrailingZeros();
      if (decimal.scale() > 0
          || decimal.signum() < 0
          || decimal.compareTo(BigDecimal.valueOf(MAX_JS_UINT)) > 0) {
        throw new IllegalArgumentException(
            String.format("W3C BiDi %s must be a non-negative integer, got: %s", key, raw));
      }
      action.put(key, decimal.longValueExact());
      return;
    }
    if (raw instanceof Long
        || raw instanceof Integer
        || raw instanceof Short
        || raw instanceof Byte) {
      long value = ((Number) raw).longValue();
      if (value < 0 || value > MAX_JS_UINT) {
        throw new IllegalArgumentException(
            String.format(
                "W3C BiDi %s must be between 0 and %d, got: %d", key, MAX_JS_UINT, value));
      }
      action.put(key, value);
      return;
    }
    double value = ((Number) raw).doubleValue();
    if (!Double.isFinite(value) || value < 0 || value > MAX_JS_UINT || Math.rint(value) != value) {
      throw new IllegalArgumentException(
          String.format("W3C BiDi %s must be a non-negative integer, got: %s", key, raw));
    }
    action.put(key, (long) value);
  }

  public void release(String browsingContext) {
    bidi.send(new Command<>("input.releaseActions", Map.of("context", browsingContext)));
  }

  public void setFiles(String browsingContext, RemoteReference element, List<String> files) {
    bidi.send(
        new Command<>(
            "input.setFiles",
            Map.of("context", browsingContext, "element", element.toJson(), "files", files)));
  }

  public void setFiles(String browsingContext, String elementId, List<String> files) {
    bidi.send(
        new Command<>(
            "input.setFiles",
            Map.of(
                "context",
                browsingContext,
                "element",
                new RemoteReference(RemoteReference.Type.SHARED_ID, elementId).toJson(),
                "files",
                files)));
  }

  public void setFiles(String browsingContext, RemoteReference element, String file) {
    setFiles(browsingContext, element, List.of(file));
  }

  public void setFiles(String browsingContext, String elementId, String file) {
    setFiles(browsingContext, elementId, List.of(file));
  }
}
