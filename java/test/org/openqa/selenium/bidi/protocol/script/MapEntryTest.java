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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.bidi.BiDiException;
import org.openqa.selenium.bidi.ConverterFunctions;

@Tag("UnitTests")
class MapEntryTest {

  private static final LocalValue VALUE = new StringValue("string", "v");

  @Test
  void acceptsAKeyAndValuePair() {
    assertThatCode(
            () -> new MapLocalValue("map", List.of(List.of("key", VALUE), List.of(VALUE, VALUE))))
        .doesNotThrowAnyException();
    assertThatCode(() -> new ObjectLocalValue("object", List.of(List.of("key", VALUE))))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsSendingAnEntryThatIsNotAPair() {
    for (List<Object> entry :
        List.of(List.<Object>of(), List.<Object>of("key"), List.<Object>of("key", VALUE, VALUE))) {
      assertThatThrownBy(() -> new MapLocalValue("map", List.of(entry)))
          .isInstanceOf(BiDiException.class)
          .hasMessageContaining("value entries must have 2 items");
    }
  }

  @Test
  void rejectsSendingTheWrongTypeInEitherPosition() {
    assertThatThrownBy(() -> new MapLocalValue("map", List.of(List.of(1, VALUE))))
        .isInstanceOf(BiDiException.class)
        .hasMessageContaining("value entry item 0");
    // A string is allowed as a key but not as a value.
    assertThatThrownBy(() -> new ObjectLocalValue("object", List.of(List.of("key", "bare"))))
        .isInstanceOf(BiDiException.class)
        .hasMessageContaining("value entry item 1");
  }

  @Test
  void rejectsSerializingAnEntryMutatedAfterConstruction() {
    List<Object> entry = new ArrayList<>(List.of("key", VALUE));
    MapLocalValue map = new MapLocalValue("map", List.of(entry));
    ObjectLocalValue object = new ObjectLocalValue("object", List.of(entry));

    entry.remove(1);

    assertThatThrownBy(map::toMap).hasMessageContaining("value entries must have 2 items");
    assertThatThrownBy(object::toMap).hasMessageContaining("value entries must have 2 items");
  }

  @Test
  void acceptsAMapThatIsAValueObject() {
    for (Map<String, Object> value :
        List.of(Map.<String, Object>of("type", "null"), Map.<String, Object>of("sharedId", "s"))) {
      assertThatCode(() -> new MapLocalValue("map", List.of(List.of(value, value))).toMap())
          .doesNotThrowAnyException();
    }
  }

  @Test
  void rejectsAMapThatIsNotAValueObject() {
    for (Map<String, Object> bad :
        List.of(Map.<String, Object>of(), Map.<String, Object>of("type", "string"))) {
      assertThatThrownBy(() -> new MapLocalValue("map", List.of(List.of("key", bad))))
          .isInstanceOf(BiDiException.class)
          .hasMessageContaining("value entry item 1");
      assertThatThrownBy(() -> new MapLocalValue("map", List.of(List.of(bad, VALUE))))
          .isInstanceOf(BiDiException.class)
          .hasMessageContaining("value entry item 0");
    }
    assertThatThrownBy(() -> read("{\"type\": \"map\", \"value\": [[\"k\", {}]]}"))
        .hasStackTraceContaining("value entry item 1");
  }

  @Test
  void acceptsReceivedPairs() {
    RemoteValue value = read("{\"type\": \"map\", \"value\": [[\"k\", {\"type\": \"null\"}]]}");

    assertThat(((MapRemoteValue) value).getValue()).get().asList().hasSize(1);
  }

  @Test
  void rejectsReceivedEntriesThatAreNotPairs() {
    assertThatThrownBy(() -> read("{\"type\": \"map\", \"value\": [[\"k\"]]}"))
        .hasStackTraceContaining("value entries must have 2 items");
    assertThatThrownBy(() -> read("{\"type\": \"object\", \"value\": [[\"k\", \"bare\"]]}"))
        .hasStackTraceContaining("value entry item 1");
  }

  private static RemoteValue read(String json) {
    return ConverterFunctions.JSON.toType(json, RemoteValue.class);
  }
}
