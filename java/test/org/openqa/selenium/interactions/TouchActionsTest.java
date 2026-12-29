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

package org.openqa.selenium.interactions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openqa.selenium.testing.drivers.Browser.CHROME;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.Point;
import org.openqa.selenium.Rectangle;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.interactions.PointerInput.Kind;
import org.openqa.selenium.interactions.PointerInput.Origin;
import org.openqa.selenium.interactions.PointerInput.PointerEventProperties;
import org.openqa.selenium.testing.JupiterTestBase;
import org.openqa.selenium.testing.NotYetImplemented;

/** Browser tests for single-touch and multi-touch interactions via {@link Actions}. */
class TouchActionsTest extends JupiterTestBase {

  private WebElement touchArea;
  private Point center;

  @BeforeEach
  void loadTouchPage() {
    driver.get(pages.touchActionsPage);
    touchArea = driver.findElement(By.id("touchArea"));
    Rectangle rect = touchArea.getRect();
    center = new Point(rect.x + rect.width / 2, rect.y + rect.height / 2);
    resetEvents();
  }

  @AfterEach
  void resetInputState() {
    if (driver instanceof Interactive) {
      ((Interactive) driver).resetInputState();
    }
  }

  @Test
  void performsSingleTouchTapDoubleTapAndLongPress() {
    new Actions(driver).tap(touchArea).perform();
    assertThat(eventsOfType("pointerdown")).hasSize(1);
    assertThat(eventsOfType("pointerup")).hasSize(1);
    assertThat(eventsOfType("pointerdown").get(0).get("pointerType")).isEqualTo("touch");
    assertThat(gestures()).contains("tap");

    resetEvents();
    new Actions(driver).doubleTap(touchArea).perform();
    assertThat(eventsOfType("pointerdown")).hasSize(2);
    assertThat(gestures()).contains("double-tap");

    resetEvents();
    new Actions(driver).longPress(touchArea, Duration.ofMillis(550)).perform();
    assertThat(gestures()).contains("long-press");
  }

  @Test
  void performsSwipeTouchDragAndTouchScroll() {
    new Actions(driver)
        .swipe(center.x - 100, center.y, center.x + 100, center.y, Duration.ofMillis(250))
        .perform();
    assertThat(gestures()).contains("swipe");

    resetEvents();
    WebElement dragSource = driver.findElement(By.id("dragSource"));
    WebElement dropTarget = driver.findElement(By.id("dropTarget"));
    Rectangle dropRect = dropTarget.getRect();
    new Actions(driver).touchDragAndDrop(dragSource, dropTarget).perform();
    assertThat(gestures()).contains("drag");
    Map<String, Object> down = eventsOfType("pointerdown").get(0);
    Map<String, Object> up = eventsOfType("pointerup").get(0);
    assertThat(down.get("target")).isEqualTo("dragSource");
    assertThat(((Number) up.get("clientX")).doubleValue())
        .isBetween((double) dropRect.x, (double) (dropRect.x + dropRect.width));
    assertThat(((Number) up.get("clientY")).doubleValue())
        .isBetween((double) dropRect.y, (double) (dropRect.y + dropRect.height));

    resetEvents();
    new Actions(driver)
        .touchScroll(center.x, center.y - 60, 0, 120, Duration.ofMillis(250))
        .perform();
    assertThat(eventsOfType("pointermove")).isNotEmpty();
    assertThat(gestures()).contains("swipe");
    Map<String, Object> scrollDown = eventsOfType("pointerdown").get(0);
    Map<String, Object> scrollUp = eventsOfType("pointerup").get(0);
    assertThat(
            ((Number) scrollUp.get("clientY")).doubleValue()
                - ((Number) scrollDown.get("clientY")).doubleValue())
        .isBetween(100.0, 140.0);
  }

  @Test
  void performsZoomAndPinch() {
    new Actions(driver).zoom(center, 25, 100, 0.0, Duration.ofMillis(300)).perform();
    Map<String, Object> zoomSummary = gestureSummary();
    assertThat(((Number) zoomSummary.get("peakPointerCount")).intValue()).isEqualTo(2);
    assertThat(uniquePointerIds(zoomSummary)).hasSize(2);
    assertThat(((Number) zoomSummary.get("scaleRatio")).doubleValue()).isGreaterThan(1.5);
    assertThat(gestures()).contains("zoom");
    assertThat(eventsOfType("pointerdown"))
        .allSatisfy(event -> assertThat(event.get("pointerType")).isEqualTo("touch"));

    resetEvents();
    new Actions(driver).pinch(center, 100, 25, 0.0, Duration.ofMillis(300)).perform();
    Map<String, Object> pinchSummary = gestureSummary();
    assertThat(((Number) pinchSummary.get("peakPointerCount")).intValue()).isEqualTo(2);
    assertThat(uniquePointerIds(pinchSummary)).hasSize(2);
    assertThat(((Number) pinchSummary.get("scaleRatio")).doubleValue()).isLessThan(0.7);
    assertThat(gestures()).contains("pinch");
    assertThat(eventsOfType("pointerdown"))
        .allSatisfy(event -> assertThat(event.get("pointerType")).isEqualTo("touch"));
  }

