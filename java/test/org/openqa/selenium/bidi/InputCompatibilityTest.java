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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.bidi.module.Input;
import org.openqa.selenium.interactions.Encodable;
import org.openqa.selenium.interactions.Interaction;
import org.openqa.selenium.interactions.PointerInput;
import org.openqa.selenium.interactions.PointerInput.Kind;
import org.openqa.selenium.interactions.PointerInput.Origin;
import org.openqa.selenium.interactions.PointerInput.PointerEventProperties;
import org.openqa.selenium.interactions.Sequence;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;
import org.openqa.selenium.remote.http.Message;
import org.openqa.selenium.remote.http.TextMessage;
import org.openqa.selenium.remote.http.WebSocket;

@Tag("UnitTests")
public class InputCompatibilityTest {

  private static final Json JSON = new Json();

  @Test
  void forwardsSupportedTouchPropertiesAsIntegersAndRewritesElementOriginWithoutMutatingSequence() {
    AtomicReference<String> sentFrame = new AtomicReference<>();
    Input input = new Input(driverWith(sentFrame));

    PointerInput touch = new PointerInput(Kind.TOUCH, "finger1");
    WebElement element = stubElement("el-42");
    PointerEventProperties props =
        PointerInput.eventProperties()
            .setWidth(12.0f)
            .setHeight(8.0f)
            .setPressure(0.5f)
            .setTangentialPressure(-0.2f)
            .setTwist(90)
            .setAltitudeAngle(0.4f)
            .setAzimuthAngle(1.2f);
    Sequence seq =
        new Sequence(touch, 0)
            .addAction(
                touch.createPointerMove(Duration.ZERO, Origin.fromElement(element), 0, 0, props))
            .addAction(touch.createPointerDown(0, props))
            .addAction(touch.createPointerUp(0));

    input.perform("ctx-1", List.of(seq));

    String raw = sentFrame.get();
    assertThat(raw).isNotNull();
    assertThat(raw).contains("\"width\": 12");
    assertThat(raw).doesNotContain("\"width\": 12.0");
    assertThat(raw).contains("\"height\": 8");
    assertThat(raw).doesNotContain("\"height\": 8.0");
    assertThat(raw).contains("\"sharedId\": \"el-42\"");

    // Original Sequence remains untouched for Classic reuse
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> originalActions =
        (List<Map<String, Object>>) seq.encode().get("actions");
    assertThat(originalActions.get(0).get("width")).isEqualTo(12.0f);
    assertThat(originalActions.get(0).get("origin")).isSameAs(element);
  }

