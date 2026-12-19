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

import static org.openqa.selenium.interactions.PointerInput.MouseButton.LEFT;
import static org.openqa.selenium.interactions.PointerInput.MouseButton.RIGHT;
import static org.openqa.selenium.interactions.PointerInput.MouseButton.TOUCH;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntConsumer;
import org.jspecify.annotations.Nullable;
import org.openqa.selenium.Point;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.interactions.PointerInput.Kind;
import org.openqa.selenium.interactions.PointerInput.Origin;
import org.openqa.selenium.interactions.PointerInput.PointerEventProperties;
import org.openqa.selenium.internal.Require;

/**
 * The user-facing API for emulating complex user gestures. Use this class rather than using the
 * Keyboard or Mouse directly.
 *
 * <p>Implements the builder pattern: Builds a CompositeAction containing all actions specified by
 * the method calls.
 *
 * <p>Call {@link #perform()} at the end of the method chain to actually perform the actions.
 */
public class Actions {

  private static final Duration DEFAULT_DOUBLE_TAP_INTERVAL = Duration.ofMillis(50);
  private static final Duration DEFAULT_LONG_PRESS_DURATION = Duration.ofMillis(500);
  private static final Duration DEFAULT_FLICK_DURATION = Duration.ofMillis(100);
  private static final int DEFAULT_TWO_FINGER_HALF_SPACING = 25;
  private static final int DEFAULT_MULTI_FINGER_SPACING = 20;
  private static final long MAX_ROTATION_STEPS = 10_000;

  private final WebDriver driver;

  // W3C
  private final Map<InputSource, Sequence> sequences = new HashMap<>();

  private @Nullable PointerInput activePointer;
  private @Nullable PointerInput activeTouchPointer;
  private @Nullable PointerInput pressedTouchPointer;
  private @Nullable KeyInput activeKeyboard;
  private @Nullable WheelInput activeWheel;
  private final Duration actionDuration;
  private int touchPointerCounter = 0;

  public Actions(WebDriver driver) {
    this(driver, Duration.ofMillis(250));
  }

  public Actions(WebDriver driver, Duration duration) {
    this.driver = Require.nonNull("Driver", driver);
    this.actionDuration = duration;
  }

  /**
   * Performs a modifier key press. Does not release the modifier key - subsequent interactions may
   * assume it's kept pressed. Note that the modifier key is <b>never</b> released implicitly -
   * either <i>keyUp(theKey)</i> or <i>sendKeys(Keys.NULL)</i> must be called to release the
   * modifier.
   *
   * @param key
   * @return A self reference.
   */
  public Actions keyDown(CharSequence key) {
    return addKeyAction(key, codePoint -> tick(getActiveKeyboard().createKeyDown(codePoint)));
  }

  /**
   * Performs a modifier key press after focusing on an element. Equivalent to:
   * <i>Actions.click(element).sendKeys(theKey);</i>
   *
   * @see #keyDown(CharSequence)
   * @param key
   * @param target WebElement to perform the action
   * @return A self reference.
   */
  public Actions keyDown(WebElement target, CharSequence key) {
    return focusInTicks(target)
        .addKeyAction(key, codepoint -> tick(getActiveKeyboard().createKeyDown(codepoint)));
  }

  /**
   * Performs a modifier key release. Releasing a non-depressed modifier key will yield undefined
   * behaviour.
   *
   * @param key
   * @return A self reference.
   */
  public Actions keyUp(CharSequence key) {
    return addKeyAction(key, codePoint -> tick(getActiveKeyboard().createKeyUp(codePoint)));
  }

  /**
   * Performs a modifier key release after focusing on an element. Equivalent to:
   * <i>Actions.click(element).sendKeys(theKey);</i>
   *
   * @see #keyUp(CharSequence) on behaviour regarding non-depressed modifier keys.
   * @param key
   * @param target WebElement to perform the action on
   * @return A self reference.
   */
  public Actions keyUp(WebElement target, CharSequence key) {
    return focusInTicks(target)
        .addKeyAction(key, codePoint -> tick(getActiveKeyboard().createKeyUp(codePoint)));
  }

  /**
   * Sends keys to the active element. This differs from calling {@link
   * WebElement#sendKeys(CharSequence...)} on the active element in two ways:
   *
   * <ul>
   *   <li>The modifier keys included in this call are not released.
   *   <li>There is no attempt to re-focus the element - so sendKeys(Keys.TAB) for switching
   *       elements should work.
   * </ul>
   *
   * @see WebElement#sendKeys(CharSequence...)
   * @param keys The keys.
   * @return A self reference.
   * @throws IllegalArgumentException if keys is null
   */
  public Actions sendKeys(CharSequence... keys) {
    return sendKeysInTicks(keys);
  }

  /**
   * Equivalent to calling: <i>Actions.click(element).sendKeys(keysToSend).</i> This method is
   * different from {@link WebElement#sendKeys(CharSequence...)} - see {@link
   * #sendKeys(CharSequence...)} for details how.
   *
   * @see #sendKeys(java.lang.CharSequence[])
   * @param target element to focus on.
   * @param keys The keys.
   * @return A self reference.
   * @throws IllegalArgumentException if keys is null
   */
  public Actions sendKeys(WebElement target, CharSequence... keys) {
    return focusInTicks(target).sendKeysInTicks(keys);
  }

  private Actions sendKeysInTicks(CharSequence... keys) {
    Require.nonNull("Keys", keys, "should be a not null CharSequence");
    for (CharSequence key : keys) {
      key.codePoints()
          .forEach(codePoint -> {
            tick(getActiveKeyboard().createKeyDown(codePoint));
            tick(getActiveKeyboard().createKeyUp(codePoint));
          });
    }
    return this;
  }

