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

package org.openqa.selenium.bidi.protocol.script;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.bidi.ConverterFunctions;
import org.openqa.selenium.bidi.protocol.bluetooth.CharacteristicEventGeneratedParameters;
import org.openqa.selenium.bidi.protocol.browser.GetClientWindowsResult;
import org.openqa.selenium.bidi.protocol.browsingcontext.Info;
import org.openqa.selenium.bidi.protocol.session.SubscribeParameters;

@Tag("UnitTests")
class NullListElementTest {

  private static final String INFO =
      "\"clientWindow\": \"w\", \"context\": \"c\", \"originalOpener\": null, \"url\": \"u\","
          + " \"userContext\": \"default\"";

  @Test
  void rejectsANullRecord() {
    assertRejected("{\"clientWindows\": [null]}", GetClientWindowsResult.class, "clientWindows");
  }

  @Test
  void rejectsANullUnionInAnOptionalList() {
    assertRejected(
        "{\"type\": \"array\", \"value\": [{\"type\": \"null\"}, null]}",
        RemoteValue.class,
        "value");
  }

  @Test
  void rejectsANullAliasedString() {
    assertRejected(
        "{\"realm\": \"r\", \"origin\": \"o\", \"type\": \"dedicated-worker\", \"owners\": [null]}",
        RealmInfo.class,
        "owners");
  }

  @Test
  void rejectsANullInteger() {
    assertRejected(
        "{\"context\": \"c\", \"address\": \"a\", \"serviceUuid\": \"s\","
            + " \"characteristicUuid\": \"u\", \"type\": \"read\", \"data\": [1, null]}",
        CharacteristicEventGeneratedParameters.class,
        "data");
  }

  @Test
  void rejectsANullElementOfANullableList() {
    assertRejected("{" + INFO + ", \"children\": [null]}", Info.class, "children");
    assertThatCode(
            () -> ConverterFunctions.JSON.toType("{" + INFO + ", \"children\": null}", Info.class))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsSendingANullElement() {
    SubscribeParameters params = new SubscribeParameters(Arrays.asList("log.entryAdded", null));

    assertThatThrownBy(params::toMap).hasMessageContaining("events element must not be null");
  }

  private static void assertRejected(String json, Class<?> type, String field) {
    assertThatThrownBy(() -> ConverterFunctions.JSON.toType(json, type))
        .hasStackTraceContaining(field + " element must not be null");
  }
}