  @Test
  void rejectsPointerCancelInBiDi() {
    AtomicReference<String> sentFrame = new AtomicReference<>();
    Input input = new Input(driverWith(sentFrame));
    PointerInput touch = new PointerInput(Kind.TOUCH, "finger1");
    Sequence seq = new Sequence(touch, 0).addAction(touch.createPointerCancel());

    assertThatThrownBy(() -> input.perform("ctx-1", List.of(seq)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("pointerCancel");
    assertThat(sentFrame.get()).isNull();
  }

  @Test
  void rejectsTiltPropertiesInBiDi() {
    AtomicReference<String> sentFrame = new AtomicReference<>();
    Input input = new Input(driverWith(sentFrame));
    PointerInput pen = new PointerInput(Kind.PEN, "pen1");
    Sequence tiltX =
        new Sequence(pen, 0)
            .addAction(pen.createPointerDown(0, PointerInput.eventProperties().setTiltX(10)));
    Sequence tiltY =
        new Sequence(pen, 0)
            .addAction(
                pen.createPointerMove(
                    Duration.ZERO,
                    Origin.viewport(),
                    0,
                    0,
                    PointerInput.eventProperties().setTiltY(-10)));

    assertThatThrownBy(() -> input.perform("ctx-1", List.of(tiltX)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tiltX/tiltY");
    assertThatThrownBy(() -> input.perform("ctx-1", List.of(tiltY)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tiltX/tiltY");
    assertThat(sentFrame.get()).isNull();
  }

  @Test
  void rejectsFractionalOrOutOfRangeWidthAndHeightInBiDi() {
    AtomicReference<String> sentFrame = new AtomicReference<>();
    Input input = new Input(driverWith(sentFrame));
    PointerInput touch = new PointerInput(Kind.TOUCH, "finger1");

    Sequence fractionalWidth =
        new Sequence(touch, 0)
            .addAction(touch.createPointerDown(0, PointerInput.eventProperties().setWidth(12.5f)));
    Sequence fractionalHeight =
        new Sequence(touch, 0)
            .addAction(touch.createPointerDown(0, PointerInput.eventProperties().setHeight(3.25f)));
    Sequence tooLargeWidth =
        new Sequence(touch, 0)
            .addAction(touch.createPointerDown(0, PointerInput.eventProperties().setWidth(1e20f)));

    assertThatThrownBy(() -> input.perform("ctx-1", List.of(fractionalWidth)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("width");
    assertThatThrownBy(() -> input.perform("ctx-1", List.of(fractionalHeight)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("height");
    assertThatThrownBy(() -> input.perform("ctx-1", List.of(tooLargeWidth)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("width");
    assertThat(sentFrame.get()).isNull();
  }

  @Test
  void handlesBigDecimalAndBigIntegerJsUintBoundariesInBiDi() {
    AtomicReference<String> sentFrame = new AtomicReference<>();
    Input input = new Input(driverWith(sentFrame));
    PointerInput touch = new PointerInput(Kind.TOUCH, "finger1");

    // Valid integer-valued BigDecimal and BigInteger normalize to JSON integers
    Sequence validDecimals =
        new Sequence(touch, 0)
            .addAction(new RawWidthAction(touch, new BigDecimal("12.00")))
            .addAction(new RawWidthAction(touch, new BigDecimal("-0.0")))
            .addAction(new RawWidthAction(touch, new BigDecimal("0E+100000000")))
            .addAction(new RawWidthAction(touch, BigInteger.valueOf(42)));
    input.perform("ctx-1", List.of(validDecimals));
    assertThat(sentFrame.get())
        .contains("\"width\": 12")
        .contains("\"width\": 0")
        .contains("\"width\": 42");

    // Fractional BigDecimal and overflowing BigInteger are rejected
    sentFrame.set(null);
    Sequence fractional =
        new Sequence(touch, 0)
            .addAction(new RawWidthAction(touch, new BigDecimal("9007199254740991.4")));
    Sequence overflowBigInt =
        new Sequence(touch, 0)
            .addAction(new RawWidthAction(touch, new BigInteger("9007199254740992")));

    assertThatThrownBy(() -> input.perform("ctx-1", List.of(fractional)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("width");
    assertThatThrownBy(() -> input.perform("ctx-1", List.of(overflowBigInt)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("width");
    assertThat(sentFrame.get()).isNull();
  }

  private static final class RawWidthAction extends Interaction implements Encodable {
    private final Number width;

    RawWidthAction(PointerInput source, Number width) {
      super(source);
      this.width = width;
    }

    @Override
    public Map<String, Object> encode() {
      return Map.of("type", "pointerDown", "button", 0, "width", width);
    }
  }

  @Test
  void rejectsPointerUpExtraPropertiesInBiDi() {
    AtomicReference<String> sentFrame = new AtomicReference<>();
    Input input = new Input(driverWith(sentFrame));
    PointerInput touch = new PointerInput(Kind.TOUCH, "finger1");
    Sequence seq =
        new Sequence(touch, 0)
            .addAction(touch.createPointerUp(0, PointerInput.eventProperties().setPressure(0.5f)));

    assertThatThrownBy(() -> input.perform("ctx-1", List.of(seq)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("pointerUp");
    assertThat(sentFrame.get()).isNull();
  }

  private static WebDriver driverWith(AtomicReference<String> sentFrame) {
    WebSocket.Listener[] holder = new WebSocket.Listener[1];
    WebSocket socket =
        new WebSocket() {
          @Override
          public WebSocket send(Message message) {
            String text = ((TextMessage) message).text();
            sentFrame.set(text);
            Map<String, Object> frame = JSON.toType(text, Json.MAP_TYPE);
            long id = ((Number) frame.get("id")).longValue();
            holder[0].onText("{\"type\": \"success\", \"id\": " + id + ", \"result\": {}}");
            return this;
          }

          @Override
          public void close() {}
        };
    Connection connection =
        new Connection(
            new HttpClient() {
              @Override
              public WebSocket openSocket(HttpRequest request, WebSocket.Listener listener) {
                holder[0] = listener;
                return socket;
              }

              @Override
              public HttpResponse execute(HttpRequest request) {
                throw new UnsupportedOperationException("execute");
              }
            },
            "ws://localhost:4444/session/1/se/bidi");
    BiDi bidi = new BiDi(connection, Duration.ofSeconds(5));
    return (WebDriver)
        Proxy.newProxyInstance(
            InputCompatibilityTest.class.getClassLoader(),
            new Class<?>[] {WebDriver.class, HasBiDi.class},
            (proxy, method, args) -> {
              if ("getBiDi".equals(method.getName())) {
                return bidi;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  private static WebElement stubElement(String id) {
    return (WebElement)
        Proxy.newProxyInstance(
            InputCompatibilityTest.class.getClassLoader(),
            new Class<?>[] {StubIdentifiableElement.class},
            (proxy, method, args) -> {
              if ("getId".equals(method.getName())) {
                return id;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  public interface StubIdentifiableElement extends WebElement {
    String getId();
  }
}