  private Actions addKeyAction(CharSequence key, IntConsumer consumer) {
    // Verify that we only have a single character to type.
    if (key.codePoints().count() != 1) {
      throw new IllegalStateException(
          String.format("Only one code point is allowed at a time: %s", key));
    }

    key.codePoints().forEach(consumer);

    return this;
  }

  /**
   * Clicks (without releasing) in the middle of the given element. This is equivalent to:
   * <i>Actions.moveToElement(onElement).clickAndHold()</i>
   *
   * @param target Element to move to and click.
   * @return A self reference.
   */
  public Actions clickAndHold(WebElement target) {
    return moveInTicks(target, 0, 0).tick(getActivePointer().createPointerDown(LEFT.asArg()));
  }

  /**
   * Clicks (without releasing) at the current mouse location.
   *
   * @return A self reference.
   */
  public Actions clickAndHold() {
    return tick(getActivePointer().createPointerDown(LEFT.asArg()));
  }

  /**
   * Releases the depressed left mouse button, in the middle of the given element. This is
   * equivalent to: <i>Actions.moveToElement(onElement).release()</i>
   *
   * <p>Invoking this action without invoking {@link #clickAndHold()} first will result in undefined
   * behaviour.
   *
   * @param target Element to release the mouse button above.
   * @return A self reference.
   */
  public Actions release(WebElement target) {
    return moveInTicks(target, 0, 0).tick(getActivePointer().createPointerUp(LEFT.asArg()));
  }

  /**
   * If the element is outside the viewport, scrolls the bottom of the element to the bottom of the
   * viewport.
   *
   * @param element Which element to scroll into the viewport.
   * @return A self reference.
   */
  public Actions scrollToElement(WebElement element) {
    WheelInput.ScrollOrigin scrollOrigin = WheelInput.ScrollOrigin.fromElement(element);
    return tick(getActiveWheel().createScroll(0, 0, 0, 0, this.actionDuration, scrollOrigin));
  }

  /**
   * Scrolls by provided amounts with the origin in the top left corner of the viewport.
   *
   * @param deltaX The distance along X axis to scroll using the wheel. A negative value scrolls
   *     left.
   * @param deltaY The distance along Y axis to scroll using the wheel. A negative value scrolls up.
   * @return A self reference.
   */
  public Actions scrollByAmount(int deltaX, int deltaY) {
    WheelInput.ScrollOrigin scrollOrigin = WheelInput.ScrollOrigin.fromViewport();
    return tick(
        getActiveWheel().createScroll(0, 0, deltaX, deltaY, this.actionDuration, scrollOrigin));
  }

  /**
   * Scrolls by provided amount based on a provided origin. The scroll origin is either the center
   * of an element or the upper left of the viewport plus any offsets. If the origin is an element,
   * and the element is not in the viewport, the bottom of the element will first be scrolled to the
   * bottom of the viewport.
   *
   * @param scrollOrigin Where scroll originates (viewport or element center) plus provided offsets.
   * @param deltaX The distance along X axis to scroll using the wheel. A negative value scrolls
   *     left.
   * @param deltaY The distance along Y axis to scroll using the wheel. A negative value scrolls up.
   * @return A self reference.
   * @throws MoveTargetOutOfBoundsException If the origin with offset is outside the viewport.
   */
  public Actions scrollFromOrigin(WheelInput.ScrollOrigin scrollOrigin, int deltaX, int deltaY) {
    int x = scrollOrigin.getxOffset();
    int y = scrollOrigin.getyOffset();
    return tick(
        getActiveWheel().createScroll(x, y, deltaX, deltaY, this.actionDuration, scrollOrigin));
  }

  /**
   * Releases the depressed left mouse button at the current mouse location.
   *
   * @see #release(org.openqa.selenium.WebElement)
   * @return A self reference.
   */
  public Actions release() {
    return tick(getActivePointer().createPointerUp(LEFT.asArg()));
  }

  /**
   * Clicks in the middle of the given element. Equivalent to:
   * <i>Actions.moveToElement(onElement).click()</i>
   *
   * @param target Element to click.
   * @return A self reference.
   */
  public Actions click(WebElement target) {
    return moveInTicks(target, 0, 0).clickInTicks(LEFT);
  }

  /**
   * Clicks at the current mouse location. Useful when combined with {@link
   * #moveToElement(org.openqa.selenium.WebElement, int, int)} or {@link #moveByOffset(int, int)}.
   *
   * @return A self reference.
   */
  public Actions click() {
    return clickInTicks(LEFT);
  }

  private Actions clickInTicks(PointerInput.MouseButton button) {
    tick(getActivePointer().createPointerDown(button.asArg()));
    tick(getActivePointer().createPointerUp(button.asArg()));
    return this;
  }

  private Actions focusInTicks(WebElement target) {
    return moveInTicks(target, 0, 0).clickInTicks(LEFT);
  }

  /**
   * Performs a double-click at middle of the given element. Equivalent to:
   * <i>Actions.moveToElement(element).doubleClick()</i>
   *
   * @param target Element to move to.
   * @return A self reference.
   */
  public Actions doubleClick(WebElement target) {
    return moveInTicks(target, 0, 0).clickInTicks(LEFT).clickInTicks(LEFT);
  }

  /**
   * Performs a double-click at the current mouse location.
   *
   * @return A self reference.
   */
  public Actions doubleClick() {
    return clickInTicks(LEFT).clickInTicks(LEFT);
  }

  /**
   * Moves the mouse to the middle of the element. The element is scrolled into view and its
   * location is calculated using getClientRects.
   *
   * @param target element to move to.
   * @return A self reference.
   */
  public Actions moveToElement(WebElement target) {
    return moveInTicks(target, 0, 0);
  }

  /**
   * Moves the mouse to an offset from the element's in-view center point.
   *
   * @param target element to move to.
   * @param xOffset Offset from the element's in-view center point. A negative value means an offset
   *     left of the point.
   * @param yOffset Offset from the element's in-view center point. A negative value means an offset
   *     above the point.
   * @return A self reference.
   */
  public Actions moveToElement(WebElement target, int xOffset, int yOffset) {
    return moveInTicks(target, xOffset, yOffset);
  }

