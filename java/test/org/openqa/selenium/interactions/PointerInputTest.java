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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.openqa.selenium.remote.Dialect.W3C;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.Point;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.WrappedWebElement;
import org.openqa.selenium.interactions.PointerInput.Kind;
import org.openqa.selenium.interactions.PointerInput.MouseButton;
import org.openqa.selenium.interactions.PointerInput.Origin;
import org.openqa.selenium.interactions.PointerInput.PointerEventProperties;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.json.PropertySetting;
import org.openqa.selenium.remote.RemoteWebElement;

@Tag("UnitTests")
class PointerInputTest {

  @Test
  void encodesWrappedElementInMoveOrigin() {
    RemoteWebElement innerElement = new RemoteWebElement();
    innerElement.setId("12345");
    WebElement element = new WrappedWebElement(innerElement);

    PointerInput pointerInput = new PointerInput(Kind.MOUSE, null);
    Interaction move =
        pointerInput.createPointerMove(Duration.ofMillis(100), Origin.fromElement(element), 0, 0);
    Sequence sequence = new Sequence(move.getSource(), 0).addAction(move);

    String rawJson = new Json().toJson(sequence);
    ActionSequenceJson json =
        new Json().toType(rawJson, ActionSequenceJson.class, PropertySetting.BY_FIELD);

    assertThat(json.actions).hasSize(1);
    assertThat(json.actions.get(0).origin)
        .containsExactlyInAnyOrderEntriesOf(Map.of(W3C.getEncodedElementKey(), "12345"));
  }

  @Test
  void acceptsPointerEventProperties() {
    PointerInput pen = new PointerInput(PointerInput.Kind.PEN, "my pen");
    Interaction pointerDown =
        pen.createPointerDown(0, PointerInput.eventProperties().setHeight(12).setTiltX(30));

    Map<String, Object> encode = ((Encodable) pointerDown).encode();

    assertThat(encode.get("height")).isEqualTo((float) 12);
  }

