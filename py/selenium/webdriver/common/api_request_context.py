# Licensed to the Software Freedom Conservancy (SFC) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The SFC licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

"""APIRequestContext for making HTTP requests with browser cookie synchronization."""

import ipaddress
import json
import logging
import pathlib
import time
import urllib.parse
from email.utils import parsedate_to_datetime
from http.client import responses as http_status_phrases
from typing import TYPE_CHECKING, Any, cast

import urllib3
from urllib3.util.retry import Retry

from selenium.webdriver.common.cookie import Cookie

if TYPE_CHECKING:
    from selenium.webdriver.remote.webdriver import WebDriver

logger = logging.getLogger(__name__)


class APIRequestFailure(Exception):
    """Raised when an API request returns a non-2xx status and fail_on_status_code is True.

    Attributes:
        response: The APIResponse that triggered the failure.
    """

    def __init__(self, response: "APIResponse") -> None:
        self.response = response
        super().__init__(f"{response.status} {response.status_text}: {response.url}")


class APIResponse:
    """Represents an HTTP response from an API request.

    Attributes:
        status: HTTP status code.
        status_text: HTTP status text.
        headers: Response headers as a dict.
        url: The request URL.
    """

    def __init__(self, status: int, status_text: str, headers: dict[str, str], url: str, body: bytes) -> None:
        self.status = status
        self.status_text = status_text
        self.headers = headers
        self.url = url
        self._body = body

    @property
    def ok(self) -> bool:
        """Whether the response status is in the 200-299 range."""
        return 200 <= self.status <= 299

    def json(self) -> Any:
        """Parse the response body as JSON.

        Returns:
            The parsed JSON object.
        """
        return json.loads(self._body)

    def text(self) -> str:
        """Decode the response body as UTF-8 text.

        Returns:
            The response body as a string.
        """
        return self._body.decode("utf-8")

    def body(self) -> bytes:
        """Return the raw response body bytes.

        Returns:
            The response body as bytes.
        """
        return self._body

    def dispose(self) -> None:
        """Free the response body memory."""
        self._body = b""


def _cookie_matches(cookie: Cookie, url: str, default_domain: str = "") -> bool:
    """Check if a browser cookie should be sent with a request to the given URL.

    Evaluates expiry, domain, path, and secure attribute matching per RFC 6265.

    Args:
        cookie: A cookie dict from driver.get_cookies().
        url: The target request URL.
        default_domain: Fallback domain for host-only cookies (no domain attribute).
            When a cookie has no domain, it only matches if the request hostname
            equals this value. If empty and cookie has no domain, the cookie is skipped.

    Returns:
        True if the cookie matches the URL.
    """
    # Expiry check — skip expired cookies
    expiry = cookie.get("expiry")
    if expiry is not None and expiry <= int(time.time()):
        return False

    parsed = urllib.parse.urlparse(url)
    hostname = (parsed.hostname or "").lower()
    path = parsed.path or "/"
    scheme = parsed.scheme or "http"

    # Domain matching (RFC 6265 section 5.1.3)
    cookie_domain = (cookie.get("domain") or "").lower()
    if not cookie_domain:
        # Host-only cookie - must match the origin host exactly
        if not default_domain or hostname != default_domain.lower():
            return False
    else:
        # Strip optional leading dot per RFC 6265 section 5.1.3
        norm_domain = cookie_domain.removeprefix(".")
        if not (hostname == norm_domain or hostname.endswith("." + norm_domain)):
            return False

    # Path matching (RFC 6265 section 5.1.4)
    if not _path_matches(path, cookie.get("path") or "/"):
        return False

    # Secure matching
    if cookie.get("secure", False) and scheme != "https":
        return False

    return True


