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

import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.bidi.protocol.errors.BiDiErrors;
import org.openqa.selenium.remote.ErrorCodec;

@Tag("UnitTests")
class BiDiErrorsTest {

  private static final String GENERATED_PACKAGE = BiDiErrors.class.getPackage().getName();

  @Test
  void reusesTheSameClassicExceptionAsWebDriverClassicForASharedCode() {
    ErrorCodec classic = ErrorCodec.createDefault();

    for (String code : BiDiErrors.codes()) {
      WebDriverException bidi = BiDiErrors.fromCode(code, "m");
      if (bidi == null || bidi.getClass().getPackage().getName().equals(GENERATED_PACKAGE)) {
        continue;
      }
      WebDriverException expected =
          classic.decode(Map.of("value", Map.of("error", code, "message", "m")));
      assertThat(bidi).as(code).isExactlyInstanceOf(expected.getClass());
    }
  }

  @Test
  void typesEverySpecCodeExceptUnknownError() {
    assertThat(BiDiErrors.codes()).contains("no such frame", "no such intercept", "unknown error");

    for (String code : BiDiErrors.codes()) {
      if (code.equals("unknown error")) {
        assertThat(BiDiErrors.fromCode(code, "m")).as(code).isNull();
      } else {
        assertThat(BiDiErrors.fromCode(code, "m")).as(code).isNotNull();
      }
    }
  }

  @Test
  void leavesACodeOutsideTheSpecUntyped() {
    assertThat(BiDiErrors.fromCode("no such cookie", "m")).isNull();
    assertThat(BiDiErrors.fromCode("moz:something new", "m")).isNull();
  }
}
