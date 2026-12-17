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

package org.openqa.selenium.bidi.protocol.browsingcontext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.bidi.BiDiException;
import org.openqa.selenium.bidi.ConverterFunctions;

@Tag("UnitTests")
class PrintParametersTest {

  private static final String REJECTED = "pageRanges element must be one of its declared types";

  @Test
  void sendsPageNumbersAndRanges() {
    // Any Java integer type is an integer on the wire, and so is a whole double.
    List<Object> ranges = List.of(1, 2L, 5.0, 0, 9007199254740991L, "7-9");

    assertThat(new PrintParameters("ctx").setPageRanges(ranges).toMap())
        .containsEntry("pageRanges", ranges);
    assertThat(new PrintParameters("ctx").setPageRanges(List.of()).toMap())
        .containsEntry("pageRanges", List.of());
  }

  @Test
  void rejectsSendingAnElementOfAnUndeclaredType() {
    for (Object bad : Arrays.asList(true, 1.5, Double.NaN, List.of(1), Map.of("a", 1), null)) {
      PrintParameters params = new PrintParameters("ctx").setPageRanges(Arrays.asList(1, bad));

      assertThatThrownBy(params::toMap)
          .isInstanceOf(BiDiException.class)
          .hasMessageContaining(REJECTED)
          .hasMessageContaining("got: " + bad);
    }
  }

  @Test
  void rejectsSendingAPageNumberOutsideTheDeclaredRange() {
    for (Object bad : List.<Object>of(-1, -1L, 9007199254740992L, Double.POSITIVE_INFINITY)) {
      PrintParameters params = new PrintParameters("ctx").setPageRanges(List.of(bad));

      assertThatThrownBy(params::toMap)
          .isInstanceOf(BiDiException.class)
          .hasMessageContaining(REJECTED);
    }
  }

  @Test
  void rejectsSendingAFractionThatRoundsToAWholeDouble() {
    for (String bad : List.of("9007199254740991.1", "1.00000000000000000001", "1e-400")) {
      PrintParameters params =
          new PrintParameters("ctx").setPageRanges(List.of(new BigDecimal(bad)));

      assertThatThrownBy(params::toMap)
          .isInstanceOf(BiDiException.class)
          .hasMessageContaining(REJECTED);
    }
    List<Object> whole = List.of(new BigDecimal("5.00"), new BigDecimal("1e2"));
    assertThat(new PrintParameters("ctx").setPageRanges(whole).toMap())
        .containsEntry("pageRanges", whole);
  }

  @Test
  void rejectsSendingAListMutatedAfterItWasSet() {
    List<Object> ranges = new ArrayList<>(List.of(1));
    PrintParameters params = new PrintParameters("ctx").setPageRanges(ranges);

    ranges.add(true);

    assertThatThrownBy(params::toMap).hasMessageContaining(REJECTED);
  }

  @Test
  void decodesPageNumbersAndRanges() {
    assertThat(read("[1, 5.0, \"7-9\"]").getPageRanges()).get().asList().hasSize(3);
  }

  @Test
  void rejectsDecodingAnInvalidElement() {
    for (String bad : List.of("true", "1.5", "-1", "9007199254740992", "[1]", "{}", "null")) {
      assertThatThrownBy(() -> read("[1, " + bad + "]")).hasStackTraceContaining(REJECTED);
    }
  }

  private static PrintParameters read(String pageRanges) {
    return ConverterFunctions.JSON.toType(
        "{\"context\": \"ctx\", \"pageRanges\": " + pageRanges + "}", PrintParameters.class);
  }
}