  private Actions moveInTicks(WebElement target, int xOffset, int yOffset) {
    return tick(
        getActivePointer()
            .createPointerMove(
                Duration.ofMillis(100), Origin.fromElement(target), xOffset, yOffset));
  }

  /**
   * Moves the mouse from its current position (or 0,0) by the given offset. If the final
   * coordinates of the move are outside the viewport (the mouse will end up outside the browser
   * window), an exception is raised.
   *
   * @param xOffset horizontal offset. A negative value means moving the mouse left.
   * @param yOffset vertical offset. A negative value means moving the mouse up.
   * @return A self reference.
   * @throws MoveTargetOutOfBoundsException if the provided offset is outside the document's
   *     boundaries.
   */
  public Actions moveByOffset(int xOffset, int yOffset) {
    return tick(
        getActivePointer()
            .createPointerMove(Duration.ofMillis(200), Origin.pointer(), xOffset, yOffset));
  }

  /**
   * Moves the mouse to provided coordinates on screen regardless of starting position of the mouse.
   * If the coordinates provided are outside the viewport (the mouse will end up outside the browser
   * window), an exception is raised.
   *
   * @param xCoordinate positive pixel value along horizontal axis in viewport. Numbers increase
   *     going right.
   * @param yCoordinate positive pixel value along vertical axis in viewport. Numbers increase going
   *     down.
   * @return A self reference.
   * @throws MoveTargetOutOfBoundsException if the provided offset is outside the document's
   *     boundaries.
   */
  public Actions moveToLocation(int xCoordinate, int yCoordinate) {
    return tick(
        getActivePointer()
            .createPointerMove(
                Duration.ofMillis(250), Origin.viewport(), xCoordinate, yCoordinate));
  }

  /**
   * Performs a context-click at middle of the given element. First performs a mouseMove to the
   * location of the element.
   *
   * @param target Element to move to.
   * @return A self reference.
   */
  public Actions contextClick(WebElement target) {
    return moveInTicks(target, 0, 0).clickInTicks(RIGHT);
  }

  /**
   * Performs a context-click at the current mouse location.
   *
   * @return A self reference.
   */
  public Actions contextClick() {
    return clickInTicks(RIGHT);
  }

  /**
   * A convenience method that performs click-and-hold at the location of the source element, moves
   * to the location of the target element, then releases the mouse.
   *
   * @param source element to emulate button down at.
   * @param target element to move to and release the mouse at.
   * @return A self reference.
   */
  public Actions dragAndDrop(WebElement source, WebElement target) {
    return moveInTicks(source, 0, 0)
        .tick(getActivePointer().createPointerDown(LEFT.asArg()))
        .moveInTicks(target, 0, 0)
        .tick(getActivePointer().createPointerUp(LEFT.asArg()));
  }

  /**
   * A convenience method that performs click-and-hold at the location of the source element, moves
   * by a given offset, then releases the mouse.
   *
   * @param source element to emulate button down at.
   * @param xOffset horizontal move offset.
   * @param yOffset vertical move offset.
   * @return A self reference.
   */
  public Actions dragAndDropBy(WebElement source, int xOffset, int yOffset) {
    return moveInTicks(source, 0, 0)
        .tick(getActivePointer().createPointerDown(LEFT.asArg()))
        .tick(
            getActivePointer()
                .createPointerMove(Duration.ofMillis(250), Origin.pointer(), xOffset, yOffset))
        .tick(getActivePointer().createPointerUp(LEFT.asArg()));
  }

  /**
   * Performs a pause.
   *
   * @param pause pause duration, in milliseconds.
   * @return A self reference.
   */
  public Actions pause(long pause) {
    return tick(new Pause(getActivePointer(), Duration.ofMillis(pause)));
  }

  public Actions pause(Duration duration) {
    Require.nonNegative("Duration of pause", duration);
    return tick(new Pause(getActivePointer(), duration));
  }

  /**
   * Adds a pre-built {@link Sequence} to run in parallel starting at tick 0 alongside any sequences
   * already queued on this builder. Shorter sequences are padded at the tail with zero-duration
   * pauses. The caller's sequence is copied so later changes do not affect either side.
   *
   * @param sequence the sequence to add
   * @return A self reference.
   * @throws IllegalArgumentException if {@code sequence} is null
   * @throws IllegalStateException if a sequence for the same input source or name already exists
   */
  public Actions addSequence(Sequence sequence) {
    Require.nonNull("Sequence", sequence);
    InputSource device = sequence.getDevice();
    if (sequences.containsKey(device) || hasSourceNamed(device.getName(), device)) {
      throw new IllegalStateException(
          String.format("Sequence for input source already exists: %s", device.getName()));
    }

    sequences.put(device, sequence.copy());

    int maxLength = 0;
    for (Sequence existing : sequences.values()) {
      maxLength = Math.max(maxLength, existing.size());
    }
    for (Sequence existing : sequences.values()) {
      while (existing.size() < maxLength) {
        existing.addAction(new Pause(existing.getDevice(), Duration.ZERO));
      }
    }

    return this;
  }

  /**
   * Performs a single touch tap at the center of {@code target}.
   *
   * @param target element to tap
   * @return A self reference.
   */
  public Actions tap(WebElement target) {
    return tap(Origin.fromElement(Require.nonNull("Target", target)), 0, 0);
  }

  /**
   * Performs a single touch tap at viewport coordinates ({@code x}, {@code y}).
   *
   * @param x horizontal viewport coordinate
   * @param y vertical viewport coordinate
   * @return A self reference.
   */
  public Actions tap(int x, int y) {
    return tap(Origin.viewport(), x, y);
  }