  @Test
  void performsTwoFingerScrollRotateAndMultiFingerTap() {
    new Actions(driver).twoFingerScroll(center, 80, -60, Duration.ofMillis(300)).perform();
    Map<String, Object> scrollSummary = gestureSummary();
    assertThat(((Number) scrollSummary.get("peakPointerCount")).intValue()).isEqualTo(2);
    assertThat(uniquePointerIds(scrollSummary)).hasSize(2);
    assertThat(((Number) scrollSummary.get("centroidDeltaX")).doubleValue()).isBetween(60.0, 100.0);
    assertThat(((Number) scrollSummary.get("centroidDeltaY")).doubleValue())
        .isBetween(-80.0, -40.0);
    assertThat(gestures()).contains("two-finger-scroll");
    assertThat(eventsOfType("pointerdown"))
        .allSatisfy(event -> assertThat(event.get("pointerType")).isEqualTo("touch"));

    resetEvents();
    new Actions(driver).rotate(center, 80, 0.0, Math.PI / 2.0, Duration.ofMillis(300)).perform();
    Map<String, Object> rotateSummary = gestureSummary();
    assertThat(((Number) rotateSummary.get("peakPointerCount")).intValue()).isEqualTo(2);
    assertThat(uniquePointerIds(rotateSummary)).hasSize(2);
    assertThat(((Number) rotateSummary.get("angleDeltaRad")).doubleValue()).isBetween(1.2, 1.9);
    assertThat(gestures()).contains("rotate");
    assertThat(eventsOfType("pointerdown"))
        .allSatisfy(event -> assertThat(event.get("pointerType")).isEqualTo("touch"));

    resetEvents();
    new Actions(driver)
        .multiFingerTap(new Point(center.x - 40, center.y), new Point(center.x + 40, center.y))
        .perform();
    Map<String, Object> tapSummary = gestureSummary();
    assertThat(((Number) tapSummary.get("peakPointerCount")).intValue()).isEqualTo(2);
    assertThat(uniquePointerIds(tapSummary)).hasSize(2);
    assertThat(gestures()).contains("multi-finger-tap");
    assertThat(eventsOfType("pointerdown"))
        .allSatisfy(event -> assertThat(event.get("pointerType")).isEqualTo("touch"));
  }

  @Test
  void deliversPointerEventProperties() {
    PointerInput touch = new PointerInput(Kind.TOUCH, "props-finger");
    PointerEventProperties props =
        PointerInput.eventProperties().setWidth(14).setHeight(14).setPressure(0.75f).setTwist(40);
    Sequence seq =
        new Sequence(touch, 0)
            .addAction(
                touch.createPointerMove(Duration.ZERO, Origin.viewport(), center.x, center.y))
            .addAction(touch.createPointerDown(0, props))
            .addAction(touch.createPointerUp(0));

    new Actions(driver).addSequence(seq).perform();
    Map<String, Object> down = eventsOfType("pointerdown").get(0);
    assertThat(down.get("pointerType")).isEqualTo("touch");
    assertThat(((Number) down.get("width")).doubleValue()).isEqualTo(14.0);
    assertThat(((Number) down.get("height")).doubleValue()).isEqualTo(14.0);
    assertThat(((Number) down.get("pressure")).doubleValue()).isEqualTo(0.75);
    assertThat(((Number) down.get("twist")).intValue()).isEqualTo(40);
  }

  @Test
  @NotYetImplemented(
      value = CHROME,
      reason =
          "ChromeDriver accepts W3C pointerCancel without dispatching a DOM pointercancel event")
  void emitsPointerCancel() {
    PointerInput touch = new PointerInput(Kind.TOUCH, "cancel-finger");
    Sequence cancelSeq =
        new Sequence(touch, 0)
            .addAction(
                touch.createPointerMove(Duration.ZERO, Origin.viewport(), center.x, center.y))
            .addAction(touch.createPointerDown(0))
            .addAction(touch.createPointerCancel());

    new Actions(driver).addSequence(cancelSeq).perform();
    assertThat(eventsOfType("pointercancel")).hasSize(1);
  }

  private void resetEvents() {
    ((JavascriptExecutor) driver).executeScript("window.resetEvents()");
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> gestureSummary() {
    return (Map<String, Object>)
        ((JavascriptExecutor) driver).executeScript("return window.getGestureSummary()");
  }

  @SuppressWarnings("unchecked")
  private List<String> gestures() {
    return (List<String>) gestureSummary().get("gestures");
  }

  @SuppressWarnings("unchecked")
  private List<Object> uniquePointerIds(Map<String, Object> summary) {
    return (List<Object>) summary.get("uniquePointerIds");
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> eventsOfType(String type) {
    List<Map<String, Object>> events =
        (List<Map<String, Object>>)
            ((JavascriptExecutor) driver).executeScript("return window.allEvents.events");
    return events.stream()
        .filter(event -> type.equals(event.get("type")))
        .collect(Collectors.toList());
  }
}