def _parse_set_cookie(header_value: str) -> Cookie | None:
    """Parse a single Set-Cookie header value into a cookie dict.

    Uses manual parsing instead of http.cookies.SimpleCookie which is too
    strict for real-world Set-Cookie headers.

    Args:
        header_value: The Set-Cookie header string.

    Returns:
        A dict with cookie attributes suitable for driver.add_cookie(), or None
        if the header does not contain a name-value pair.
    """
    parts = header_value.split(";")
    name_value = parts[0].strip()
    eq_idx = name_value.find("=")
    if eq_idx == -1:
        return None
    name = name_value[:eq_idx].strip()
    value = name_value[eq_idx + 1 :].strip()

    cookie: Cookie = {"name": name, "value": value}
    has_max_age = False

    for part in parts[1:]:
        part = part.strip()
        if not part:
            continue
        if "=" in part:
            attr_name, attr_value = part.split("=", 1)
            attr_name = attr_name.strip().lower()
            attr_value = attr_value.strip()
        else:
            attr_name = part.strip().lower()
            attr_value = ""

        if attr_name == "domain":
            cookie["domain"] = attr_value
        elif attr_name == "path":
            cookie["path"] = attr_value
        elif attr_name == "secure":
            cookie["secure"] = True
        elif attr_name == "httponly":
            cookie["httpOnly"] = True
        elif attr_name == "samesite":
            cookie["sameSite"] = attr_value
        elif attr_name == "max-age":
            try:
                max_age = int(attr_value)
                cookie["expiry"] = int(time.time()) + max_age
                has_max_age = True
            except ValueError:
                pass
        elif attr_name == "expires" and not has_max_age:
            # RFC 6265 §5.3: Max-Age takes precedence over Expires
            try:
                dt = parsedate_to_datetime(attr_value)
                cookie["expiry"] = int(dt.timestamp())
            except (ValueError, TypeError):
                pass

    return cookie


def _get_set_cookie_headers(resp: urllib3.BaseHTTPResponse) -> list[str]:
    """Extract all Set-Cookie header values from a urllib3 response.

    Args:
        resp: The urllib3 HTTP response.

    Returns:
        A list of Set-Cookie header strings.
    """
    if hasattr(resp.headers, "getlist"):
        headers = resp.headers.getlist("Set-Cookie")
        if headers:
            return headers
    sc = resp.headers.get("Set-Cookie")
    return [sc] if sc else []


_BODY_HEADERS = frozenset({"content-length", "content-type", "transfer-encoding"})
_CROSS_ORIGIN_STRIP_HEADERS = frozenset({"authorization", "proxy-authorization", "cookie", "host"})


def _is_ip_address(host: str) -> bool:
    """Return whether host is an IPv4 or IPv6 literal."""
    try:
        ipaddress.ip_address(host)
        return True
    except ValueError:
        return False


def _domain_matches(host: str, cookie_domain: str) -> bool:
    """Return whether host domain-matches cookie_domain per RFC 6265 section 5.1.3."""
    norm_host = host.lower().rstrip(".")
    raw = cookie_domain.strip().lower()
    if not norm_host or not raw or raw.startswith("..") or raw.endswith("."):
        return False
    norm_domain = raw.removeprefix(".")
    if not norm_domain or norm_domain.startswith("."):
        return False
    if norm_host == norm_domain:
        return True
    if _is_ip_address(norm_host) or _is_ip_address(norm_domain):
        return False
    if "." not in norm_domain:
        return False
    return norm_host.endswith("." + norm_domain)


def _path_matches(request_path: str, cookie_path: str) -> bool:
    """Return whether request_path path-matches cookie_path per RFC 6265 section 5.1.4."""
    req_path = request_path or "/"
    norm_cookie_path = cookie_path or "/"
    if norm_cookie_path == "/" or req_path == norm_cookie_path:
        return True
    if norm_cookie_path.endswith("/") and req_path.startswith(norm_cookie_path):
        return True
    if not norm_cookie_path.endswith("/") and req_path.startswith(norm_cookie_path + "/"):
        return True
    return False


