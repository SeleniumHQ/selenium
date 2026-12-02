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

package org.openqa.selenium.bidi.protocol.emulation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTests")
class SetTextLayoutModeOverrideParametersTest {

  @Test
  void setsTheModeAsItsWireValue() {
    Map<String, Object> map =
        new SetTextLayoutModeOverrideParameters(TextLayoutMode.MOBILE).toMap();

    assertThat(map).containsEntry("textLayoutMode", "mobile");
  }

  // textLayoutMode is required and nullable: null clears the override, so it must be sent as an
  // explicit null rather than omitted.
  @Test
  void clearingSendsAnExplicitNull() {
    Map<String, Object> map = new SetTextLayoutModeOverrideParameters(null).toMap();

    assertThat(map).containsKey("textLayoutMode");
    assertThat(map.get("textLayoutMode")).isNull();
  }

  @Test
  void scopesAreOmittedUntilSet() {
    Map<String, Object> map =
        new SetTextLayoutModeOverrideParameters(TextLayoutMode.MOBILE).toMap();

    assertThat(map).doesNotContainKey("contexts");
    assertThat(map).doesNotContainKey("userContexts");
  }

  @Test
  void contextsAreSentWhenSet() {
    Map<String, Object> map =
        new SetTextLayoutModeOverrideParameters(TextLayoutMode.MOBILE)
            .setContexts(List.of("ctx-1"))
            .toMap();

    assertThat(map).containsEntry("contexts", List.of("ctx-1"));
  }
}
