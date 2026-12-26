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

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.openqa.selenium.Beta;
import org.openqa.selenium.internal.Require;

/**
 * Narrows which URLs a network handler is consulted for.
 *
 * <p>A pattern is either an absolute URL, or a set of URL components in which a component left out
 * matches any value. The browser does the matching; Selenium only rejects what the browser would
 * refuse.
 *
 * <p>Patterns have no wildcards. The characters {@code * ( ) { }} are reserved, and match literally
 * when escaped with a backslash. Anything a pattern cannot express can be checked inside the
 * handler. A pattern that looks like it has other wildcards, such as {@code ?} or {@code [abc]}, is
 * used as it is, and a hint is logged.
 */
@Beta
public final class UrlPattern {

  private static final Logger LOG = Logger.getLogger(UrlPattern.class.getName());

  private static final String RESERVED = "*(){}";
  private static final Pattern SCHEME = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*):");
  private static final Pattern SPECIAL_SCHEME_WITHOUT_HOST =
      Pattern.compile("^(https?|wss?|ftp):[/\\\\]*([?#].*)?$", Pattern.CASE_INSENSITIVE);
  // The host and the port of a URL, after any user name and password
  private static final Pattern AUTHORITY =
      Pattern.compile(
          "^[^:]+://(?:[^/?#\\\\]*@)?(\\[[^]/?#\\\\]*]?[^:/?#\\\\]*|[^:/?#\\\\]*)(?::([^/?#\\\\]*))?");
  private static final Pattern ESCAPED = Pattern.compile("\\\\.", Pattern.DOTALL);
  private static final Pattern NOT_HOST = Pattern.compile("[ <>^|]");
  private static final Pattern IPV6 = Pattern.compile("\\[[0-9a-fA-F:.]+]");
  private static final Pattern NOT_PORT = Pattern.compile("[^0-9]");
  private static final int MAX_PORT = 65535;

  private final @Nullable String pattern;
  private final @Nullable String protocol;
  private final @Nullable String hostname;
  private final @Nullable String port;
  private final @Nullable String pathname;
  private final @Nullable String search;

  private UrlPattern(String pattern) {
    this.pattern = pattern;
    this.protocol = null;
    this.hostname = null;
    this.port = null;
    this.pathname = null;
    this.search = null;
  }

  private UrlPattern(Builder builder) {
    this.pattern = null;
    this.protocol = builder.protocol;
    this.hostname = builder.hostname;
    this.port = builder.port;
    this.pathname = builder.pathname;
    this.search = builder.search;
  }

  /**
   * Matches one URL, given as an absolute URL string.
   *
   * @param pattern the pattern string, passed to the browser as given
   * @return the pattern
   * @throws IllegalArgumentException if the pattern is not an absolute URL, has an invalid port or
   *     IPv6 address, or has an unescaped reserved character
   */
  public static UrlPattern of(String pattern) {
    Require.nonNull("URL pattern", pattern);
    String url = unescape("URL pattern", pattern);
    if (!SCHEME.matcher(url).find() || SPECIAL_SCHEME_WITHOUT_HOST.matcher(url).matches()) {
      throw new IllegalArgumentException(
          "URL pattern must be an absolute URL; use UrlPattern.builder() to match by component: "
              + pattern);
    }
    // The browser ignores spaces at the end of a URL
    Matcher authority = AUTHORITY.matcher(url.trim());
    if (authority.find()) {
      rejectIfFound("URL pattern host", pattern, NOT_HOST.matcher(authority.group(1)));
      rejectInvalidIpv6("URL pattern", pattern, authority.group(1));
      String port = authority.group(2);
      if (port != null && !port.isEmpty()) {
        if (isFile(url.substring(0, url.indexOf(':')))) {
          throw new IllegalArgumentException("A file URL pattern cannot have a port: " + pattern);
        }
        rejectInvalidPort("URL pattern port", pattern, port);
      }
    }
    hintIfUrlLooksLikeGlob(pattern);
    return new UrlPattern(pattern);
  }

  /**
   * Matches one URL, passed to the browser as its string form.
   *
   * @param uri the absolute URI to match
   * @return the pattern
   * @throws IllegalArgumentException if the URI is not absolute, or has a reserved character
   */
  public static UrlPattern of(URI uri) {
    return of(Require.nonNull("URI", uri).toString());
  }

  /**
   * Matches URLs by component.
   *
   * @return a builder with no components set, which matches every URL
   */
  public static Builder builder() {
    return new Builder();
  }

  public Optional<String> getPattern() {
    return Optional.ofNullable(pattern);
  }

  public Optional<String> getProtocol() {
    return Optional.ofNullable(protocol);
  }

  public Optional<String> getHostname() {
    return Optional.ofNullable(hostname);
  }

  public Optional<String> getPort() {
    return Optional.ofNullable(port);
  }

  public Optional<String> getPathname() {
    return Optional.ofNullable(pathname);
  }

  public Optional<String> getSearch() {
    return Optional.ofNullable(search);
  }

  @Override
  public String toString() {
    if (pattern != null) {
      return "UrlPattern{pattern=" + pattern + "}";
    }
    return String.format(
        "UrlPattern{protocol=%s, hostname=%s, port=%s, pathname=%s, search=%s}",
        protocol, hostname, port, pathname, search);
  }

  private static String unescape(String name, String value) {
    StringBuilder unescaped = new StringBuilder(value.length());
    boolean escaped = false;
    for (char c : value.toCharArray()) {
      if (!escaped && c == '\\') {
        escaped = true;
        continue;
      }
      if (!escaped && RESERVED.indexOf(c) >= 0) {
        throw new IllegalArgumentException(
            String.format(
                "%s has the reserved character '%s'. Patterns have no wildcards: leave a component"
                    + " out to match any value, match inside the handler, or write \\%s to match it"
                    + " literally: %s",
                name, c, c, value));
      }
      unescaped.append(c);
      escaped = false;
    }
    return unescaped.toString();
  }

  private static void hintIfUrlLooksLikeGlob(String pattern) {
    String url = maskEscaped(pattern);
    Matcher authority = AUTHORITY.matcher(url);
    // The host is left out, as the brackets of an IPv6 address are not a wildcard
    String afterHost = authority.find() ? url.substring(authority.end()) : url;
    String[] pathAndQuery = afterHost.split("\\?", 2);
    boolean oddQuery = pathAndQuery.length == 2 && pathAndQuery[1].indexOf('=') < 0;
    if (afterHost.indexOf('[') >= 0 || oddQuery) {
      logGlobHint();
    }
  }

  // The pattern is left out, as it can contain secrets
  private static void logGlobHint() {
    LOG.info(
        "A URL pattern looks like it has wildcards ('?' or '[...]'), but URL patterns have no"
            + " wildcards; it is matched as written. Escape these characters with a backslash to"
            + " avoid this message.");
  }

  // Escaping a character says that it is meant literally
  private static String maskEscaped(String value) {
    return ESCAPED.matcher(value).replaceAll("_");
  }

  private static boolean isFile(String protocol) {
    return "file".equals(protocol.toLowerCase(Locale.ROOT));
  }

  private static void rejectInvalidIpv6(String name, String value, String host) {
    if (host.indexOf('[') < 0 && host.indexOf(']') < 0) {
      return;
    }
    try {
      if (IPV6.matcher(host).matches()) {
        // An address in brackets is only parsed, never looked up
        InetAddress.getByName(host);
        return;
      }
    } catch (UnknownHostException e) {
      // Rejected below
    }
    throw new IllegalArgumentException(name + " has an invalid IPv6 address: " + value);
  }

  private static void rejectInvalidPort(String name, String value, String port) {
    rejectIfFound(name, value, NOT_PORT.matcher(port));
    String digits = port.replaceFirst("^0+(?=.)", "");
    if (digits.length() > 5 || Integer.parseInt(digits) > MAX_PORT) {
      throw new IllegalArgumentException(name + " must be at most " + MAX_PORT + ": " + value);
    }
  }

  private static void rejectIfFound(String name, String value, Matcher invalid) {
    if (invalid.find()) {
      throw new IllegalArgumentException(
          String.format("%s cannot contain '%s': %s", name, invalid.group(), value));
    }
  }

  /** Builds a pattern from URL components. Each value is passed to the browser as given. */
  public static final class Builder {

    private static final Pattern NOT_PROTOCOL = Pattern.compile("[^a-zA-Z0-9+.-]");
    private static final Pattern STARTS_WITH_LETTER = Pattern.compile("^[a-zA-Z]");
    private static final Pattern NOT_HOSTNAME = Pattern.compile("[/?#]");
    private static final Pattern NOT_PATHNAME = Pattern.compile("[?#]");
    private static final Pattern NOT_SEARCH = Pattern.compile("#");

    private @Nullable String protocol;
    private @Nullable String hostname;
    private @Nullable String port;
    private @Nullable String pathname;
    private @Nullable String search;

    private Builder() {}

    /**
     * @param protocol the URL scheme without its colon, such as {@code https}
     * @return this builder
     */
    public Builder protocol(String protocol) {
      String unescaped = unescape("Protocol", Require.nonEmpty("Protocol", protocol));
      rejectIfFound("Protocol", protocol, NOT_PROTOCOL.matcher(unescaped));
      if (!STARTS_WITH_LETTER.matcher(unescaped).find()) {
        throw new IllegalArgumentException("Protocol must start with a letter: " + protocol);
      }
      this.protocol = protocol;
      return this;
    }

    /**
     * @param hostname the whole host name, without a port
     * @return this builder
     */
    public Builder hostname(String hostname) {
      String unescaped = unescape("Hostname", Require.nonEmpty("Hostname", hostname));
      rejectIfFound("Hostname", hostname, NOT_HOSTNAME.matcher(unescaped));
      rejectIfFound("Hostname", hostname, NOT_HOST.matcher(unescaped));
      rejectInvalidIpv6("Hostname", hostname, unescaped);
      // Only an IPv6 address has colons, and always in brackets
      if (!unescaped.startsWith("[") && unescaped.indexOf(':') >= 0) {
        throw new IllegalArgumentException("Hostname cannot contain ':': " + hostname);
      }
      this.hostname = hostname;
      return this;
    }

    /**
     * @param port the port number
     * @return this builder
     */
    public Builder port(String port) {
      String unescaped = unescape("Port", Require.nonEmpty("Port", port));
      rejectInvalidPort("Port", port, unescaped);
      this.port = port;
      return this;
    }

    /**
     * @param port the port number
     * @return this builder
     */
    public Builder port(int port) {
      return port(String.valueOf(port));
    }

    /**
     * @param pathname the whole path
     * @return this builder
     */
    public Builder pathname(String pathname) {
      String unescaped = unescape("Pathname", Require.nonNull("Pathname", pathname));
      rejectIfFound("Pathname", pathname, NOT_PATHNAME.matcher(unescaped));
      if (maskEscaped(pathname).indexOf('[') >= 0) {
        logGlobHint();
      }
      this.pathname = pathname;
      return this;
    }

    /**
     * @param search the whole query string, with or without its leading {@code ?}
     * @return this builder
     */
    public Builder search(String search) {
      String unescaped = unescape("Search", Require.nonNull("Search", search));
      rejectIfFound("Search", search, NOT_SEARCH.matcher(unescaped));
      this.search = search;
      return this;
    }

    /**
     * @return the pattern
     * @throws IllegalArgumentException if a hostname or port is given for the {@code file} protocol
     */
    public UrlPattern build() {
      if (protocol != null && isFile(unescape("Protocol", protocol))) {
        if (hostname != null) {
          throw new IllegalArgumentException(
              "A file URL pattern cannot have a hostname: " + hostname);
        }
        if (port != null) {
          throw new IllegalArgumentException("A file URL pattern cannot have a port: " + port);
        }
      }
      return new UrlPattern(this);
    }
  }
}