def _origin_for_log(url: str) -> str:
    """Return scheme://host[:port] for logging without userinfo, path, or query."""
    parsed = urllib.parse.urlparse(url)
    scheme = (parsed.scheme or "http").lower()
    host = (parsed.hostname or "").lower()
    if ":" in host and not host.startswith("["):
        host = f"[{host}]"
    try:
        port = parsed.port
    except ValueError:
        port = None
    if port is not None:
        return f"{scheme}://{host}:{port}"
    return f"{scheme}://{host}"


def _parse_response_cookie(sc_header: str, url: str) -> tuple[Cookie, bool] | None:
    """Parse and domain-validate a Set-Cookie header against the responding URL.

    Returns (cookie, host_only) or None if malformed or disallowed for the responding host.
    """
    cookie = _parse_set_cookie(sc_header)
    if cookie is None or not cookie["name"]:
        return None
    request_host = (urllib.parse.urlparse(url).hostname or "").lower().rstrip(".")
    if not request_host:
        return None
    raw_domain = cookie.get("domain")
    if raw_domain is not None and raw_domain.strip():
        if not _domain_matches(request_host, raw_domain):
            logger.debug(
                "Ignoring Set-Cookie '%s' with disallowed domain '%s' from host '%s'",
                cookie["name"],
                raw_domain,
                request_host,
            )
            return None
        cookie["domain"] = raw_domain.strip().lower().removeprefix(".")
        host_only = False
    else:
        cookie["domain"] = request_host
        host_only = True
    cookie.setdefault("path", "/")
    if not cookie["path"].startswith("/"):
        cookie["path"] = "/"
    return cookie, host_only


class _RedirectCookieJar:
    """Request-scoped jar retaining validated cookies and deletions across redirect hops."""

    def __init__(self) -> None:
        self._entries: dict[tuple[str, str, str], tuple[Cookie, bool]] = {}
        self._deleted: set[tuple[str, str, str]] = set()

    @staticmethod
    def _key(cookie: Cookie, default_domain: str = "") -> tuple[str, str, str]:
        domain = (cookie.get("domain") or default_domain).lower().removeprefix(".")
        path = cookie.get("path") or "/"
        return (cookie.get("name", ""), domain, path)

    def store(self, cookie: Cookie, host_only: bool, now: int) -> None:
        key = self._key(cookie)
        expiry = cookie.get("expiry")
        if expiry is not None and expiry <= now:
            self._entries.pop(key, None)
            self._deleted.add(key)
            return
        self._deleted.discard(key)
        self._entries[key] = (dict(cookie), host_only)

    def merge(self, base_cookies: list[Cookie], url: str, default_domain: str = "") -> list[Cookie]:
        merged = [
            c
            for c in base_cookies
            if self._key(c, default_domain) not in self._entries and self._key(c, default_domain) not in self._deleted
        ]
        for cookie, host_only in self._entries.values():
            if host_only:
                candidate = cast(Cookie, {**cookie, "domain": ""})
                if _cookie_matches(candidate, url, default_domain=cookie.get("domain", "")):
                    merged.append(cookie)
            elif _cookie_matches(cookie, url):
                merged.append(cookie)
        return merged


def _is_same_origin(url1: str, url2: str) -> bool:
    """Return whether two URLs share the same (scheme, hostname, port) origin."""
    parsed1 = urllib.parse.urlparse(url1)
    parsed2 = urllib.parse.urlparse(url2)
    default_ports = {"http": 80, "https": 443}
    scheme1 = (parsed1.scheme or "http").lower()
    scheme2 = (parsed2.scheme or "http").lower()
    host1 = (parsed1.hostname or "").lower()
    host2 = (parsed2.hostname or "").lower()
    port1 = parsed1.port if parsed1.port is not None else default_ports.get(scheme1)
    port2 = parsed2.port if parsed2.port is not None else default_ports.get(scheme2)
    return (scheme1, host1, port1) == (scheme2, host2, port2)


def _strip_headers(headers: dict[str, str], names: frozenset[str]) -> dict[str, str]:
    """Return a copy of headers with keys matching names (case-insensitively) removed."""
    return {k: v for k, v in headers.items() if k.lower() not in names}