  @Test
  void createsPointerCancelAndRejectsNonPointerDevice() {
    PointerInput touch = new PointerInput(Kind.TOUCH, "finger");
    Interaction cancel = touch.createPointerCancel();

    assertThat(((Encodable) cancel).encode())
        .containsExactlyEntriesOf(Map.of("type", "pointerCancel"));

    Sequence keySequence = new Sequence(new KeyInput("kb"), 0);
    assertThatThrownBy(() -> keySequence.addAction(cancel))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void addsTouchMouseButtonWithoutShiftingExistingOrdinals() {
    assertThat(MouseButton.TOUCH.asArg()).isEqualTo(0);
    assertThat(MouseButton.LEFT.ordinal()).isEqualTo(0);
    assertThat(MouseButton.MIDDLE.ordinal()).isEqualTo(1);
    assertThat(MouseButton.RIGHT.ordinal()).isEqualTo(2);
    assertThat(MouseButton.BACK.ordinal()).isEqualTo(3);
    assertThat(MouseButton.FORWARD.ordinal()).isEqualTo(4);
  }

  @Test
  void pointerPressFourArgConstructorRejectsNegativeButton() {
    PointerInput touch = new PointerInput(Kind.TOUCH, "finger");
    PointerEventProperties props = PointerInput.eventProperties().setPressure(0.5f);

    assertThat(catchThrowable(() -> touch.createPointerDown(-1, props)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("-1");
    assertThat(catchThrowable(() -> touch.createPointerUp(-1, props)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("-1");
  }

  @Test
  void encodesAllNinePointerEventPropertiesAndRejectsNonFiniteFloats() {
    PointerEventProperties full =
        PointerInput.eventProperties()
            .setWidth(10f)
            .setHeight(12f)
            .setPressure(0.6f)
            .setTangentialPressure(-0.25f)
            .setTiltX(-30)
            .setTiltY(45)
            .setTwist(180)
            .setAltitudeAngle(0.5f)
            .setAzimuthAngle(1.5f);

    assertThat(full.encode())
        .containsOnlyKeys(
            "width",
            "height",
            "pressure",
            "tangentialPressure",
            "tiltX",
            "tiltY",
            "twist",
            "altitudeAngle",
            "azimuthAngle");
    assertThat(PointerInput.eventProperties().setWidth(4f).encode()).containsOnlyKeys("width");

    assertThatThrownBy(() -> PointerInput.eventProperties().setWidth(Float.NaN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PointerInput.eventProperties().setHeight(Float.POSITIVE_INFINITY))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PointerInput.eventProperties().setPressure(Float.NaN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PointerInput.eventProperties().setTangentialPressure(Float.NaN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PointerInput.eventProperties().setAltitudeAngle(Float.NaN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PointerInput.eventProperties().setAzimuthAngle(Float.NaN))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void addSequenceAlignsAtTickZeroTailPadsAndIsolatesCallerSequence() {
    RecordingDriver recording = recordingDriver();
    PointerInput finger1 = new PointerInput(Kind.TOUCH, "finger1");
    PointerInput finger2 = new PointerInput(Kind.TOUCH, "finger2");

    Sequence seq1 =
        new Sequence(finger1, 0)
            .addAction(finger1.createPointerMove(Duration.ZERO, Origin.viewport(), 10, 20))
            .addAction(finger1.createPointerDown(MouseButton.TOUCH.asArg()))
            .addAction(finger1.createPointerUp(MouseButton.TOUCH.asArg()));
    Sequence seq2 =
        new Sequence(finger2, 0)
            .addAction(finger2.createPointerMove(Duration.ZERO, Origin.viewport(), 50, 60));

    Actions actions = new Actions(recording.driver).addSequence(seq1).addSequence(seq2);

    // Mutate caller's sequence after addSequence; builder copy must be unaffected
    seq2.addAction(finger2.createPointerDown(MouseButton.TOUCH.asArg()));

    actions.perform();

    Map<String, Map<String, Object>> byId = byId(recording.performed);
    assertThat(byId).containsOnlyKeys("finger1", "finger2");
    assertThat(actionsOf(byId.get("finger1"))).hasSize(3);
    assertThat(actionsOf(byId.get("finger2"))).hasSize(3);
    assertThat(actionsOf(byId.get("finger2")).get(0).get("type")).isEqualTo("pointerMove");
    assertThat(actionsOf(byId.get("finger2")).get(1).get("type")).isEqualTo("pause");
    assertThat(actionsOf(byId.get("finger2")).get(2).get("type")).isEqualTo("pause");
  }

  @Test
  void addSequencePreservesExistingDefaultMouseAndRejectsDuplicatesOrNull() {
    RecordingDriver recording = recordingDriver();
    WebElement target = elementWithId("el-1");
    PointerInput finger = new PointerInput(Kind.TOUCH, "finger1");
    Sequence touchSeq =
        new Sequence(finger, 0)
            .addAction(finger.createPointerMove(Duration.ZERO, Origin.viewport(), 5, 5));

    Actions actions = new Actions(recording.driver).click(target).addSequence(touchSeq);

    assertThatThrownBy(() -> actions.addSequence(null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> actions.addSequence(touchSeq))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> actions.addSequence(new Sequence(new PointerInput(Kind.MOUSE, "finger1"), 0)))
        .isInstanceOf(IllegalStateException.class);

    actions.perform();

    Map<String, Map<String, Object>> byId = byId(recording.performed);
    assertThat(byId).containsOnlyKeys("default mouse", "finger1");
    assertThat(actionsOf(byId.get("default mouse"))).hasSize(3);
    assertThat(actionsOf(byId.get("finger1"))).hasSize(3);
    assertThat(actionsOf(byId.get("finger1")).get(0).get("type")).isEqualTo("pointerMove");
    assertThat(actionsOf(byId.get("finger1")).get(1).get("type")).isEqualTo("pause");
    assertThat(actionsOf(byId.get("finger1")).get(2).get("type")).isEqualTo("pause");
  }

  @Test
  void singleTouchGesturesHonorActionDurationAndLeaveActiveMouseUntouched() {
    RecordingDriver recording = recordingDriver();
    WebElement source = elementWithId("src");
    WebElement target = elementWithId("dst");
    Actions actions = new Actions(recording.driver, Duration.ofMillis(75));

    actions
        .tap(source)
        .tap(10, 20)
        .doubleTap(source)
        .doubleTap(30, 40)
        .longPress(source)
        .longPress(50, 60, Duration.ofMillis(700))
        .swipe(0, 0, 100, 0)
        .flick(0, 0, 100, 0)
        .touchDragAndDrop(source, target)
        .touchDragAndDropBy(source, 40, -15)
        .touchScroll(10, 20, 30, 40);

    assertThat(actions.getActivePointer().getKind()).isEqualTo(Kind.MOUSE);
    assertThat(actions.getActivePointer().getName()).isEqualTo("default mouse");

    actions.perform();

    assertThat(recording.performed).hasSize(11);
    for (Map<String, Object> seq : recording.performed) {
      assertThat(pointerType(seq)).isEqualTo("touch");
    }

    Map<String, Map<String, Object>> byId = byId(recording.performed);
    List<Map<String, Object>> defaultSwipe = nonPauseActions(byId.get("touch-7"));
    assertThat(defaultSwipe.get(2).get("duration")).isEqualTo(75L);

    List<Map<String, Object>> flickActions = nonPauseActions(byId.get("touch-8"));
    assertThat(flickActions.get(2).get("duration")).isEqualTo(100L);

    List<Map<String, Object>> longPressDefault = actionsOf(byId.get("touch-5"));
    assertThat(
            longPressDefault.get(
                longPressDefault.indexOf(nonPauseActions(byId.get("touch-5")).get(1)) + 1))
        .containsEntry("type", "pause")
        .containsEntry("duration", 500L);

    List<Map<String, Object>> dragBy = nonPauseActions(byId.get("touch-10"));
    assertThat(dragBy.get(2).get("origin")).isEqualTo("pointer");
    assertThat(dragBy.get(2).get("x")).isEqualTo(40);
    assertThat(dragBy.get(2).get("y")).isEqualTo(-15);
    assertThat(dragBy.get(2).get("duration")).isEqualTo(75L);

    List<Map<String, Object>> scroll = nonPauseActions(byId.get("touch-11"));
    assertThat(scroll.get(2).get("x")).isEqualTo(40);
    assertThat(scroll.get(2).get("y")).isEqualTo(60);
    assertThat(scroll.get(2).get("duration")).isEqualTo(75L);
  }

  @Test
  void touchPrimitivesShareActiveTouchPointerAndRespectExplicitTouchActivePointer() {
    RecordingDriver recording = recordingDriver();
    PointerEventProperties props = PointerInput.eventProperties().setPressure(0.4f);

    new Actions(recording.driver)
        .touchDown(Origin.viewport(), 10, 20, props)
        .touchMove(Origin.viewport(), 30, 40, Duration.ofMillis(120), props)
        .touchUp()
        .touchCancel()
        .perform();

    assertThat(recording.performed).hasSize(1);
    assertThat(recording.performed.get(0).get("id")).isEqualTo("default touch");
    assertThat(pointerType(recording.performed.get(0))).isEqualTo("touch");
    List<Map<String, Object>> seq = actionsOf(recording.performed.get(0));
    assertThat(seq)
        .extracting(a -> a.get("type"))
        .containsExactly("pointerMove", "pointerDown", "pointerMove", "pointerUp", "pointerCancel");

    recording.performed.clear();
    new Actions(recording.driver)
        .setActivePointer(Kind.TOUCH, "my finger")
        .touchDown(elementWithId("el"))
        .touchUp()
        .perform();

    assertThat(recording.performed).hasSize(1);
    assertThat(recording.performed.get(0).get("id")).isEqualTo("my finger");
  }

  @Test
  void zoomAndPinchComputeExactRadialCoordinatesAndUniqueIds() {
    RecordingDriver recording = recordingDriver();
    Point locus = new Point(200, 150);

    new Actions(recording.driver).zoom(locus, 20, 80, 0.0, Duration.ofMillis(300)).perform();

    assertThat(recording.performed).hasSize(2);
    Map<String, Map<String, Object>> zoomById = byId(recording.performed);
    Map<String, Object> f1 = zoomById.get("touch-1");
    Map<String, Object> f2 = zoomById.get("touch-2");
    assertThat(f1.get("id")).isNotEqualTo(f2.get("id"));
    assertThat(pointerType(f1)).isEqualTo("touch");
    assertThat(pointerType(f2)).isEqualTo("touch");

    assertThat(actionsOf(f1)).hasSize(4);
    assertThat(actionsOf(f2)).hasSize(4);
    assertThat(actionsOf(f1).get(0)).containsEntry("x", 180).containsEntry("y", 150);
    assertThat(actionsOf(f1).get(2)).containsEntry("x", 120).containsEntry("y", 150);
    assertThat(actionsOf(f2).get(0)).containsEntry("x", 220).containsEntry("y", 150);
    assertThat(actionsOf(f2).get(2)).containsEntry("x", 280).containsEntry("y", 150);

    recording.performed.clear();
    new Actions(recording.driver)
        .pinch(locus, 60, 10, Math.PI / 2.0, Duration.ofMillis(250))
        .perform();

    Map<String, Map<String, Object>> pinchById = byId(recording.performed);
    assertThat(actionsOf(pinchById.get("touch-1")).get(0))
        .containsEntry("x", 200)
        .containsEntry("y", 90);
    assertThat(actionsOf(pinchById.get("touch-1")).get(2))
        .containsEntry("x", 200)
        .containsEntry("y", 140);
    assertThat(actionsOf(pinchById.get("touch-2")).get(0))
        .containsEntry("x", 200)
        .containsEntry("y", 210);
    assertThat(actionsOf(pinchById.get("touch-2")).get(2))
        .containsEntry("x", 200)
        .containsEntry("y", 160);

    recording.performed.clear();
    WebElement el = elementWithId("box");
    new Actions(recording.driver)
        .zoom(el, 10, 50, Math.PI / 4.0, Duration.ofMillis(200))
        .pinch(el, 40, 40, 0.0, Duration.ofMillis(100))
        .perform();

    assertThat(recording.performed).hasSize(4);
    assertThat(recording.performed).extracting(m -> m.get("id")).doesNotHaveDuplicates();
    Map<String, Map<String, Object>> chainedById = byId(recording.performed);
    assertThat(actionsOf(chainedById.get("touch-1"))).hasSize(8);
    assertThat(actionsOf(chainedById.get("touch-2"))).hasSize(8);
    assertThat(actionsOf(chainedById.get("touch-3"))).hasSize(8);
    assertThat(actionsOf(chainedById.get("touch-4"))).hasSize(8);
    assertThat(firstNonPauseIndex(chainedById.get("touch-3"))).isEqualTo(4);
    assertThat(firstNonPauseIndex(chainedById.get("touch-4"))).isEqualTo(4);
    assertThat(nonPauseActions(chainedById.get("touch-1")).get(2))
        .containsEntry("x", -35)
        .containsEntry("y", -35);
    assertThat(nonPauseActions(chainedById.get("touch-2")).get(2))
        .containsEntry("x", 35)
        .containsEntry("y", 35);
    assertThat(nonPauseActions(chainedById.get("touch-1")).get(0).get("origin")).isSameAs(el);
  }

  @Test
  void twoFingerScrollRotateAndMultiFingerTapEmitExpectedTicksAndDurations() {
    RecordingDriver recording = recordingDriver();
    new Actions(recording.driver)
        .twoFingerScroll(new Point(300, 200), 40, -60, Duration.ofMillis(250))
        .perform();

    assertThat(recording.performed).hasSize(2);
    Map<String, Map<String, Object>> scrollById = byId(recording.performed);
    assertThat(actionsOf(scrollById.get("touch-1")).get(0))
        .containsEntry("x", 275)
        .containsEntry("y", 200);
    assertThat(actionsOf(scrollById.get("touch-1")).get(2))
        .containsEntry("x", 315)
        .containsEntry("y", 140);
    assertThat(actionsOf(scrollById.get("touch-2")).get(0))
        .containsEntry("x", 325)
        .containsEntry("y", 200);
    assertThat(actionsOf(scrollById.get("touch-2")).get(2))
        .containsEntry("x", 365)
        .containsEntry("y", 140);

    recording.performed.clear();
    new Actions(recording.driver)
        .rotate(new Point(300, 200), 80, 0.0, Math.PI / 2.0, Duration.ofMillis(250))
        .perform();

    assertThat(recording.performed).hasSize(2);
    List<Map<String, Object>> rotF1 = actionsOf(byId(recording.performed).get("touch-1"));
    // move(0) + down + 6 arc steps (90 deg / 15 deg) + up = 9 ticks
    assertThat(rotF1).hasSize(9);
    long sumMs = 0;
    for (int i = 2; i <= 7; i++) {
      sumMs += (Long) rotF1.get(i).get("duration");
    }
    assertThat(sumMs).isEqualTo(250L);
    assertThat(rotF1.get(0)).containsEntry("x", 380).containsEntry("y", 200);
    assertThat(rotF1.get(7)).containsEntry("x", 300).containsEntry("y", 280);

    recording.performed.clear();
    new Actions(recording.driver)
        .multiFingerTap(new Point(100, 100), new Point(200, 100))
        .multiFingerTap(3, elementWithId("pad"))
        .perform();

    assertThat(recording.performed).hasSize(5);
    assertThat(recording.performed).extracting(m -> m.get("id")).doesNotHaveDuplicates();
    Map<String, Map<String, Object>> tapById = byId(recording.performed);
    assertThat(actionsOf(tapById.get("touch-3"))).hasSize(6);
    assertThat(actionsOf(tapById.get("touch-4"))).hasSize(6);
    assertThat(actionsOf(tapById.get("touch-5"))).hasSize(6);
    assertThat(firstNonPauseIndex(tapById.get("touch-3"))).isEqualTo(3);
    assertThat(firstNonPauseIndex(tapById.get("touch-4"))).isEqualTo(3);
    assertThat(firstNonPauseIndex(tapById.get("touch-5"))).isEqualTo(3);
    assertThat(nonPauseActions(tapById.get("touch-3")).get(0))
        .containsEntry("x", -20)
        .containsEntry("y", 0);
    assertThat(nonPauseActions(tapById.get("touch-4")).get(0))
        .containsEntry("x", 0)
        .containsEntry("y", 0);
    assertThat(nonPauseActions(tapById.get("touch-5")).get(0))
        .containsEntry("x", 20)
        .containsEntry("y", 0);
  }

  @Test
  void validatesInvalidTouchAndMultiTouchArguments() {
    RecordingDriver recording = recordingDriver();
    Actions actions = new Actions(recording.driver);
    Point locus = new Point(100, 100);
    WebElement el = elementWithId("el");

    assertThat(catchThrowable(() -> actions.tap(null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.longPress(el, Duration.ofMillis(-1))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.touchScroll(Integer.MAX_VALUE, 0, 1, 0)))
        .isInstanceOf(ArithmeticException.class);
    assertThat(catchThrowable(() -> actions.zoom(locus, -1, 10, 0.0, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.zoom(locus, 50, 20, 0.0, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            catchThrowable(() -> actions.zoom(locus, 10, 50, Double.NaN, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.pinch(locus, 10, 50, 0.0, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.pinch(locus, 50, -1, 0.0, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            catchThrowable(() ->
                actions.rotate(locus, 50, 0.0, Double.POSITIVE_INFINITY, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.rotate(locus, 50, 0.0, 1e6, Duration.ofMillis(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(actions::multiFingerTap))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.multiFingerTap(new Point[] {null})))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(catchThrowable(() -> actions.multiFingerTap(0, el)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void isolatesPointerEventPropertiesAndPreventsActiveSourceCollisionsAndLostReleases() {
    RecordingDriver recording = recordingDriver();
    PointerInput finger = new PointerInput(Kind.TOUCH, "finger1");
    PointerEventProperties props = PointerInput.eventProperties().setPressure(0.3f);
    Sequence seq =
        new Sequence(finger, 0)
            .addAction(finger.createPointerMove(Duration.ZERO, Origin.viewport(), 1, 2, props))
            .addAction(finger.createPointerDown(MouseButton.TOUCH.asArg(), props));

    Actions actions = new Actions(recording.driver).addSequence(seq);
    // Mutating caller's properties after addSequence must not affect queued actions
    props.setPressure(0.9f);
    actions.perform();

    List<Map<String, Object>> queued = actionsOf(recording.performed.get(0));
    assertThat(queued.get(0).get("pressure")).isEqualTo(0.3f);
    assertThat(queued.get(1).get("pressure")).isEqualTo(0.3f);

    // Selecting an active touch pointer named "touch-1" must make tap() skip "touch-1"
    recording.performed.clear();
    new Actions(recording.driver)
        .setActivePointer(Kind.TOUCH, "touch-1")
        .tap(10, 20)
        .touchDown(elementWithId("a"))
        .touchUp()
        .perform();

    assertThat(byId(recording.performed)).containsOnlyKeys("touch-1", "touch-2");

    // Switching active pointer from touch to mouse between touchDown and touchUp keeps the same
    // finger pressed and released
    recording.performed.clear();
    new Actions(recording.driver)
        .setActivePointer(Kind.TOUCH, "held-finger")
        .touchDown(elementWithId("a"))
        .setActivePointer(Kind.MOUSE, "other-mouse")
        .click(elementWithId("b"))
        .touchUp()
        .perform();

    Map<String, Map<String, Object>> switched = byId(recording.performed);
    assertThat(switched).containsOnlyKeys("held-finger", "other-mouse");
    assertThat(nonPauseActions(switched.get("held-finger")))
        .extracting(a -> a.get("type"))
        .containsExactly("pointerMove", "pointerDown", "pointerUp");

    // Unqueued active touch pointer collides cleanly with addSequence using the same wire ID
    Actions colliding = new Actions(recording.driver).setActivePointer(Kind.TOUCH, "dup-id");
    assertThat(
            catchThrowable(() ->
                colliding.addSequence(new Sequence(new PointerInput(Kind.TOUCH, "dup-id"), 0))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("dup-id");

    // Re-selecting an already queued touch sequence reuses that exact instance (no duplicate ID)
    Actions reused =
        new Actions(recording.driver)
            .addSequence(new Sequence(new PointerInput(Kind.TOUCH, "dup-id"), 0))
            .setActivePointer(Kind.TOUCH, "dup-id");
    recording.performed.clear();
    reused.touchDown(elementWithId("a")).touchUp().perform();
    assertThat(byId(recording.performed)).containsOnlyKeys("dup-id");
    assertThat(nonPauseActions(byId(recording.performed).get("dup-id")))
        .extracting(a -> a.get("type"))
        .containsExactly("pointerMove", "pointerDown", "pointerUp");

    // Held touch pointer remains reserved across build()/perform() until released or cancelled
    Actions held = new Actions(recording.driver).setActivePointer(Kind.TOUCH, "held-across");
    held.touchDown(elementWithId("a")).perform();
    assertThat(
            catchThrowable(() ->
                held.addSequence(new Sequence(new PointerInput(Kind.TOUCH, "held-across"), 0))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("held-across");

    // Calling touchDown on a different active pointer while one is still pressed fails fast
    assertThat(
            catchThrowable(() ->
                held.setActivePointer(Kind.TOUCH, "other-finger").touchDown(elementWithId("b"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("held-across");

    // Idle activeTouchPointer must not lock out "default touch" after release and perform()
    Actions idle = new Actions(recording.driver);
    idle.touchDown(elementWithId("a")).touchUp().perform();
    recording.performed.clear();
    idle.setActivePointer(Kind.TOUCH, "default touch")
        .touchDown(elementWithId("b"))
        .touchUp()
        .perform();
    assertThat(byId(recording.performed)).containsOnlyKeys("default touch");

    Actions idleForAdd = new Actions(recording.driver);
    idleForAdd.touchDown(elementWithId("a")).touchUp().perform();
    recording.performed.clear();
    idleForAdd
        .addSequence(new Sequence(new PointerInput(Kind.TOUCH, "default touch"), 0))
        .perform();
    assertThat(byId(recording.performed)).containsOnlyKeys("default touch");
  }

  @Test
  void preservesLegacyMouseDurationsAndAppiumStyleTouchComposition() {
    RecordingDriver recording = recordingDriver();
    WebElement el = elementWithId("legacy");

    new Actions(recording.driver)
        .moveToElement(el)
        .moveByOffset(5, 6)
        .moveToLocation(10, 20)
        .dragAndDropBy(el, 15, 25)
        .perform();

    assertThat(recording.performed).hasSize(1);
    List<Map<String, Object>> legacy = actionsOf(recording.performed.get(0));
    assertThat(legacy.get(0).get("duration")).isEqualTo(100L);
    assertThat(legacy.get(1).get("duration")).isEqualTo(200L);
    assertThat(legacy.get(2).get("duration")).isEqualTo(250L);
    assertThat(legacy.get(5).get("duration")).isEqualTo(250L);

    recording.performed.clear();
    PointerInput finger1 = new PointerInput(Kind.TOUCH, "finger1");
    PointerInput finger2 = new PointerInput(Kind.TOUCH, "finger2");
    Sequence s1 =
        new Sequence(finger1, 0)
            .addAction(finger1.createPointerMove(Duration.ZERO, Origin.viewport(), 100, 100))
            .addAction(finger1.createPointerDown(MouseButton.LEFT.asArg()))
            .addAction(
                finger1.createPointerMove(Duration.ofMillis(50), Origin.viewport(), 150, 100))
            .addAction(finger1.createPointerUp(MouseButton.LEFT.asArg()));
    Sequence s2 =
        new Sequence(finger2, 0)
            .addAction(finger2.createPointerMove(Duration.ZERO, Origin.viewport(), 200, 100))
            .addAction(finger2.createPointerDown(MouseButton.LEFT.asArg()))
            .addAction(
                finger2.createPointerMove(Duration.ofMillis(50), Origin.viewport(), 250, 100))
            .addAction(finger2.createPointerUp(MouseButton.LEFT.asArg()));

    new Actions(recording.driver, Duration.ofMillis(50)).addSequence(s1).addSequence(s2).perform();

    assertThat(recording.performed).hasSize(2);
    assertThat(byId(recording.performed)).containsOnlyKeys("finger1", "finger2");
  }

  private static RecordingDriver recordingDriver() {
    List<Map<String, Object>> performed = new ArrayList<>();
    WebDriver driver =
        (WebDriver)
            Proxy.newProxyInstance(
                PointerInputTest.class.getClassLoader(),
                new Class<?>[] {WebDriver.class, Interactive.class},
                (proxy, method, args) -> {
                  if ("perform".equals(method.getName())) {
                    @SuppressWarnings("unchecked")
                    Collection<Sequence> sequences = (Collection<Sequence>) args[0];
                    for (Sequence sequence : sequences) {
                      performed.add(sequence.encode());
                    }
                    return null;
                  }
                  throw new UnsupportedOperationException(method.getName());
                });
    return new RecordingDriver(driver, performed);
  }

  private static WebElement elementWithId(String id) {
    RemoteWebElement element = new RemoteWebElement();
    element.setId(id);
    return element;
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> actionsOf(Map<String, Object> sequence) {
    return (List<Map<String, Object>>) sequence.get("actions");
  }

  private static int firstNonPauseIndex(Map<String, Object> sequence) {
    List<Map<String, Object>> actions = actionsOf(sequence);
    for (int i = 0; i < actions.size(); i++) {
      if (!"pause".equals(actions.get(i).get("type"))) {
        return i;
      }
    }
    return -1;
  }

  private static List<Map<String, Object>> nonPauseActions(Map<String, Object> sequence) {
    List<Map<String, Object>> filtered = new ArrayList<>();
    for (Map<String, Object> action : actionsOf(sequence)) {
      if (!"pause".equals(action.get("type"))) {
        filtered.add(action);
      }
    }
    return filtered;
  }

  @SuppressWarnings("unchecked")
  private static String pointerType(Map<String, Object> sequence) {
    return (String) ((Map<String, Object>) sequence.get("parameters")).get("pointerType");
  }

  private static Map<String, Map<String, Object>> byId(List<Map<String, Object>> sequences) {
    Map<String, Map<String, Object>> result = new LinkedHashMap<>();
    for (Map<String, Object> seq : sequences) {
      result.put((String) seq.get("id"), seq);
    }
    return result;
  }

  private static class RecordingDriver {
    final WebDriver driver;
    final List<Map<String, Object>> performed;

    RecordingDriver(WebDriver driver, List<Map<String, Object>> performed) {
      this.driver = driver;
      this.performed = performed;
    }
  }

  private static class ActionSequenceJson {
    List<ActionJson> actions;
  }

  private static class ActionJson {
    Map<String, String> origin;
  }
}
