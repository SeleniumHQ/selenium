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

package org.openqa.selenium.remote.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTests")
class RedactionTest {

  @Test
  void hidesCredentialAndCookieHeaders() {
    List<Map.Entry<String, String>> headers =
        Redaction.headers(
            List.of(
                Map.entry("Authorization", "Bearer abc"),
                Map.entry("proxy-authorization", "Basic xyz"),
                Map.entry("Cookie", "sid=1"),
                Map.entry("Set-Cookie", "sid=2"),
                Map.entry("Accept", "text/html")));

    assertThat(headers)
        .containsExactly(
            Map.entry("Authorization", Redaction.HIDDEN),
            Map.entry("proxy-authorization", Redaction.HIDDEN),
            Map.entry("Cookie", Redaction.HIDDEN),
            Map.entry("Set-Cookie", Redaction.HIDDEN),
            Map.entry("Accept", "text/html"));
  }

  @Test
  void removesUserInfoFromUrls() {
    assertThat(Redaction.url("https://user:secret@example.com/path?q=1"))
        .isEqualTo("https://example.com/path?q=1");
    assertThat(Redaction.url("https://example.com/")).isEqualTo("https://example.com/");
    assertThat(Redaction.url("not a url")).isEqualTo("not a url");
  }

  @Test
  void hidesCookieValuesAndUserInfoInStepArguments() {
    Map<String, Object> params =
        Redaction.params(
            Map.of(
                "cookie",
                Map.of("name", "sid", "value", "s3cr3t"),
                "url",
                "https://user:pw@example.com/"));

    assertThat(params)
        .containsEntry("cookie", Map.of("name", "sid", "value", Redaction.HIDDEN))
        .containsEntry("url", "https://example.com/");
  }

  @Test
  void keepsTypedTextAsItIs() {
    Map<String, Object> params = Redaction.params(Map.of("text", "hunter2"));

    assertThat(params).containsEntry("text", "hunter2");
  }
}