def _merge_cookie_header(headers: dict[str, str], matching_cookies: list[Cookie]) -> dict[str, str]:
    """Return a copy of headers with matching cookies merged case-insensitively."""
    merged = dict(headers)
    cookie_header = "; ".join(f"{c['name']}={c['value']}" for c in matching_cookies)
    existing_key = next((k for k in merged if k.lower() == "cookie"), None)
    if existing_key is not None and merged[existing_key]:
        merged[existing_key] = f"{merged[existing_key]}; {cookie_header}"
    else:
        merged[existing_key or "Cookie"] = cookie_header
    return merged


class _BaseRequestContext:
    """Base class with shared HTTP request logic for API request contexts."""

    def __init__(
        self,
        base_url: str = "",
        extra_headers: dict[str, str] | None = None,
        timeout: float = 30.0,
        max_redirects: int = 10,
        fail_on_status_code: bool = False,
    ) -> None:
        self._base_url = base_url
        self._extra_headers = extra_headers or {}
        self._timeout = timeout
        self._max_redirects = max_redirects
        self._fail_on_status_code = fail_on_status_code
        self._pool = urllib3.PoolManager()

    def get(self, url: str, **kwargs: Any) -> APIResponse:
        """Send a GET request.

        Args:
            url: The request URL (absolute or relative to base_url).
            **kwargs: Optional arguments: headers, params, timeout, max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, "GET", **kwargs)

    def post(self, url: str, **kwargs: Any) -> APIResponse:
        """Send a POST request.

        Args:
            url: The request URL (absolute or relative to base_url).
            **kwargs: Optional arguments: headers, params, data, form,
                json_data, timeout, max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, "POST", **kwargs)

    def put(self, url: str, **kwargs: Any) -> APIResponse:
        """Send a PUT request.

        Args:
            url: The request URL (absolute or relative to base_url).
            **kwargs: Optional arguments: headers, params, data, form,
                json_data, timeout, max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, "PUT", **kwargs)

    def patch(self, url: str, **kwargs: Any) -> APIResponse:
        """Send a PATCH request.

        Args:
            url: The request URL (absolute or relative to base_url).
            **kwargs: Optional arguments: headers, params, data, form,
                json_data, timeout, max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, "PATCH", **kwargs)

    def delete(self, url: str, **kwargs: Any) -> APIResponse:
        """Send a DELETE request.

        Args:
            url: The request URL (absolute or relative to base_url).
            **kwargs: Optional arguments: headers, params, data, form,
                json_data, timeout, max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, "DELETE", **kwargs)

    def head(self, url: str, **kwargs: Any) -> APIResponse:
        """Send a HEAD request.

        Args:
            url: The request URL (absolute or relative to base_url).
            **kwargs: Optional arguments: headers, params, timeout,
                max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, "HEAD", **kwargs)

    def fetch(self, url: str, method: str = "GET", **kwargs: Any) -> APIResponse:
        """Send an HTTP request with a custom method.

        Args:
            url: The request URL (absolute or relative to base_url).
            method: The HTTP method to use.
            **kwargs: Optional arguments: headers, params, data, form,
                json_data, timeout, max_redirects, fail_on_status_code.

        Returns:
            An APIResponse object.
        """
        return self._fetch(url, method, **kwargs)

    def dispose(self) -> None:
        """Close the underlying connection pool."""
        self._pool.clear()

    def _resolve_url(self, url: str) -> str:
        """Resolve a URL, prepending base_url for relative paths."""
        if not url.startswith(("http://", "https://")):
            return self._base_url.rstrip("/") + "/" + url.lstrip("/")
        return url

    def _build_headers(self, kwargs: dict[str, Any]) -> dict[str, str]:
        """Merge extra_headers with per-request headers."""
        headers = dict(self._extra_headers)
        if kwargs.get("headers"):
            headers.update(kwargs["headers"])
        return headers

    def _prepare_body(self, headers: dict[str, str], kwargs: dict[str, Any]) -> bytes | None:
        """Prepare the request body from json_data, form, or data kwargs.

        Priority: json_data > form > data. Only one should be provided.
        """
        json_data = kwargs.get("json_data")
        form = kwargs.get("form")
        data = kwargs.get("data")

        if json_data is not None:
            headers.setdefault("Content-Type", "application/json")
            return json.dumps(json_data).encode("utf-8")
        elif form is not None:
            headers.setdefault("Content-Type", "application/x-www-form-urlencoded")
            return urllib.parse.urlencode(form).encode("utf-8")
        elif data is not None:
            if isinstance(data, dict):
                headers.setdefault("Content-Type", "application/x-www-form-urlencoded")
                return urllib.parse.urlencode(data).encode("utf-8")
            elif isinstance(data, str):
                return data.encode("utf-8")
            elif isinstance(data, bytes):
                return data
        return None

    def _append_params(self, url: str, kwargs: dict[str, Any]) -> str:
        """Append query parameters to the URL."""
        params = kwargs.get("params")
        if params:
            separator = "&" if "?" in url else "?"
            return url + separator + urllib.parse.urlencode(params)
        return url

    def _execute_request(
        self, method: str, url: str, headers: dict[str, str], body: bytes | None, kwargs: dict[str, Any]
    ) -> urllib3.BaseHTTPResponse:
        """Execute a single HTTP request hop via urllib3."""
        timeout = kwargs.get("timeout", self._timeout)
        retries = Retry(
            connect=0,
            read=0,
            status=0,
            other=0,
            redirect=0,
            raise_on_redirect=False,
        )

        return self._pool.request(
            method,
            url,
            headers=headers,
            body=body,
            timeout=timeout,
            redirect=False,
            retries=retries,
            preload_content=True,
        )

    def _build_response(self, resp: urllib3.BaseHTTPResponse, url: str) -> APIResponse:
        """Build an APIResponse from a urllib3 response."""
        # Merge duplicate headers per RFC 7230 §3.2.2 (combine with ", ")
        resp_headers: dict[str, str] = {}
        for k, v in resp.headers.items():
            key = k.lower()
            if key in resp_headers:
                resp_headers[key] = resp_headers[key] + ", " + v
            else:
                resp_headers[key] = v
        # urllib3 2.x removed resp.reason; fall back to stdlib phrase lookup
        reason = getattr(resp, "reason", None)
        status_text = reason or http_status_phrases.get(resp.status, "")
        return APIResponse(
            status=resp.status,
            status_text=status_text,
            headers=resp_headers,
            url=url,
            body=resp.data,
        )

    def _create_redirect_cookie_jar(self) -> _RedirectCookieJar | None:
        """Create a request-scoped cookie jar for redirect hops if needed."""
        return None

    def _get_default_cookie_domain(self) -> str:
        """Return default domain for host-only cookies from the underlying store."""
        return ""

    def _get_cookies_for_request(self, url: str) -> list[Cookie]:
        """Get cookies that should be sent with the request. Overridden by subclasses."""
        return []

    def _handle_response_cookies(self, set_cookie_headers: list[str], url: str) -> None:
        """Process Set-Cookie headers from the response. Overridden by subclasses."""

    def _fetch(self, url: str, method: str, **kwargs: Any) -> APIResponse:
        """Execute an HTTP request with hop-by-hop redirect and cookie handling.

        Args:
            url: The request URL.
            method: The HTTP method.
            **kwargs: Optional arguments.

        Returns:
            An APIResponse object.
        """
        current_url = self._append_params(self._resolve_url(url), kwargs)
        base_headers = self._build_headers(kwargs)
        current_body = self._prepare_body(base_headers, kwargs)
        current_method = method
        max_redirects = max(0, kwargs.get("max_redirects", self._max_redirects))
        redirects_followed = 0
        hop_jar = self._create_redirect_cookie_jar()

        while True:
            matching_cookies = self._get_cookies_for_request(current_url)
            if hop_jar is not None:
                matching_cookies = hop_jar.merge(
                    matching_cookies,
                    current_url,
                    default_domain=self._get_default_cookie_domain(),
                )
            hop_headers = (
                _merge_cookie_header(base_headers, matching_cookies) if matching_cookies else dict(base_headers)
            )

            resp = self._execute_request(current_method, current_url, hop_headers, current_body, kwargs)

            set_cookie_headers = _get_set_cookie_headers(resp)
            if set_cookie_headers:
                self._handle_response_cookies(set_cookie_headers, current_url)
                if hop_jar is not None:
                    now = int(time.time())
                    for sc_header in set_cookie_headers:
                        parsed = _parse_response_cookie(sc_header, current_url)
                        if parsed is not None:
                            cookie, host_only = parsed
                            hop_jar.store(cookie, host_only=host_only, now=now)

            redirect_location = resp.get_redirect_location()
            if not isinstance(redirect_location, str) or not redirect_location or redirects_followed >= max_redirects:
                break

            next_url = urllib.parse.urldefrag(urllib.parse.urljoin(current_url, redirect_location))[0]
            release_conn = getattr(resp, "release_conn", None)
            if callable(release_conn):
                release_conn()

            method_upper = current_method.upper()
            if (resp.status == 303 and method_upper not in ("GET", "HEAD")) or (
                resp.status in (301, 302) and method_upper == "POST"
            ):
                logger.debug(
                    "Redirect %s from %s to %s rewrote method %s -> GET and cleared request body",
                    resp.status,
                    _origin_for_log(current_url),
                    _origin_for_log(next_url),
                    current_method,
                )
                current_method = "GET"
                current_body = None
                base_headers = _strip_headers(base_headers, _BODY_HEADERS)

            if not _is_same_origin(current_url, next_url):
                stripped_names = sorted(k for k in base_headers if k.lower() in _CROSS_ORIGIN_STRIP_HEADERS)
                if stripped_names:
                    logger.debug(
                        "Cross-origin redirect %s from %s to %s stripped headers: %s",
                        resp.status,
                        _origin_for_log(current_url),
                        _origin_for_log(next_url),
                        ", ".join(stripped_names),
                    )
                base_headers = _strip_headers(base_headers, _CROSS_ORIGIN_STRIP_HEADERS)

            current_url = next_url
            redirects_followed += 1

        response = self._build_response(resp, current_url)

        fail = kwargs.get("fail_on_status_code", self._fail_on_status_code)
        if fail and not response.ok:
            raise APIRequestFailure(response)

        return response


