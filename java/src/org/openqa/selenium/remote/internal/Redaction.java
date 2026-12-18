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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Fixed redaction rules for traces, which are meant to be shared. Nothing here guesses which typed
 * text is secret: only values that are always credentials are hidden.
 */
public final class Redaction {

  public static final String HIDDEN = "********";

  private static final Set<String> SECRET_HEADERS =
      Set.of("authorization", "proxy-authorization", "cookie", "set-cookie");
  private static final Pattern USER_INFO = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@]*@");

  private Redaction() {}

  public static List<Map.Entry<String, String>> headers(List<Map.Entry<String, String>> headers) {
    return headers.stream()
        .map(header ->
            SECRET_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))
                ? Map.entry(header.getKey(), HIDDEN)
                : header)
        .collect(Collectors.toList());
  }

  /** Removes the user name and password from a URL. */
  public static String url(String url) {
    return USER_INFO.matcher(url).replaceFirst("$1");
  }

  /** Hides cookie values and URL user info in the arguments of a step. */
  public static Map<String, Object> params(Map<String, ?> params) {
    Map<String, Object> redacted = new LinkedHashMap<>();
    params.forEach((key, value) -> redacted.put(key, redact(key, value)));
    return redacted;
  }

  private static Object redact(String key, Object value) {
    if (value instanceof Map) {
      Map<String, Object> map = new LinkedHashMap<>();
      ((Map<?, ?>) value)
          .forEach((k, v) -> map.put(String.valueOf(k), redact(String.valueOf(k), v)));
      if ("cookie".equals(key) && map.containsKey("value")) {
        map.put("value", HIDDEN);
      }
      return map;
    }
    if (value instanceof List) {
      List<Object> list = new ArrayList<>();
      for (Object item : (List<?>) value) {
        list.add(redact(key, item));
      }
      return list;
    }
    if (value instanceof String) {
      return url((String) value);
    }
    return value;
  }
}