  private Actions tap(Origin origin, int x, int y) {
    PointerInput touch = newTouchPointer("touch");
    return tick(touch.createPointerMove(Duration.ZERO, origin, x, y))
        .tick(touch.createPointerDown(TOUCH.asArg()))
        .tick(touch.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Performs a double touch tap at the center of {@code target}.
   *
   * @param target element to double-tap
   * @return A self reference.
   */
  public Actions doubleTap(WebElement target) {
    return doubleTap(Origin.fromElement(Require.nonNull("Target", target)), 0, 0);
  }

  /**
   * Performs a double touch tap at viewport coordinates ({@code x}, {@code y}).
   *
   * @param x horizontal viewport coordinate
   * @param y vertical viewport coordinate
   * @return A self reference.
   */
  public Actions doubleTap(int x, int y) {
    return doubleTap(Origin.viewport(), x, y);
  }

  private Actions doubleTap(Origin origin, int x, int y) {
    PointerInput touch = newTouchPointer("touch");
    return tick(touch.createPointerMove(Duration.ZERO, origin, x, y))
        .tick(touch.createPointerDown(TOUCH.asArg()))
        .tick(touch.createPointerUp(TOUCH.asArg()))
        .tick(new Pause(touch, DEFAULT_DOUBLE_TAP_INTERVAL))
        .tick(touch.createPointerDown(TOUCH.asArg()))
        .tick(touch.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Performs a 500ms touch long-press at the center of {@code target}.
   *
   * @param target element to press and hold
   * @return A self reference.
   */
  public Actions longPress(WebElement target) {
    return longPress(target, DEFAULT_LONG_PRESS_DURATION);
  }

  /**
   * Performs a touch long-press at the center of {@code target}.
   *
   * @param target element to press and hold
   * @param duration hold duration
   * @return A self reference.
   */
  public Actions longPress(WebElement target, Duration duration) {
    return longPress(Origin.fromElement(Require.nonNull("Target", target)), 0, 0, duration);
  }

  /**
   * Performs a touch long-press at viewport coordinates ({@code x}, {@code y}).
   *
   * @param x horizontal viewport coordinate
   * @param y vertical viewport coordinate
   * @param duration hold duration
   * @return A self reference.
   */
  public Actions longPress(int x, int y, Duration duration) {
    return longPress(Origin.viewport(), x, y, duration);
  }

  private Actions longPress(Origin origin, int x, int y, Duration duration) {
    Require.nonNegative("Duration", duration);
    PointerInput touch = newTouchPointer("touch");
    return tick(touch.createPointerMove(Duration.ZERO, origin, x, y))
        .tick(touch.createPointerDown(TOUCH.asArg()))
        .tick(new Pause(touch, duration))
        .tick(touch.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Presses a touch pointer down at the center of {@code target} without modifying the active mouse
   * pointer.
   *
   * @param target element to press
   * @return A self reference.
   */
  public Actions touchDown(WebElement target) {
    Require.nonNull("Target", target);
    PointerInput touch = selectTouchPointerForDown();
    tick(touch.createPointerMove(Duration.ZERO, Origin.fromElement(target), 0, 0))
        .tick(touch.createPointerDown(TOUCH.asArg()));
    pressedTouchPointer = touch;
    return this;
  }

  /**
   * Moves the active touch pointer to ({@code x}, {@code y}) relative to {@code origin} and presses
   * down with {@code eventProperties}.
   *
   * @param origin coordinate origin
   * @param x horizontal coordinate or offset
   * @param y vertical coordinate or offset
   * @param eventProperties W3C pointer event properties
   * @return A self reference.
   */
  public Actions touchDown(Origin origin, int x, int y, PointerEventProperties eventProperties) {
    Require.nonNull("Origin", origin);
    Require.nonNull("Pointer event properties", eventProperties);
    PointerInput touch = selectTouchPointerForDown();
    tick(touch.createPointerMove(Duration.ZERO, origin, x, y, eventProperties))
        .tick(touch.createPointerDown(TOUCH.asArg(), eventProperties));
    pressedTouchPointer = touch;
    return this;
  }

  /**
   * Moves the currently pressed touch pointer (or the active touch pointer if none is pressed) to
   * ({@code x}, {@code y}) relative to {@code origin} over {@code duration} with {@code
   * eventProperties}.
   *
   * @param origin coordinate origin
   * @param x horizontal coordinate or offset
   * @param y vertical coordinate or offset
   * @param duration move duration
   * @param eventProperties W3C pointer event properties
   * @return A self reference.
   */
  public Actions touchMove(
      Origin origin, int x, int y, Duration duration, PointerEventProperties eventProperties) {
    Require.nonNull("Origin", origin);
    Require.nonNegative("Duration", duration);
    Require.nonNull("Pointer event properties", eventProperties);
    PointerInput touch = getActiveTouchPointer();
    return tick(touch.createPointerMove(duration, origin, x, y, eventProperties));
  }

  /**
   * Releases the currently pressed touch pointer (or the active touch pointer if none is pressed).
   *
   * @return A self reference.
   */
  public Actions touchUp() {
    PointerInput touch = getActiveTouchPointer();
    tick(touch.createPointerUp(TOUCH.asArg()));
    pressedTouchPointer = null;
    return this;
  }

  /**
   * Cancels the currently pressed touch pointer (or the active touch pointer if none is pressed)
   * using W3C {@code pointerCancel}. Note: W3C BiDi {@code input.performActions} does not support
   * {@code pointerCancel}.
   *
   * @return A self reference.
   */
  public Actions touchCancel() {
    PointerInput touch = getActiveTouchPointer();
    tick(touch.createPointerCancel());
    pressedTouchPointer = null;
    return this;
  }

  /**
   * Performs a single-finger swipe using this builder's {@link #getActionDuration()}.
   *
   * @param startX starting viewport X coordinate
   * @param startY starting viewport Y coordinate
   * @param endX ending viewport X coordinate
   * @param endY ending viewport Y coordinate
   * @return A self reference.
   */
  public Actions swipe(int startX, int startY, int endX, int endY) {
    return swipe(startX, startY, endX, endY, actionDuration);
  }

  /**
   * Performs a single-finger swipe between viewport coordinates over {@code duration}.
   *
   * @param startX starting viewport X coordinate
   * @param startY starting viewport Y coordinate
   * @param endX ending viewport X coordinate
   * @param endY ending viewport Y coordinate
   * @param duration swipe duration
   * @return A self reference.
   */
  public Actions swipe(int startX, int startY, int endX, int endY, Duration duration) {
    return swipe(Origin.viewport(), startX, startY, Origin.viewport(), endX, endY, duration);
  }

  /**
   * Performs a single-finger swipe from the center of {@code start} to the center of {@code end}.
   *
   * @param start starting element
   * @param end ending element
   * @param duration swipe duration
   * @return A self reference.
   */
  public Actions swipe(WebElement start, WebElement end, Duration duration) {
    return swipe(
        Origin.fromElement(Require.nonNull("Start element", start)),
        0,
        0,
        Origin.fromElement(Require.nonNull("End element", end)),
        0,
        0,
        duration);
  }

  private Actions swipe(
      Origin startOrigin,
      int startX,
      int startY,
      Origin endOrigin,
      int endX,
      int endY,
      Duration duration) {
    Require.nonNegative("Duration", duration);
    PointerInput touch = newTouchPointer("touch");
    return tick(touch.createPointerMove(Duration.ZERO, startOrigin, startX, startY))
        .tick(touch.createPointerDown(TOUCH.asArg()))
        .tick(touch.createPointerMove(duration, endOrigin, endX, endY))
        .tick(touch.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Performs a fast (100ms) single-finger flick between viewport coordinates.
   *
   * @param startX starting viewport X coordinate
   * @param startY starting viewport Y coordinate
   * @param endX ending viewport X coordinate
   * @param endY ending viewport Y coordinate
   * @return A self reference.
   */
  public Actions flick(int startX, int startY, int endX, int endY) {
    return swipe(startX, startY, endX, endY, DEFAULT_FLICK_DURATION);
  }

  /**
   * Drags {@code source} to {@code target} with a touch pointer using {@link #getActionDuration()}.
   *
   * @param source element to touch down on
   * @param target element to release on
   * @return A self reference.
   */
  public Actions touchDragAndDrop(WebElement source, WebElement target) {
    return swipe(
        Require.nonNull("Source element", source),
        Require.nonNull("Target element", target),
        actionDuration);
  }

  /**
   * Drags {@code source} by ({@code xOffset}, {@code yOffset}) with a touch pointer using {@link
   * #getActionDuration()}.
   *
   * @param source element to touch down on
   * @param xOffset horizontal drag offset
   * @param yOffset vertical drag offset
   * @return A self reference.
   */
  public Actions touchDragAndDropBy(WebElement source, int xOffset, int yOffset) {
    return swipe(
        Origin.fromElement(Require.nonNull("Source element", source)),
        0,
        0,
        Origin.pointer(),
        xOffset,
        yOffset,
        actionDuration);
  }

  /**
   * Scrolls using a single-finger swipe from ({@code startX}, {@code startY}) by ({@code deltaX},
   * {@code deltaY}) using {@link #getActionDuration()}.
   *
   * @param startX starting viewport X coordinate
   * @param startY starting viewport Y coordinate
   * @param deltaX horizontal displacement
   * @param deltaY vertical displacement
   * @return A self reference.
   */
  public Actions touchScroll(int startX, int startY, int deltaX, int deltaY) {
    return touchScroll(startX, startY, deltaX, deltaY, actionDuration);
  }

  /**
   * Scrolls using a single-finger swipe from ({@code startX}, {@code startY}) by ({@code deltaX},
   * {@code deltaY}) over {@code duration}.
   *
   * @param startX starting viewport X coordinate
   * @param startY starting viewport Y coordinate
   * @param deltaX horizontal displacement
   * @param deltaY vertical displacement
   * @param duration scroll duration
   * @return A self reference.
   */
  public Actions touchScroll(int startX, int startY, int deltaX, int deltaY, Duration duration) {
    return swipe(
        startX, startY, Math.addExact(startX, deltaX), Math.addExact(startY, deltaY), duration);
  }

  /**
   * Performs a two-finger zoom (pinch-open) centered at viewport point {@code locus}.
   *
   * @param locus center point in viewport coordinates
   * @param startRadius starting half-distance between fingers in pixels ({@code >= 0})
   * @param endRadius ending half-distance between fingers in pixels ({@code >= startRadius})
   * @param pinchAngle gesture axis angle in radians ({@code 0} = horizontal +X, {@code π/2} = +Y)
   * @param duration move duration
   * @return A self reference.
   */
  public Actions zoom(
      Point locus, int startRadius, int endRadius, double pinchAngle, Duration duration) {
    Require.nonNull("Locus", locus);
    return pinchZoom(
        Origin.viewport(), locus.x, locus.y, startRadius, endRadius, pinchAngle, duration, true);
  }

  /**
   * Performs a two-finger zoom (pinch-open) centered on {@code target}. Offsets landing outside the
   * viewport cause drivers to raise {@link MoveTargetOutOfBoundsException}.
   *
   * @param target element whose in-view center is used as the gesture origin
   * @param startRadius starting half-distance between fingers in pixels ({@code >= 0})
   * @param endRadius ending half-distance between fingers in pixels ({@code >= startRadius})
   * @param pinchAngle gesture axis angle in radians ({@code 0} = horizontal +X, {@code π/2} = +Y)
   * @param duration move duration
   * @return A self reference.
   */
  public Actions zoom(
      WebElement target, int startRadius, int endRadius, double pinchAngle, Duration duration) {
    Require.nonNull("Target", target);
    return pinchZoom(
        Origin.fromElement(target), 0, 0, startRadius, endRadius, pinchAngle, duration, true);
  }

  /**
   * Performs a two-finger pinch (pinch-close) centered at viewport point {@code locus}.
   *
   * @param locus center point in viewport coordinates
   * @param startRadius starting half-distance between fingers in pixels ({@code >= endRadius})
   * @param endRadius ending half-distance between fingers in pixels ({@code >= 0})
   * @param pinchAngle gesture axis angle in radians ({@code 0} = horizontal +X, {@code π/2} = +Y)
   * @param duration move duration
   * @return A self reference.
   */
  public Actions pinch(
      Point locus, int startRadius, int endRadius, double pinchAngle, Duration duration) {
    Require.nonNull("Locus", locus);
    return pinchZoom(
        Origin.viewport(), locus.x, locus.y, startRadius, endRadius, pinchAngle, duration, false);
  }

  /**
   * Performs a two-finger pinch (pinch-close) centered on {@code target}. Offsets landing outside
   * the viewport cause drivers to raise {@link MoveTargetOutOfBoundsException}.
   *
   * @param target element whose in-view center is used as the gesture origin
   * @param startRadius starting half-distance between fingers in pixels ({@code >= endRadius})
   * @param endRadius ending half-distance between fingers in pixels ({@code >= 0})
   * @param pinchAngle gesture axis angle in radians ({@code 0} = horizontal +X, {@code π/2} = +Y)
   * @param duration move duration
   * @return A self reference.
   */
  public Actions pinch(
      WebElement target, int startRadius, int endRadius, double pinchAngle, Duration duration) {
    Require.nonNull("Target", target);
    return pinchZoom(
        Origin.fromElement(target), 0, 0, startRadius, endRadius, pinchAngle, duration, false);
  }

  private Actions pinchZoom(
      Origin origin,
      int centerX,
      int centerY,
      int startRadius,
      int endRadius,
      double pinchAngle,
      Duration duration,
      boolean isZoom) {
    Require.nonNull("Origin", origin);
    Require.nonNegative("Duration", duration);
    if (isZoom) {
      Require.nonNegative("Start radius", startRadius);
      Require.precondition(
          endRadius >= startRadius,
          "End radius (%d) must be greater than or equal to start radius (%d)",
          endRadius,
          startRadius);
    } else {
      Require.nonNegative("End radius", endRadius);
      Require.precondition(
          startRadius >= endRadius,
          "Start radius (%d) must be greater than or equal to end radius (%d)",
          startRadius,
          endRadius);
    }
    Require.precondition(Double.isFinite(pinchAngle), "Pinch angle must be finite: %s", pinchAngle);

    int startDx = Math.toIntExact(Math.round(startRadius * Math.cos(pinchAngle)));
    int startDy = Math.toIntExact(Math.round(startRadius * Math.sin(pinchAngle)));
    int endDx = Math.toIntExact(Math.round(endRadius * Math.cos(pinchAngle)));
    int endDy = Math.toIntExact(Math.round(endRadius * Math.sin(pinchAngle)));

    int f1StartX = Math.subtractExact(centerX, startDx);
    int f1StartY = Math.subtractExact(centerY, startDy);
    int f2StartX = Math.addExact(centerX, startDx);
    int f2StartY = Math.addExact(centerY, startDy);
    int f1EndX = Math.subtractExact(centerX, endDx);
    int f1EndY = Math.subtractExact(centerY, endDy);
    int f2EndX = Math.addExact(centerX, endDx);
    int f2EndY = Math.addExact(centerY, endDy);

    PointerInput finger1 = newTouchPointer("touch");
    PointerInput finger2 = newTouchPointer("touch");

    return tick(
            finger1.createPointerMove(Duration.ZERO, origin, f1StartX, f1StartY),
            finger2.createPointerMove(Duration.ZERO, origin, f2StartX, f2StartY))
        .tick(finger1.createPointerDown(TOUCH.asArg()), finger2.createPointerDown(TOUCH.asArg()))
        .tick(
            finger1.createPointerMove(duration, origin, f1EndX, f1EndY),
            finger2.createPointerMove(duration, origin, f2EndX, f2EndY))
        .tick(finger1.createPointerUp(TOUCH.asArg()), finger2.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Performs a parallel two-finger scroll centered at viewport point {@code locus}.
   *
   * @param locus center point in viewport coordinates
   * @param deltaX horizontal displacement
   * @param deltaY vertical displacement
   * @param duration move duration
   * @return A self reference.
   */
  public Actions twoFingerScroll(Point locus, int deltaX, int deltaY, Duration duration) {
    Require.nonNull("Locus", locus);
    Require.nonNegative("Duration", duration);

    int f1StartX = Math.subtractExact(locus.x, DEFAULT_TWO_FINGER_HALF_SPACING);
    int f2StartX = Math.addExact(locus.x, DEFAULT_TWO_FINGER_HALF_SPACING);
    int f1EndX = Math.addExact(f1StartX, deltaX);
    int f2EndX = Math.addExact(f2StartX, deltaX);
    int endY = Math.addExact(locus.y, deltaY);

    PointerInput finger1 = newTouchPointer("touch");
    PointerInput finger2 = newTouchPointer("touch");

    return tick(
            finger1.createPointerMove(Duration.ZERO, Origin.viewport(), f1StartX, locus.y),
            finger2.createPointerMove(Duration.ZERO, Origin.viewport(), f2StartX, locus.y))
        .tick(finger1.createPointerDown(TOUCH.asArg()), finger2.createPointerDown(TOUCH.asArg()))
        .tick(
            finger1.createPointerMove(duration, Origin.viewport(), f1EndX, endY),
            finger2.createPointerMove(duration, Origin.viewport(), f2EndX, endY))
        .tick(finger1.createPointerUp(TOUCH.asArg()), finger2.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Performs a two-finger rotation around viewport point {@code locus} at {@code radius}, sampled
   * in steps of at most {@code π/12} radians so radial chord error stays below 1%.
   *
   * @param locus center point in viewport coordinates
   * @param radius circle radius in pixels ({@code >= 0})
   * @param startAngle starting angle in radians
   * @param endAngle ending angle in radians
   * @param duration total rotation duration
   * @return A self reference.
   */
  public Actions rotate(
      Point locus, int radius, double startAngle, double endAngle, Duration duration) {
    Require.nonNull("Locus", locus);
    Require.nonNegative("Radius", radius);
    Require.nonNegative("Duration", duration);
    Require.precondition(Double.isFinite(startAngle), "Start angle must be finite: %s", startAngle);
    Require.precondition(Double.isFinite(endAngle), "End angle must be finite: %s", endAngle);

    double sweep = Math.abs(endAngle - startAngle);
    long rawSteps = Math.max(1L, (long) Math.ceil(sweep / (Math.PI / 12.0)));
    Require.precondition(rawSteps <= MAX_ROTATION_STEPS, "Rotation sweep is too large: %s", sweep);
    int steps = (int) rawSteps;

    PointerInput finger1 = newTouchPointer("touch");
    PointerInput finger2 = newTouchPointer("touch");

    int startDx = Math.toIntExact(Math.round(radius * Math.cos(startAngle)));
    int startDy = Math.toIntExact(Math.round(radius * Math.sin(startAngle)));
    tick(
            finger1.createPointerMove(
                Duration.ZERO,
                Origin.viewport(),
                Math.addExact(locus.x, startDx),
                Math.addExact(locus.y, startDy)),
            finger2.createPointerMove(
                Duration.ZERO,
                Origin.viewport(),
                Math.subtractExact(locus.x, startDx),
                Math.subtractExact(locus.y, startDy)))
        .tick(finger1.createPointerDown(TOUCH.asArg()), finger2.createPointerDown(TOUCH.asArg()));

    long totalMs = duration.toMillis();
    long baseMs = totalMs / steps;
    long remainder = totalMs % steps;

    for (int i = 1; i <= steps; i++) {
      double angle = startAngle + (endAngle - startAngle) * ((double) i / steps);
      int dx = Math.toIntExact(Math.round(radius * Math.cos(angle)));
      int dy = Math.toIntExact(Math.round(radius * Math.sin(angle)));
      Duration stepDuration = Duration.ofMillis(baseMs + (i <= remainder ? 1 : 0));
      tick(
          finger1.createPointerMove(
              stepDuration,
              Origin.viewport(),
              Math.addExact(locus.x, dx),
              Math.addExact(locus.y, dy)),
          finger2.createPointerMove(
              stepDuration,
              Origin.viewport(),
              Math.subtractExact(locus.x, dx),
              Math.subtractExact(locus.y, dy)));
    }

    return tick(finger1.createPointerUp(TOUCH.asArg()), finger2.createPointerUp(TOUCH.asArg()));
  }

  /**
   * Performs a simultaneous multi-finger tap at the given viewport coordinates.
   *
   * @param points one or more viewport points to tap simultaneously
   * @return A self reference.
   */
  public Actions multiFingerTap(Point... points) {
    Require.nonNull("Points", points);
    Require.precondition(points.length >= 1, "At least one point is required");
    PointerInput[] fingers = new PointerInput[points.length];
    Interaction[] moves = new Interaction[points.length];
    Interaction[] downs = new Interaction[points.length];
    Interaction[] ups = new Interaction[points.length];
    for (int i = 0; i < points.length; i++) {
      Point point = Require.nonNull("Point", points[i]);
      fingers[i] = newTouchPointer("touch");
      moves[i] = fingers[i].createPointerMove(Duration.ZERO, Origin.viewport(), point.x, point.y);
      downs[i] = fingers[i].createPointerDown(TOUCH.asArg());
      ups[i] = fingers[i].createPointerUp(TOUCH.asArg());
    }
    return tick(moves).tick(downs).tick(ups);
  }

  /**
   * Performs a simultaneous multi-finger tap spaced symmetrically around the center of {@code
   * target}.
   *
   * @param fingers number of fingers ({@code >= 1})
   * @param target element to tap
   * @return A self reference.
   */
  public Actions multiFingerTap(int fingers, WebElement target) {
    Require.precondition(fingers >= 1, "Number of fingers must be at least 1: %d", fingers);
    Origin origin = Origin.fromElement(Require.nonNull("Target", target));
    Interaction[] moves = new Interaction[fingers];
    Interaction[] downs = new Interaction[fingers];
    Interaction[] ups = new Interaction[fingers];
    double startOffset = -((fingers - 1) * DEFAULT_MULTI_FINGER_SPACING) / 2.0;
    for (int i = 0; i < fingers; i++) {
      PointerInput finger = newTouchPointer("touch");
      int xOffset = Math.toIntExact(Math.round(startOffset + i * DEFAULT_MULTI_FINGER_SPACING));
      moves[i] = finger.createPointerMove(Duration.ZERO, origin, xOffset, 0);
      downs[i] = finger.createPointerDown(TOUCH.asArg());
      ups[i] = finger.createPointerUp(TOUCH.asArg());
    }
    return tick(moves).tick(downs).tick(ups);
  }

  public Actions tick(Interaction... actions) {
    // All actions must be for a unique source.
    Set<InputSource> seenSources = new HashSet<>();
    for (Interaction action : actions) {
      boolean freshlyAdded = seenSources.add(action.getSource());
      if (!freshlyAdded) {
        throw new IllegalStateException(
            String.format(
                "You may only add one action per input source per tick: %s",
                Arrays.toString(actions)));
      }
    }

    // Ensure all new sequences start at the current tick length before adding actions.
    for (InputSource source : seenSources) {
      getSequence(source);
    }

    // Add all actions to sequences
    for (Interaction action : actions) {
      getSequence(action.getSource()).addAction(action);
    }

    // And now pad the remaining sequences with a pause.
    Set<InputSource> unseen = new HashSet<>(sequences.keySet());
    unseen.removeAll(seenSources);
    for (InputSource source : unseen) {
      getSequence(source).addAction(new Pause(source, Duration.ZERO));
    }

    return this;
  }

  public Actions setActiveKeyboard(String name) {
    InputSource inputSource =
        sequences.keySet().stream()
            .filter(input -> Objects.equals(input.getName(), name))
            .findFirst()
            .orElse(null);

    if (inputSource == null) {
      this.activeKeyboard = new KeyInput(name);
    } else {
      this.activeKeyboard = (KeyInput) inputSource;
    }

    return this;
  }

  public Actions setActivePointer(PointerInput.Kind kind, String name) {
    InputSource inputSource =
        sequences.keySet().stream()
            .filter(input -> Objects.equals(input.getName(), name))
            .findFirst()
            .orElse(null);

    if (inputSource == null) {
      this.activePointer = new PointerInput(kind, name);
    } else {
      this.activePointer = (PointerInput) inputSource;
    }

    return this;
  }

  public Actions setActiveWheel(String name) {
    InputSource inputSource =
        sequences.keySet().stream()
            .filter(input -> Objects.equals(input.getName(), name))
            .findFirst()
            .orElse(null);

    if (inputSource == null) {
      this.activeWheel = new WheelInput(name);
    } else {
      this.activeWheel = (WheelInput) inputSource;
    }

    return this;
  }

  public KeyInput getActiveKeyboard() {
    if (this.activeKeyboard == null) {
      setActiveKeyboard("default keyboard");
    }
    return Require.nonNull("ActiveKeyboard", this.activeKeyboard);
  }

  public PointerInput getActivePointer() {
    if (this.activePointer == null) {
      setActivePointer(PointerInput.Kind.MOUSE, "default mouse");
    }
    return Require.nonNull("ActivePointer", this.activePointer);
  }

  public WheelInput getActiveWheel() {
    if (this.activeWheel == null) {
      setActiveWheel("default wheel");
    }
    return Require.nonNull("ActiveWheel", this.activeWheel);
  }

  public Duration getActionDuration() {
    return this.actionDuration;
  }

  /**
   * Generates a composite action containing all actions so far, ready to be performed (and resets
   * the internal builder state, so subsequent calls to this method will contain fresh sequences).
   *
   * <p><b>Warning</b>: you may want to call {@link #perform()} instead to actually perform the
   * actions.
   *
   * @return the composite action
   */
  public Action build() {
    Action toReturn = new BuiltAction(driver, new LinkedHashMap<>(sequences));
    sequences.clear();
    return toReturn;
  }

  /** A convenience method for performing the actions without calling build() first. */
  public void perform() {
    build().perform();
  }

  private boolean hasSourceNamed(String name, @Nullable InputSource excluding) {
    for (InputSource input : sequences.keySet()) {
      if (input != excluding && Objects.equals(input.getName(), name)) {
        return true;
      }
    }
    return isReservedByOther(activePointer, name, excluding)
        || isReservedByOther(pressedTouchPointer, name, excluding)
        || isReservedByOther(activeKeyboard, name, excluding)
        || isReservedByOther(activeWheel, name, excluding);
  }

  private static boolean isReservedByOther(
      @Nullable InputSource candidate, String name, @Nullable InputSource excluding) {
    return candidate != null && candidate != excluding && Objects.equals(candidate.getName(), name);
  }

  private PointerInput newTouchPointer(String prefix) {
    String candidate;
    do {
      candidate = prefix + "-" + (++touchPointerCounter);
    } while (hasSourceNamed(candidate, null));
    return new PointerInput(Kind.TOUCH, candidate);
  }

  private PointerInput selectTouchPointerForDown() {
    PointerInput selected = resolveTouchPointer();
    if (pressedTouchPointer != null && pressedTouchPointer != selected) {
      throw new IllegalStateException(
          String.format("Touch pointer is already pressed: %s", pressedTouchPointer.getName()));
    }
    return selected;
  }

  private PointerInput getActiveTouchPointer() {
    return pressedTouchPointer != null ? pressedTouchPointer : resolveTouchPointer();
  }

  private PointerInput resolveTouchPointer() {
    if (activePointer != null && activePointer.getKind() == Kind.TOUCH) {
      if (hasSourceNamed(activePointer.getName(), activePointer)) {
        throw new IllegalStateException(
            String.format("Sequence for input source already exists: %s", activePointer.getName()));
      }
      return activePointer;
    }
    return ensureActiveTouchPointer();
  }

  private PointerInput ensureActiveTouchPointer() {
    if (activeTouchPointer == null
        || (hasSourceNamed(activeTouchPointer.getName(), activeTouchPointer)
            && !sequences.containsKey(activeTouchPointer))) {
      activeTouchPointer =
          hasSourceNamed("default touch", null)
              ? newTouchPointer("default touch")
              : new PointerInput(Kind.TOUCH, "default touch");
    }
    return activeTouchPointer;
  }

  private Sequence getSequence(InputSource source) {
    Sequence sequence = sequences.get(source);
    if (sequence != null) {
      return sequence;
    }

    int longest = 0;
    for (Sequence examining : sequences.values()) {
      longest = Math.max(longest, examining.size());
    }

    sequence = new Sequence(source, longest);
    sequences.put(source, sequence);

    return sequence;
  }

  public Collection<Sequence> getSequences() {
    return sequences.values();
  }

  private static class BuiltAction implements Action {
    private final WebDriver driver;
    private final Map<InputSource, Sequence> sequences;

    private BuiltAction(WebDriver driver, Map<InputSource, Sequence> sequences) {
      this.driver = driver;
      this.sequences = sequences;
    }

    @Override
    public void perform() {
      ((Interactive) driver).perform(sequences.values());
    }
  }
}