class APIRequestContext(_BaseRequestContext):
    """Makes HTTP requests with automatic browser cookie synchronization.

    Cookies from the browser session are sent with API requests, and cookies
    from API responses are synced back to the browser.

    Args:
        driver: The WebDriver instance to sync cookies with.
        base_url: Optional base URL prepended to relative request paths.
        extra_headers: Optional headers included in every request.
        timeout: Default request timeout in seconds.
        max_redirects: Maximum number of redirects to follow.
        fail_on_status_code: If True, raise APIRequestFailure for non-2xx responses.
    """

    def __init__(
        self,
        driver: "WebDriver",
        base_url: str = "",
        extra_headers: dict[str, str] | None = None,
        timeout: float = 30.0,
        max_redirects: int = 10,
        fail_on_status_code: bool = False,
    ) -> None:
        super().__init__(
            base_url=base_url,
            extra_headers=extra_headers,
            timeout=timeout,
            max_redirects=max_redirects,
            fail_on_status_code=fail_on_status_code,
        )
        self._driver = driver

    def new_context(
        self,
        base_url: str = "",
        extra_headers: dict[str, str] | None = None,
        storage_state: dict | str | pathlib.Path | None = None,
        fail_on_status_code: bool = False,
    ) -> "_IsolatedAPIRequestContext":
        """Create an isolated API request context that does not sync with the browser.

        Args:
            base_url: Optional base URL for this context.
            extra_headers: Optional headers for this context.
            storage_state: Optional cookies to pre-load, as a dict, JSON file path, or Path.
            fail_on_status_code: If True, raise APIRequestFailure for non-2xx responses.

        Returns:
            An _IsolatedAPIRequestContext instance.
        """
        cookies: list[Cookie] = []
        if storage_state is not None:
            if isinstance(storage_state, (str, pathlib.Path)):
                file_path = pathlib.Path(storage_state)
                if not file_path.exists():
                    raise FileNotFoundError(f"Storage state file not found: {file_path}")
                try:
                    with open(file_path) as f:
                        state = json.load(f)
                except json.JSONDecodeError as e:
                    raise ValueError(f"Invalid JSON in storage state file {file_path}: {e}") from e
                except OSError as e:
                    raise OSError(f"Cannot read storage state file {file_path}: {e}") from e
            else:
                state = storage_state
            cookies = list(state.get("cookies", []))

        return _IsolatedAPIRequestContext(
            base_url=base_url,
            extra_headers=extra_headers,
            cookies=cookies,
            timeout=self._timeout,
            max_redirects=self._max_redirects,
            fail_on_status_code=fail_on_status_code,
        )

    def get_storage_state(self, path: str | pathlib.Path | None = None) -> dict[str, Any]:
        """Export the current browser cookies as a storage state dict.

        Args:
            path: Optional file path to save the storage state as JSON.

        Returns:
            A dict with a "cookies" key containing the browser cookies.
        """
        cookies = self._driver.get_cookies()
        state: dict[str, Any] = {"cookies": cookies}
        if path is not None:
            file_path = pathlib.Path(path)
            try:
                with open(file_path, "w") as f:
                    json.dump(state, f, indent=2)
            except OSError as e:
                raise OSError(f"Cannot write storage state to {file_path}: {e}") from e
        return state

    def _create_redirect_cookie_jar(self) -> _RedirectCookieJar:
        return _RedirectCookieJar()

    def _get_browser_current_url(self) -> str | None:
        try:
            current = self._driver.current_url
        except Exception:
            logger.debug("Could not get current URL for cookie scoping", exc_info=True)
            return ""
        if isinstance(current, str):
            return current
        return None

    def _get_default_cookie_domain(self) -> str:
        current = self._get_browser_current_url()
        if not current:
            return ""
        return (urllib.parse.urlparse(current).hostname or "").lower().rstrip(".")

    def _browser_domain_matches_cookie(self, cookie: Cookie, *, host_only: bool, request_host: str) -> bool | None:
        current = self._get_browser_current_url()
        if current is None:
            return None
        browser_host = (urllib.parse.urlparse(current).hostname or "").lower().rstrip(".")
        if not browser_host:
            return False
        if host_only:
            return browser_host == request_host
        return _domain_matches(browser_host, cookie.get("domain") or "")

    def _browser_can_delete_cookie(self, cookie: Cookie, *, host_only: bool, request_host: str) -> bool:
        if self._browser_domain_matches_cookie(cookie, host_only=host_only, request_host=request_host) is not True:
            return False
        current = self._get_browser_current_url()
        if not current:
            return False
        parsed_browser = urllib.parse.urlparse(current)
        browser_host = (parsed_browser.hostname or "").lower().rstrip(".")
        browser_path = parsed_browser.path or "/"
        norm_path = cookie.get("path") or "/"
        if not _path_matches(browser_path, norm_path):
            return False
        try:
            browser_cookies = self._driver.get_cookies()
        except Exception:
            logger.debug("Could not inspect browser cookies before deletion", exc_info=True)
            return False
        if not isinstance(browser_cookies, list):
            return True
        same_name = [c for c in browser_cookies if isinstance(c, dict) and c.get("name") == cookie["name"]]
        if not same_name:
            return True
        target_domain = (cookie.get("domain") or "").lower().removeprefix(".")
        return any(
            (c.get("domain") or browser_host).lower().removeprefix(".") == target_domain
            and (c.get("path") or "/") == norm_path
            for c in same_name
        )

    def _get_cookies_for_request(self, url: str) -> list[Cookie]:
        """Get matching browser cookies for the request URL."""
        try:
            browser_cookies = cast(list[Cookie], self._driver.get_cookies())
        except Exception:
            logger.debug("Could not retrieve browser cookies", exc_info=True)
            return []
        default_domain = self._get_default_cookie_domain()
        return [c for c in browser_cookies if _cookie_matches(c, url, default_domain)]

    def _handle_response_cookies(self, set_cookie_headers: list[str], url: str) -> None:
        """Sync validated Set-Cookie headers back to the browser when origin matches."""
        request_host = (urllib.parse.urlparse(url).hostname or "").lower().rstrip(".")
        now = int(time.time())
        for sc_header in set_cookie_headers:
            parsed = _parse_response_cookie(sc_header, url)
            if parsed is None:
                continue
            cookie, host_only = parsed
            expiry = cookie.get("expiry")
            if expiry is not None and expiry <= now:
                if not self._browser_can_delete_cookie(cookie, host_only=host_only, request_host=request_host):
                    logger.debug(
                        "Skipping browser delete_cookie('%s') for out-of-scope response from '%s'",
                        cookie["name"],
                        request_host,
                    )
                    continue
                try:
                    self._driver.delete_cookie(cookie["name"])
                except Exception:
                    pass
                continue
            if self._browser_domain_matches_cookie(cookie, host_only=host_only, request_host=request_host) is False:
                logger.debug(
                    "Skipping browser add_cookie('%s') for non-current domain '%s'",
                    cookie["name"],
                    cookie.get("domain"),
                )
                continue
            try:
                self._driver.add_cookie(cookie)
            except Exception:
                logger.warning(
                    "Could not sync cookie '%s' to browser (domain mismatch with current page)",
                    cookie.get("name"),
                    exc_info=True,
                )


