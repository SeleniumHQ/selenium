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

package org.openqa.selenium.network;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTests")
class UrlPatternTest {

  @Test
  void patternStringIsKeptVerbatim() {
    UrlPattern pattern = UrlPattern.of("https://example.com/orders?id=1");

    assertThat(pattern.getPattern()).hasValue("https://example.com/orders?id=1");
    assertThat(pattern.getHostname()).isEmpty();
  }

  @Test
  void uriIsPassedOnAsAPatternString() {
    UrlPattern pattern = UrlPattern.of(URI.create("https://example.com/orders"));

    assertThat(pattern.getPattern()).hasValue("https://example.com/orders");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://example.com",
        "http://[::1]:8080/",
        "http://[::ffff:127.0.0.1]/",
        "https://user:secret@example.com:65535/",
        "https://example.com:/",
        "https://example.com/a:99999?b=c:99999",
        "file:///tmp/page.html",
        "data:text/plain,hello",
        "https://example.com/a path"
      })
  void absoluteUrlsAreAccepted(String pattern) {
    assertThatNoException().isThrownBy(() -> UrlPattern.of(pattern));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "example.com", "/orders", "//example.com/", "https:", "https://?a=b"})
  void patternStringsThatAreNotAbsoluteUrlsAreRejected(String pattern) {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.of(pattern));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://example.com:99999/",
        "https://example.com:port/",
        "https://user:secret@example.com:99999",
        "http://[::1]:99999/",
        "http://[::1",
        "http://[::1]a/",
        "http://[example.com]/",
        "https://exa mple.com/",
        "https://user@a<b.com/",
        "file://localhost:80/"
      })
  void patternStringsWithAnInvalidHostOrPortAreRejected(String pattern) {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.of(pattern));
  }

  @ParameterizedTest
  @ValueSource(strings = {"*", "(", ")", "{", "}"})
  void reservedCharactersAreRejectedUnlessEscaped(String reserved) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UrlPattern.of("https://example.com/" + reserved))
        .withMessageContaining("\\" + reserved);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UrlPattern.builder().pathname("/" + reserved));

    String escaped = "https://example.com/\\" + reserved;
    assertThat(UrlPattern.of(escaped).getPattern()).hasValue(escaped);
  }

  @Test
  void anEscapedBackslashDoesNotEscapeTheNextCharacter() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UrlPattern.of("https://example.com/\\\\*"));
  }

  @Test
  void componentsAreKeptVerbatim() {
    UrlPattern pattern =
        UrlPattern.builder()
            .protocol("https")
            .hostname("example.com")
            .port("8443")
            .pathname("/orders")
            .search("id=1")
            .build();

    assertThat(pattern.getPattern()).isEmpty();
    assertThat(pattern.getProtocol()).hasValue("https");
    assertThat(pattern.getHostname()).hasValue("example.com");
    assertThat(pattern.getPort()).hasValue("8443");
    assertThat(pattern.getPathname()).hasValue("/orders");
    assertThat(pattern.getSearch()).hasValue("id=1");
  }

  @Test
  void unsetComponentsAreEmpty() {
    UrlPattern pattern = UrlPattern.builder().hostname("example.com").build();

    assertThat(pattern.getProtocol()).isEmpty();
    assertThat(pattern.getPort()).isEmpty();
    assertThat(pattern.getPathname()).isEmpty();
    assertThat(pattern.getSearch()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "https:", "ht tp", "1https", "+http"})
  void invalidProtocolsAreRejected(String protocol) {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().protocol(protocol));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "example.com/orders",
        "example.com:80",
        "a?b",
        "a#b",
        "[::1",
        "::1]",
        "[::1]a",
        "[example.com]",
        "[1::2::3]",
        "[127.0.0.1]",
        "exa mple.com",
        "a<b",
        "a>b",
        "a^b",
        "a|b"
      })
  void invalidHostnamesAreRejected(String hostname) {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().hostname(hostname));
  }

  @Test
  void ipv6HostnamesAreAccepted() {
    assertThat(UrlPattern.builder().hostname("[::1]").build().getHostname()).hasValue("[::1]");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "http", "-1", "65536", "99999999999"})
  void invalidPortsAreRejected(String port) {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().port(port));
  }

  @Test
  void portCanBeANumber() {
    assertThat(UrlPattern.builder().port(8443).build().getPort()).hasValue("8443");
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().port(-1));
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().port(65536));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://example.com/[abc].js",
        "https://example.com/file?.js",
        "https://example.com/orders?ids[]=1",
        "data:application/json,[1]",
        "https://user:secret@example.com/file?"
      })
  void patternStringsThatLookLikeWildcardsAreLogged(String pattern) {
    assertThat(hintsFrom(() -> UrlPattern.of(pattern)))
        .singleElement()
        .asString()
        .contains("no wildcards")
        .doesNotContain("secret");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://example.com/orders",
        "https://example.com/orders?id=1",
        "https://example.com/\\[abc\\].js",
        "http://[::1]:8080/"
      })
  void ordinaryPatternStringsAreNotLogged(String pattern) {
    assertThat(hintsFrom(() -> UrlPattern.of(pattern))).isEmpty();
  }

  @Test
  void hintDoesNotContainThePattern() {
    String value = "/[abc]\ninjected?token=secret";

    assertThat(hintsFrom(() -> UrlPattern.of("https://example.com" + value)))
        .singleElement()
        .asString()
        .doesNotContain("secret", "injected", "\n");
    assertThat(hintsFrom(() -> UrlPattern.builder().pathname("/[abc]\nsecret")))
        .singleElement()
        .asString()
        .doesNotContain("secret", "\n");
  }

  @Test
  void pathnamesThatLookLikeWildcardsAreLogged() {
    assertThat(hintsFrom(() -> UrlPattern.builder().pathname("/[abc].js"))).hasSize(1);
    assertThat(hintsFrom(() -> UrlPattern.builder().pathname("/abc.js"))).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"/orders?id=1", "/orders#top"})
  void invalidPathnamesAreRejected(String pathname) {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().pathname(pathname));
  }

  @Test
  void searchWithAFragmentIsRejected() {
    assertThatIllegalArgumentException().isThrownBy(() -> UrlPattern.builder().search("id=1#top"));
  }

  @Test
  void emptyPathnameAndSearchAreAccepted() {
    UrlPattern pattern = UrlPattern.builder().pathname("").search("").build();

    assertThat(pattern.getPathname()).hasValue("");
    assertThat(pattern.getSearch()).hasValue("");
  }

  @Test
  void hostnameAndPortAreRejectedForFileUrls() {
    UrlPattern.Builder hostname = UrlPattern.builder().protocol("FILE").hostname("example.com");
    UrlPattern.Builder port = UrlPattern.builder().protocol("file").port(80);

    assertThatIllegalArgumentException().isThrownBy(hostname::build);
    assertThatIllegalArgumentException().isThrownBy(port::build);
  }

  private static List<String> hintsFrom(Runnable action) {
    List<String> messages = new ArrayList<>();
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getLevel().equals(Level.INFO)) {
              messages.add(record.getMessage());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger logger = Logger.getLogger(UrlPattern.class.getName());
    logger.addHandler(handler);
    try {
      action.run();
    } finally {
      logger.removeHandler(handler);
    }
    return messages;
  }
}