class _IsolatedAPIRequestContext(_BaseRequestContext):
    """An isolated API request context that maintains its own cookie jar.

    Does not synchronize cookies with any browser session.
    """

    def __init__(
        self,
        base_url: str = "",
        extra_headers: dict[str, str] | None = None,
        cookies: list[Cookie] | None = None,
        timeout: float = 30.0,
        max_redirects: int = 10,
        fail_on_status_code: bool = False,
    ) -> None:
        super().__init__(
            base_url=base_url,
            extra_headers=extra_headers,
            timeout=timeout,
            max_redirects=max_redirects,
            fail_on_status_code=fail_on_status_code,
        )
        self._cookies: list[Cookie] = cookies or []

    def get_storage_state(self) -> dict[str, Any]:
        """Return the current cookies as a storage state dict."""
        return {"cookies": list(self._cookies)}

    def _get_cookies_for_request(self, url: str) -> list[Cookie]:
        """Get matching cookies from the internal jar."""
        # For isolated contexts, use the request hostname as default domain
        default_domain = urllib.parse.urlparse(url).hostname or ""
        return [c for c in self._cookies if _cookie_matches(c, url, default_domain)]

    def _handle_response_cookies(self, set_cookie_headers: list[str], url: str) -> None:
        """Store validated Set-Cookie headers in the internal jar."""
        now = int(time.time())
        for sc_header in set_cookie_headers:
            parsed = _parse_response_cookie(sc_header, url)
            if parsed is None:
                continue
            cookie, _ = parsed
            # Cookies are unique by (name, normalized domain, path)
            key = (cookie["name"], (cookie.get("domain") or "").lower().removeprefix("."), cookie.get("path") or "/")
            # Remove existing cookie with same key
            self._cookies = [
                c
                for c in self._cookies
                if (c.get("name"), (c.get("domain") or "").lower().removeprefix("."), c.get("path") or "/") != key
            ]
            # Only store if not expired (Max-Age=0 or negative means delete)
            expiry = cookie.get("expiry")
            if expiry is not None and expiry <= now:
                continue
            self._cookies.append(cookie)
