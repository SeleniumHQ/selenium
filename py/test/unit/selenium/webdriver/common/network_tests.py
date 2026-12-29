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

import base64
import copy
import pickle
import threading
import warnings

import pytest

from selenium.webdriver.common._bidi.dispatcher import EventDispatcher, handling_event
from selenium.webdriver.common._bidi.network import (
    AuthRequiredParameters,
    BeforeRequestSentParameters,
    ResponseStartedParameters,
)
from selenium.webdriver.common._bidi.network import Network as NetworkProtocol
from selenium.webdriver.common._bidi.transport import Transport
from selenium.webdriver.common._network_handlers import normalize_url_patterns
from selenium.webdriver.common.network import (
    AlreadySettledError,
    AuthenticationRequest,
    HandlerHandle,
    Network,
    Request,
    Response,
)


class FakeConnection:
    def __init__(self, fail_methods=()):
        self.commands = []
        self.added_callbacks = []
        self.removed_callbacks = []
        self.fail_methods = set(fail_methods)
        self._next_callback_id = 1
        self._next_intercept_id = 1
        self._next_collector_id = 1
        self._receiver = None
        self.command_guards = []
        self.guard_every_command = False

    def add_callback(self, event_wrapper, callback):
        callback_id = self._next_callback_id
        self._next_callback_id += 1
        self.added_callbacks.append((callback_id, event_wrapper.event_class, callback))
        return callback_id

    def remove_callback(self, event_wrapper, callback_id):
        self.removed_callbacks.append((callback_id, event_wrapper.event_class))

    def attach_event_receiver(self, factory):
        """Where the generated ``add_<event>_listener`` methods register, as on the real connection."""
        if self._receiver is None:
            self._receiver = RecordingDispatcher(self)
        return self._receiver

    def add_command_guard(self, guard):
        self.command_guards.append(guard)

    def run_command_guards(self):
        for guard in self.command_guards:
            guard()

    def send_cmd(self, method, params):
        """The raw send the protocol layer's Transport uses."""
        if self.guard_every_command:
            self.run_command_guards()
        return {"result": self._reply({"method": method, "params": params})}

    def execute(self, cmd):
        """The generator-driven send the BiDi module ``driver.network`` used to be uses."""
        response = self._reply(next(cmd))
        try:
            cmd.send(response)
        except StopIteration as exc:
            return exc.value

        raise AssertionError("BiDi command generator did not finish")

    def _reply(self, payload):
        self.commands.append(payload)

        if payload["method"] in self.fail_methods:
            raise RuntimeError(f"unsupported operation: {payload['method']}")

        if payload["method"] == "network.addIntercept":
            response = {"intercept": f"intercept-{self._next_intercept_id}"}
            self._next_intercept_id += 1
        elif payload["method"] == "network.addDataCollector":
            response = {"collector": f"collector-{self._next_collector_id}"}
            self._next_collector_id += 1
        elif payload["method"] == "network.getData":
            response = {"bytes": {"type": "string", "value": "collected body"}}
        elif payload["method"] == "session.subscribe":
            response = {"subscription": "subscription-1"}
        else:
            response = {}
        return response

    def commands_named(self, method):
        return [c for c in self.commands if c["method"] == method]


class RecordingDispatcher(EventDispatcher):
    """The real dispatcher, recording listeners so tests can invoke them synchronously."""

    def __init__(self, conn):
        super().__init__()
        self._conn = conn

    def add_listener(self, event, payload_type, listener):
        listener_id = super().add_listener(event, payload_type, listener)
        self._conn.added_callbacks.append((listener_id, event, listener))
        return listener_id

    def remove_listener(self, listener_id):
        self._conn.removed_callbacks.append((listener_id, listener_id.split("#")[0]))
        super().remove_listener(listener_id)


class FakeDriver:
    """Just enough driver: the session connection and the current window handle."""

    def __init__(self, conn, current_window_handle="window-1", browser_name="firefox"):
        self._websocket_connection = conn
        self.current_window_handle = current_window_handle
        self.caps = {"browserName": browser_name}


def commands_for(conn):
    """The protocol-layer network commands an event wrapper issues."""
    return NetworkProtocol(Transport(conn))


_TIMING_NAMES = (
    "timeOrigin",
    "requestTime",
    "redirectStart",
    "redirectEnd",
    "fetchStart",
    "dnsStart",
    "dnsEnd",
    "connectStart",
    "connectEnd",
    "tlsStart",
    "requestStart",
    "responseStart",
    "responseEnd",
)
_TIMINGS = dict.fromkeys(_TIMING_NAMES, 0.0)


def _request_data(request_id, url, method="GET", headers=(), cookies=(), body_size=0):
    return {
        "request": request_id,
        "url": url,
        "method": method,
        "headers": list(headers),
        "cookies": list(cookies),
        "headersSize": 0,
        "bodySize": body_size,
        "destination": "document",
        "initiatorType": None,
        "timings": _TIMINGS,
    }


def _response_data(url, status, status_text, headers=(), auth_challenges=None):
    response = {
        "url": url,
        "protocol": "http/1.1",
        "status": status,
        "statusText": status_text,
        "fromCache": False,
        "headers": list(headers),
        "mimeType": "text/html",
        "bytesReceived": 0,
        "headersSize": 0,
        "bodySize": 0,
        "content": {"size": 0},
    }
    if auth_challenges is not None:
        response["authChallenges"] = list(auth_challenges)
    return response


def make_before_request_event(
    url="https://example.com/api/data",
    request_id="req-1",
    intercepts=("intercept-1",),
    blocked=True,
    context="ctx-1",
    user_context="default",
    method="GET",
    body_size=0,
    navigation=None,
    headers=({"name": "accept", "value": {"type": "string", "value": "*/*"}},),
):
    return BeforeRequestSentParameters.from_json(
        {
            "context": context,
            "navigation": navigation,
            "userContext": user_context,
            "isBlocked": blocked,
            "intercepts": list(intercepts),
            "redirectCount": 0,
            "request": _request_data(
                request_id,
                url,
                method=method,
                headers=list(headers),
                cookies=[
                    {
                        "name": "sid",
                        "value": {"type": "string", "value": "abc"},
                        "domain": "example.com",
                        "path": "/",
                        "size": 6,
                        "httpOnly": False,
                        "secure": True,
                        "sameSite": "lax",
                    }
                ],
                body_size=body_size,
            ),
            "timestamp": 1,
        }
    )


def make_response_started_event(
    url="https://example.com/api/data",
    request_id="req-1",
    intercepts=("intercept-1",),
    blocked=True,
    status=200,
    context="ctx-1",
    user_context="default",
    headers=({"name": "content-type", "value": {"type": "string", "value": "text/html"}},),
):
    return ResponseStartedParameters.from_json(
        {
            "context": context,
            "navigation": None,
            "userContext": user_context,
            "isBlocked": blocked,
            "intercepts": list(intercepts),
            "redirectCount": 0,
            "request": _request_data(request_id, url),
            "response": _response_data(url, status, "OK", headers=headers),
            "timestamp": 1,
        }
    )


def make_auth_required_event(
    url="https://secure.example.com/api/data",
    request_id="req-1",
    intercepts=("intercept-1",),
    blocked=True,
    challenges=({"scheme": "basic", "realm": "secure-area"},),
    context="ctx-1",
    user_context="default",
):
    return AuthRequiredParameters.from_json(
        {
            "context": context,
            "navigation": None,
            "userContext": user_context,
            "isBlocked": blocked,
            "intercepts": list(intercepts),
            "redirectCount": 0,
            "request": _request_data(request_id, url),
            "response": _response_data(url, 401, "Unauthorized", auth_challenges=challenges),
            "timestamp": 1,
        }
    )


def dispatch_event(conn, event):
    """Invoke the registry's subscribed callback as the WebSocket would."""
    assert conn.added_callbacks, "no event callback registered"
    conn.added_callbacks[-1][2](event)


def dispatch_event_to(conn, event, bidi_event):
    """Invoke the latest subscribed callback for a specific BiDi event."""
    callbacks = [callback for _, event_class, callback in conn.added_callbacks if event_class == bidi_event]
    assert callbacks, f"no event callback registered for {bidi_event}"
    callbacks[-1](event)


# --------------------------------------------------------------------------
# Registration, removal and clearing
# --------------------------------------------------------------------------


def test_add_handler_returns_a_handle_object():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_request_handler(lambda request: None)

    assert isinstance(handle, HandlerHandle)
    assert handle.family == "request handler"
    # Handles stay usable wherever the plain string IDs used to be.
    assert handle == "request-handler-1"


# The pickle round-trip only ever loads the handle the test itself just dumped.
@pytest.mark.parametrize(
    "duplicate",
    [copy.copy, copy.deepcopy, lambda handle: pickle.loads(pickle.dumps(handle))],
    ids=["copy", "deepcopy", "pickle"],
)
def test_handles_survive_copying_and_pickling(duplicate):
    handle = Network(FakeDriver(FakeConnection())).add_request_handler(lambda request: None)

    duplicated = duplicate(handle)

    assert duplicated == handle
    assert duplicated.family == "request handler"


def test_remove_high_level_handler_removes_intercept_and_subscription():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_request_handler(lambda request: None)
    network.remove_request_handler(handle)

    assert conn.commands_named("network.removeIntercept") == [
        {"method": "network.removeIntercept", "params": {"intercept": "intercept-1"}}
    ]
    assert conn.commands_named("session.unsubscribe") == [
        {"method": "session.unsubscribe", "params": {"subscriptions": ["subscription-1"]}}
    ]
    with pytest.raises(ValueError, match="not found"):
        network.remove_request_handler(handle)


def test_removed_handler_is_not_consulted_for_later_events():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    handle = network.add_request_handler(lambda request: seen.append(request.url))
    network.remove_request_handler(handle)
    network.add_request_handler(lambda request: seen.append("survivor"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert seen == ["survivor"]


def test_clear_request_handlers_clears_high_level_handlers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: None)
    network.add_request_handler([{"hostname": "api.example.com"}], lambda request: None)
    network.clear_request_handlers()

    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-1", "intercept-2"}
    assert len(conn.commands_named("session.unsubscribe")) == 1


def test_add_authentication_registers_in_the_authentication_family():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_authentication("user", "secret")
    dispatch_event(conn, make_auth_required_event())

    assert isinstance(handle, HandlerHandle)
    assert handle.family == "authentication handler"
    continues = conn.commands_named("network.continueWithAuth")
    assert continues[0]["params"] == {
        "request": "req-1",
        "action": "provideCredentials",
        "credentials": {"type": "password", "username": "user", "password": "secret"},
    }

    # It is removed and cleared like the rest of the family.
    network.remove_authentication_handler(handle)
    assert conn.commands_named("network.removeIntercept")[0]["params"]["intercept"] == "intercept-1"


def test_add_authentication_is_cleared_with_the_family():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_authentication("user", "secret")
    network.clear_authentication_handlers()

    assert conn.commands_named("network.removeIntercept") == [
        {"method": "network.removeIntercept", "params": {"intercept": "intercept-1"}}
    ]


# --------------------------------------------------------------------------
# URL patterns
# --------------------------------------------------------------------------


def test_pattern_string_is_forwarded_verbatim():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler("https://api.example.com/orders", lambda request: None)

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "string", "pattern": "https://api.example.com/orders"}]


def test_component_mapping_is_sent_as_a_pattern():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler([{"protocol": "https", "hostname": "api.tracking.com"}], lambda request: None)

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "pattern", "protocol": "https", "hostname": "api.tracking.com"}]


def test_patterns_may_mix_strings_and_component_mappings():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(
        ["https://api.example.com/orders", {"hostname": "cdn.example.com"}],
        lambda request: None,
    )

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [
        {"type": "string", "pattern": "https://api.example.com/orders"},
        {"type": "pattern", "hostname": "cdn.example.com"},
    ]


def test_a_glob_pattern_is_deprecated_and_still_matched_in_python():
    """The remote end rejects wildcards, so a glob is matched in Python until it is removed."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    with pytest.warns(DeprecationWarning, match="URL globs") as warned:
        network.add_request_handler("https://*.example.com/api/**", lambda request: seen.append(request.url))

    # Attributed to the caller, not to Selenium's internals.
    assert warned[0].filename == __file__

    # Only the literal components are forwarded as a pre-filter.
    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "pattern", "protocol": "https"}]

    dispatch_event(conn, make_before_request_event(url="https://shop.example.com/api/orders"))
    dispatch_event(conn, make_before_request_event(url="https://shop.example.com/static/app.js", request_id="req-2"))

    assert seen == ["https://shop.example.com/api/orders"]
    # The request the glob rejected is still resolved rather than left blocked.
    assert len(conn.commands_named("network.continueRequest")) == 2


@pytest.mark.parametrize(
    "register",
    [
        lambda network: network.add_response_handler("**/api/**", lambda response: None),
        lambda network: network.add_authentication_handler("**/api/**", lambda challenge: None),
        lambda network: network.add_authentication("user", "pass", url_patterns="**/api/**"),
        lambda network: network.add_request_handler({"type": "string", "pattern": "**/api/**"}, print),
    ],
)
def test_every_way_of_registering_a_glob_warns_at_the_caller(register):
    network = Network(FakeDriver(FakeConnection()))

    with pytest.warns(DeprecationWarning, match="URL globs") as warned:
        register(network)

    assert [w.filename for w in warned if "URL globs" in str(w.message)] == [__file__]


@pytest.mark.parametrize(
    "pattern", ["https://example.com/a\\*b", "https://example.com/search?q=1", {"hostname": "example.org"}]
)
def test_a_pattern_without_wildcards_does_not_warn(pattern, recwarn):
    network = Network(FakeDriver(FakeConnection()))

    network.add_request_handler(pattern, lambda request: None)

    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_an_untranslatable_glob_intercepts_everything():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler("**/api/**", lambda request: None)

    assert "urlPatterns" not in conn.commands_named("network.addIntercept")[0]["params"]


def test_a_glob_in_the_query_keeps_the_pathname_pre_filter():
    """Only the query has a wildcard, so the browser can still filter on the path."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler("https://example.com/search?q=*", lambda request: seen.append(request.url))

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [
        {"type": "pattern", "protocol": "https", "hostname": "example.com", "pathname": "/search"}
    ]

    for index, url in enumerate(
        [
            "https://example.com/search?q=a/b",
            "https://example.com/searchXq=1",
            "https://example.com/search/more?q=1",
        ]
    ):
        dispatch_event(conn, make_before_request_event(url=url, request_id=f"req-{index}"))

    # In a URL the "?" starts the query rather than matching any character, and
    # the query is not split into path segments.
    assert seen == ["https://example.com/search?q=a/b"]


def test_a_glob_with_an_ipv6_host_does_not_pre_filter_on_a_broken_host():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler("http://[::1]:8080/api/*", lambda request: seen.append(request.url))

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "pattern", "protocol": "http"}]

    dispatch_event(conn, make_before_request_event(url="http://[::1]:8080/api/orders"))

    assert seen == ["http://[::1]:8080/api/orders"]


def test_a_query_string_is_not_mistaken_for_a_glob(recwarn):
    """In a URL a '?' starts the query, which the remote end evaluates exactly."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler("https://example.com/search?q=foo", lambda request: None)

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "string", "pattern": "https://example.com/search?q=foo"}]
    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_a_glob_mixed_with_other_patterns_still_reaches_their_traffic():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(
        ["https://*.example.com/api/**", {"hostname": "cdn.example.org"}, "https://other.example.net/a?b=1"],
        lambda request: seen.append(request.url),
    )

    for index, url in enumerate(
        [
            "https://shop.example.com/api/orders",
            "https://cdn.example.org/app.js",
            "https://other.example.net/a?b=1",
            "https://other.example.net/aXb=1",
            "https://shop.example.com/static/app.js",
        ]
    ):
        dispatch_event(conn, make_before_request_event(url=url, request_id=f"req-{index}"))

    assert seen == [
        "https://shop.example.com/api/orders",
        "https://cdn.example.org/app.js",
        "https://other.example.net/a?b=1",
    ]


@pytest.mark.parametrize(
    "pattern",
    [
        {"hostname": "*.example.org"},
        {"pathname": "/api/*"},
        {"search": "q=*"},
        {"type": "pattern", "pathname": "/item?"},
    ],
)
def test_a_wildcard_component_raises_without_installing_an_intercept(pattern):
    """The browser matches components exactly, so a wildcard would never match what the caller meant."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.raises(ValueError, match="wildcard"):
        network.add_request_handler([pattern], lambda request: None)

    assert conn.commands_named("network.addIntercept") == []


def test_a_wildcard_component_raises_even_alongside_a_glob():
    network = Network(FakeDriver(FakeConnection()))

    with pytest.raises(ValueError, match="wildcard"):
        network.add_request_handler(["https://shop.example.com/api/**", {"hostname": "*.example.org"}], print)


def test_a_leading_question_mark_in_the_search_component_is_not_a_wildcard():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler([{"search": "?q=1"}], lambda request: None)

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "pattern", "search": "?q=1"}]


def test_a_pattern_without_wildcards_raises_no_deprecation_warning(recwarn):
    network = Network(FakeDriver(FakeConnection()))

    network.add_request_handler("https://api.example.com/orders", lambda request: None)

    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_url_patterns_keyword_scopes_callback_handler():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(
        callback=lambda request: None,
        url_patterns=[{"hostname": "api.tracking.com"}],
    )

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "pattern", "hostname": "api.tracking.com"}]


def test_no_patterns_means_match_everything():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: None)

    assert "urlPatterns" not in conn.commands_named("network.addIntercept")[0]["params"]


def wire_patterns(patterns):
    normalized = normalize_url_patterns(patterns)
    return None if normalized.wire is None else [pattern.as_json() for pattern in normalized.wire]


def test_normalize_url_patterns_accepts_supported_forms():
    assert wire_patterns(None) is None
    assert wire_patterns("https://example.com/") == [{"type": "string", "pattern": "https://example.com/"}]
    assert wire_patterns({"hostname": "example.com", "port": "8080"}) == [
        {"type": "pattern", "hostname": "example.com", "port": "8080"}
    ]
    # An already wire-shaped pattern passes through.
    assert wire_patterns([{"type": "string", "pattern": "https://example.com/"}]) == [
        {"type": "string", "pattern": "https://example.com/"}
    ]


def test_normalize_url_patterns_accepts_a_parsed_url():
    from urllib.parse import urlparse

    assert wire_patterns(urlparse("https://example.com/orders")) == [
        {"type": "string", "pattern": "https://example.com/orders"}
    ]


def test_invalid_url_pattern_errors_before_anything_is_sent():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.raises(ValueError, match="Unsupported URL pattern component"):
        network.add_request_handler([{"host": "example.com"}], lambda request: None)
    with pytest.raises(ValueError, match="must not be empty"):
        network.add_request_handler(callback=lambda request: None, url_patterns="")
    with pytest.raises(ValueError, match="must be a string"):
        network.add_request_handler([{"port": 8080}], lambda request: None)
    with pytest.raises(TypeError, match="must be a string or a mapping"):
        network.add_request_handler([42], lambda request: None)
    with pytest.raises(ValueError, match="'string' URL pattern takes only"):
        network.add_request_handler(
            [{"type": "string", "pattern": "https://example.com/", "hostname": "example.com"}],
            lambda request: None,
        )

    assert conn.commands == []


def test_handler_is_consulted_only_when_its_own_intercept_blocked_the_event():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler([{"hostname": "analytics.example.com"}], lambda request: seen.append("analytics"))
    network.add_request_handler([{"hostname": "api.example.com"}], lambda request: seen.append("api"))

    # The remote blocked this one on the analytics intercept's behalf only.
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1",)))

    assert seen == ["analytics"]
    # The event is still resolved exactly once, by the registry that owns it.
    assert len(conn.commands_named("network.continueRequest")) == 1


def test_blocked_event_owned_by_another_intercept_is_left_alone():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: None)
    dispatch_event(conn, make_before_request_event(intercepts=("foreign-intercept",)))

    assert conn.commands_named("network.continueRequest") == []


# --------------------------------------------------------------------------
# Dispositions, ordering and defaults
# --------------------------------------------------------------------------


def test_high_level_observer_auto_continues():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.url))
    dispatch_event(conn, make_before_request_event())

    assert seen == ["https://example.com/api/data"]
    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"] == {"request": "req-1"}


def test_later_registered_handlers_are_consulted_first():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    order = []

    network.add_request_handler(lambda request: order.append("first"))
    network.add_request_handler(lambda request: order.append("second"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert order == ["second", "first"]


def test_later_registered_handler_overrides_an_earlier_one():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.add_header("x-test", "true"))
    network.add_request_handler(lambda request: request.remove_header("x-test"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    # LIFO means the removal runs before the header is added, so it survives.
    params = conn.commands_named("network.continueRequest")[0]["params"]
    assert {"name": "x-test", "value": {"type": "string", "value": "true"}} in params["headers"]


def test_first_handler_to_settle_stops_the_chain():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append("never runs"))
    network.add_request_handler(lambda request: request.fail())
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert seen == []
    assert conn.commands_named("network.failRequest") == [
        {"method": "network.failRequest", "params": {"request": "req-1"}}
    ]
    assert conn.commands_named("network.continueRequest") == []
    assert conn.commands_named("network.provideResponse") == []


def test_submit_short_circuits_a_handler_registered_earlier():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append("shared default"))
    network.add_request_handler(lambda request: request.submit(method="PUT"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert seen == []
    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"]["method"] == "PUT"


def test_settling_twice_in_one_handler_raises():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/api", request_id="req-1")
    request = Request(commands_for(conn), params, deferred=True)

    request.fail()
    with pytest.raises(AlreadySettledError, match="already settled with 'fail'"):
        request.submit()


def test_staging_a_mutation_does_not_settle():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(dict(request.headers)))
    network.add_request_handler(lambda request: request.add_header("x-test", "true"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    # The staging handler ran first and passed the request on with its change.
    assert seen == [{"accept": "*/*", "x-test": "true"}]
    params = conn.commands_named("network.continueRequest")[0]["params"]
    assert {"name": "x-test", "value": {"type": "string", "value": "true"}} in params["headers"]


def test_respond_serializes_stub():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(
        lambda request: request.respond(200, {"content-type": "application/json"}, '{"message": "stubbed"}')
    )
    dispatch_event(conn, make_before_request_event())

    provides = conn.commands_named("network.provideResponse")
    assert len(provides) == 1
    params = provides[0]["params"]
    assert params["request"] == "req-1"
    assert params["statusCode"] == 200
    assert params["headers"] == [{"name": "content-type", "value": {"type": "string", "value": "application/json"}}]
    assert params["body"] == {"type": "string", "value": '{"message": "stubbed"}'}
    assert conn.commands_named("network.continueRequest") == []


def test_mutations_continue_with_changes():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def mutate(request):
        request.set_url(request.url.replace("http://", "https://"))
        request.set_method("POST")
        request.add_header("authorization", "Bearer token123")
        request.set_cookies([{"name": "session-id", "value": "abc123"}])
        request.set_body("payload")

    network.add_request_handler(mutate)
    dispatch_event(conn, make_before_request_event(url="http://example.com/api/data"))

    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    params = continues[0]["params"]
    assert params["url"] == "https://example.com/api/data"
    assert params["method"] == "POST"
    assert {"name": "authorization", "value": {"type": "string", "value": "Bearer token123"}} in params["headers"]
    assert params["cookies"] == [{"name": "session-id", "value": {"type": "string", "value": "abc123"}}]
    assert params["body"] == {"type": "string", "value": "payload"}


def test_submit_translates_explicit_args_to_wire_format():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/api", request_id="request-id-3")
    request = Request(commands_for(conn), params)

    request.submit(
        url="https://example.com/redirected",
        method="POST",
        headers={"x-test": "1"},
        cookies=[{"name": "sid", "value": "abc"}],
        body="payload",
    )

    sent = conn.commands_named("network.continueRequest")[0]["params"]
    assert sent["url"] == "https://example.com/redirected"
    assert sent["method"] == "POST"
    assert sent["headers"] == [{"name": "x-test", "value": {"type": "string", "value": "1"}}]
    assert sent["cookies"] == [{"name": "sid", "value": {"type": "string", "value": "abc"}}]
    assert sent["body"] == {"type": "string", "value": "payload"}


def test_submit_args_override_staged_mutations():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/api", request_id="request-id-4")
    request = Request(commands_for(conn), params)

    # A staged mutation on a different field must survive when only one field
    # is overridden by a keyword argument.
    request.set_url("https://example.com/recorded")
    request.set_method("GET")
    request.submit(method="DELETE")

    sent = conn.commands_named("network.continueRequest")[0]["params"]
    assert sent["method"] == "DELETE"
    assert sent["url"] == "https://example.com/recorded"


def test_submit_keeps_falsy_body_override():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/api", request_id="request-id-6")
    request = Request(commands_for(conn), params)

    # An empty-string body is a valid value, not "unset".
    request.submit(body="")

    sent = conn.commands_named("network.continueRequest")[0]["params"]
    assert sent["body"] == {"type": "string", "value": ""}


def test_submit_skips_data_urls():
    conn = FakeConnection()
    params = make_before_request_event(url="data:image/gif;base64,R0lGODlh", request_id="request-id-1")
    request = Request(commands_for(conn), params)

    request.submit()

    assert conn.commands == [], "network.continueRequest must not be sent for data: URLs"


def test_submit_sends_command_for_regular_urls():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/style.css", request_id="request-id-2")
    request = Request(commands_for(conn), params)

    request.submit()

    assert len(conn.commands) == 1
    assert conn.commands[0]["method"] == "network.continueRequest"
    assert conn.commands[0]["params"]["request"] == "request-id-2"


def test_submit_redirecting_to_a_data_url_still_continues_the_request():
    """The data-URL skip is about the intercepted URL, not the replacement one.

    Otherwise the blocked HTTP request never receives network.continueRequest.
    """
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/style.css", request_id="request-id-3")
    request = Request(commands_for(conn), params)

    request.submit(url="data:text/css,body{}")

    assert [c["method"] for c in conn.commands] == ["network.continueRequest"]
    assert conn.commands[0]["params"]["url"] == "data:text/css,body{}"


def test_data_url_requests_are_not_continued():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: None)
    dispatch_event(conn, make_before_request_event(url="data:image/gif;base64,R0lGODlh"))

    assert conn.commands_named("network.continueRequest") == []


# --------------------------------------------------------------------------
# Handler faults
# --------------------------------------------------------------------------


def test_handler_exception_fails_the_request_and_surfaces_to_the_user():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    def broken(request):
        raise RuntimeError("boom")

    network.add_request_handler(lambda request: seen.append("never runs"))
    network.add_request_handler(broken)
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    # The chain stopped, the request was failed on the wire, and nothing was sent.
    assert seen == []
    assert len(conn.commands_named("network.failRequest")) == 1
    assert conn.commands_named("network.continueRequest") == []

    # The exception is not swallowed: it surfaces at the next network call.
    with pytest.raises(RuntimeError, match="boom"):
        network.clear_request_handlers()


def test_handler_exception_is_recorded_before_the_request_is_failed():
    """The error must be recorded before the request is failed.

    Failing the request unblocks the browser, so the user's navigation can raise
    and call back into driver.network. Recording the error after that would race
    the very call meant to surface it.
    """
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    recorded_when_failed = []

    original_send_cmd = conn.send_cmd

    def spy(method, params):
        result = original_send_cmd(method, params)
        if method == "network.failRequest":
            recorded_when_failed.append(list(network._handler_errors))
        return result

    conn.send_cmd = spy

    def broken(request):
        raise RuntimeError("boom")

    network.add_request_handler(broken)
    dispatch_event(conn, make_before_request_event())

    assert len(recorded_when_failed) == 1, "network.failRequest was not sent"
    assert [type(exc) for exc in recorded_when_failed[0]] == [RuntimeError], (
        "The handler's exception must already be recorded when the request is failed"
    )


def test_every_handler_exception_surfaces_one_call_at_a_time():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def broken(request):
        raise RuntimeError(request.url)

    network.add_request_handler(broken)
    dispatch_event(conn, make_before_request_event(url="https://example.com/first", request_id="req-1"))
    dispatch_event(conn, make_before_request_event(url="https://example.com/second", request_id="req-2"))

    with pytest.raises(RuntimeError, match="first"):
        network.add_extra_header("x-a", "1")
    with pytest.raises(RuntimeError, match="second"):
        network.add_extra_header("x-a", "1")
    network.add_extra_header("x-a", "1")


@pytest.mark.parametrize(
    "call",
    [
        lambda network: network.add_extra_header("x-a", "1"),
        lambda network: network.remove_extra_header("x-a"),
        lambda network: network.clear_extra_headers(),
    ],
    ids=["add_extra_header", "remove_extra_header", "clear_extra_headers"],
)
def test_extra_header_methods_surface_handler_exceptions(call):
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def broken(request):
        raise RuntimeError("boom")

    network.add_request_handler(broken)
    dispatch_event(conn, make_before_request_event())

    with pytest.raises(RuntimeError, match="boom"):
        call(network)


def test_handler_exception_discards_staged_mutations():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def stage_then_raise(request):
        request.add_header("x-test", "true")
        raise RuntimeError("boom")

    network.add_request_handler(stage_then_raise)
    dispatch_event(conn, make_before_request_event())

    assert conn.commands_named("network.continueRequest") == []
    assert conn.commands_named("network.failRequest") == [
        {"method": "network.failRequest", "params": {"request": "req-1"}}
    ]


def test_response_handler_exception_fails_the_response():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def broken(response):
        raise RuntimeError("boom")

    network.add_response_handler(broken)
    dispatch_event(conn, make_response_started_event())

    assert conn.commands_named("network.continueResponse") == []
    assert len(conn.commands_named("network.failRequest")) == 1
    with pytest.raises(RuntimeError, match="boom"):
        network.clear_response_handlers()


def test_auth_handler_exception_cancels_the_challenge():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def broken(auth):
        raise RuntimeError("boom")

    network.add_authentication_handler(broken)
    dispatch_event(conn, make_auth_required_event())

    continues = conn.commands_named("network.continueWithAuth")
    assert len(continues) == 1
    assert continues[0]["params"]["action"] == "cancel"
    with pytest.raises(RuntimeError, match="boom"):
        network.clear_authentication_handlers()


# --------------------------------------------------------------------------
# Return values and original values
# --------------------------------------------------------------------------


def test_handler_return_value_is_ignored():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: "this value is ignored")
    dispatch_event(conn, make_before_request_event())

    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"] == {"request": "req-1"}


def test_handler_can_read_the_original_event_value():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = {}

    def inspect(request):
        seen["staged"] = dict(request.headers)
        seen["original"] = dict(request.original.headers)

    network.add_request_handler(inspect)
    network.add_request_handler(lambda request: request.add_header("x-test", "true"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert seen["staged"] == {"accept": "*/*", "x-test": "true"}
    assert seen["original"] == {"accept": "*/*"}


def test_the_original_event_value_is_read_only():
    request = Request(commands_for(FakeConnection()), make_before_request_event())

    with pytest.raises(AttributeError, match="read-only"):
        request.original.url = "https://elsewhere.example.com/"


def test_mutating_a_container_from_the_original_event_does_not_change_it():
    request = Request(commands_for(FakeConnection()), make_before_request_event())

    request.original.headers["x-test"] = "true"
    request.original.cookies[0]["value"] = "tampered"
    request.original.cookies.append({"name": "extra"})

    assert request.original.headers == {"accept": "*/*"}
    assert len(request.original.cookies) == 1
    assert request.original.cookies[0]["value"] != "tampered"


def test_response_handler_can_read_the_original_event_value():
    response = Response(commands_for(FakeConnection()), make_response_started_event())

    response.set_status(503)
    assert response.status == 503
    assert response.original.status == 200


# --------------------------------------------------------------------------
# Body collection
# --------------------------------------------------------------------------


def test_body_is_none_unless_the_handler_opted_in():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.body))
    dispatch_event(conn, make_before_request_event())

    assert seen == [None]
    assert conn.commands_named("network.addDataCollector") == []
    assert conn.commands_named("network.getData") == []


def test_collect_body_installs_a_collector_and_reads_the_body():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.body), collect_body=True)

    collectors = conn.commands_named("network.addDataCollector")
    assert len(collectors) == 1
    assert collectors[0]["params"]["dataTypes"] == ["request"]
    assert collectors[0]["params"]["maxEncodedDataSize"] > 0

    dispatch_event(conn, make_before_request_event(method="POST", body_size=14))

    assert seen == ["collected body"]
    get_data = conn.commands_named("network.getData")[0]["params"]
    assert get_data == {
        "dataType": "request",
        "collector": "collector-1",
        "disown": False,
        "request": "req-1",
    }


@pytest.mark.parametrize("browser_name", ["chrome", "MicrosoftEdge"])
def test_collect_body_skips_the_fetch_for_a_navigation_in_chromium(browser_name):
    """ChromeDriver never answers network.getData for a blocked navigation, which would hold the page."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn, browser_name=browser_name))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.body), collect_body=True)
    dispatch_event(conn, make_before_request_event(method="POST", body_size=11, navigation="nav-1"))

    assert seen == [None]
    assert conn.commands_named("network.getData") == []


def test_collect_body_reads_a_navigation_body_outside_chromium():
    conn = FakeConnection()
    network = Network(FakeDriver(conn, browser_name="firefox"))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.body), collect_body=True)
    dispatch_event(conn, make_before_request_event(method="POST", body_size=11, navigation="nav-1"))

    assert seen == ["collected body"]


def test_collect_body_asks_for_a_bodyless_request_that_is_not_a_navigation():
    """The browser answers at once when there is no body, so a reported size of zero is not trusted."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn, browser_name="chrome"))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.body), collect_body=True)
    dispatch_event(conn, make_before_request_event(body_size=0))

    assert len(conn.commands_named("network.getData")) == 1


def test_a_collected_body_is_not_visible_to_a_handler_that_did_not_opt_in():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = {}

    network.add_request_handler(lambda request: seen.setdefault("not_opted_in", request.body))
    network.add_request_handler(lambda request: seen.setdefault("opted_in", request.body), collect_body=True)
    dispatch_event(
        conn,
        make_before_request_event(method="POST", body_size=14, intercepts=("intercept-1", "intercept-2")),
    )

    assert seen == {"opted_in": "collected body", "not_opted_in": None}


def test_a_staged_body_is_visible_to_every_later_handler():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.body))
    network.add_request_handler(lambda request: request.set_body("staged"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert seen == ["staged"]


def test_the_collector_is_installed_before_the_intercept():
    """A request the intercept pauses before a collector exists has no body to read."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: None, collect_body=True)

    installed = [c["method"] for c in conn.commands if c["method"].startswith("network.add")]
    assert installed == ["network.addDataCollector", "network.addIntercept"]


def test_a_failed_collector_install_adds_no_intercept():
    conn = FakeConnection(fail_methods={"network.addDataCollector"})
    network = Network(FakeDriver(conn))

    with pytest.raises(RuntimeError, match="addDataCollector"):
        network.add_request_handler(lambda request: None, collect_body=True)

    assert conn.commands_named("network.addIntercept") == []
    assert len(conn.commands_named("session.unsubscribe")) == 1
    assert [callback_id for callback_id, _ in conn.removed_callbacks] == [conn.added_callbacks[0][0]]


def test_a_failed_intercept_install_removes_the_collector_it_left_behind():
    conn = FakeConnection(fail_methods={"network.addIntercept"})
    network = Network(FakeDriver(conn))

    with pytest.raises(RuntimeError, match="addIntercept"):
        network.add_request_handler(lambda request: None, collect_body=True)

    assert conn.commands_named("network.removeDataCollector") == [
        {"method": "network.removeDataCollector", "params": {"collector": "collector-1"}}
    ]
    assert len(conn.commands_named("session.unsubscribe")) == 1


@pytest.mark.parametrize("read_inside", [True, False])
def test_a_request_kept_after_its_handler_returns_cannot_read_the_collected_body(read_inside):
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    kept = []

    def keep(request):
        if read_inside:
            assert request.body == "collected body"
        kept.append(request)

    network.add_request_handler(keep, collect_body=True)
    dispatch_event(conn, make_before_request_event(method="POST", body_size=14))
    fetches = len(conn.commands_named("network.getData"))

    assert kept[0].body is None
    assert len(conn.commands_named("network.getData")) == fetches


def test_removal_can_be_retried_after_the_collector_fails_to_uninstall():
    conn = FakeConnection(fail_methods={"network.removeDataCollector"})
    network = Network(FakeDriver(conn))
    seen = []
    handle = network.add_request_handler(lambda request: seen.append(request.url), collect_body=True)

    with pytest.raises(RuntimeError, match="removeDataCollector"):
        network.remove_request_handler(handle)

    # Its intercept is gone, so a half-removed handler must not start seeing
    # events blocked on someone else's behalf.
    network.add_request_handler(lambda request: None)
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-2",)))
    assert seen == []

    conn.fail_methods.clear()
    network.remove_request_handler(handle)

    # The intercept is removed once; only the collector removal is retried.
    assert len(conn.commands_named("network.removeIntercept")) == 1
    assert len(conn.commands_named("network.removeDataCollector")) == 2
    with pytest.raises(ValueError, match="not found"):
        network.remove_request_handler(handle)


def test_removing_a_body_collecting_handler_removes_the_collector():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_request_handler(lambda request: None, collect_body=True)
    network.remove_request_handler(handle)

    assert conn.commands_named("network.removeDataCollector") == [
        {"method": "network.removeDataCollector", "params": {"collector": "collector-1"}}
    ]


def test_response_handlers_cannot_collect_a_body():
    network = Network(FakeDriver(FakeConnection()))

    with pytest.raises(ValueError, match="only request bodies are collected"):
        network._response_handlers.add_handler(None, lambda response: None, collect_body=True)


# --------------------------------------------------------------------------
# Scoping
# --------------------------------------------------------------------------


def test_an_unscoped_handler_applies_to_every_window():
    conn = FakeConnection()
    network = Network(FakeDriver(conn, "window-1"))

    with warnings.catch_warnings():
        warnings.simplefilter("error")
        network.add_request_handler(lambda request: None)

    assert "contexts" not in conn.commands_named("network.addIntercept")[0]["params"]


def test_a_window_handle_scopes_the_intercept():
    conn = FakeConnection()
    network = Network(FakeDriver(conn, "window-1"))

    network.add_request_handler(lambda request: None, window_handle="other-tab")

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["contexts"] == ["other-tab"]


def test_a_user_context_scopes_the_handler_without_naming_contexts():
    conn = FakeConnection()
    network = Network(FakeDriver(conn, "window-1"))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.url), user_context="isolated")

    # network.addIntercept cannot express a user context, so the intercept is
    # not narrowed and the scope is applied when the event arrives.
    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert "contexts" not in params

    dispatch_event(conn, make_before_request_event(user_context="default"))
    assert seen == []
    # An event outside the scope is still resolved rather than left blocked.
    assert len(conn.commands_named("network.continueRequest")) == 1

    dispatch_event(conn, make_before_request_event(user_context="isolated", request_id="req-2"))
    assert seen == ["https://example.com/api/data"]


def test_an_event_without_a_user_context_is_logged_for_a_user_context_handler(caplog):
    conn = FakeConnection()
    network = Network(FakeDriver(conn, "window-1"))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.url), user_context="isolated")
    with caplog.at_level("WARNING"):
        dispatch_event(conn, make_before_request_event(user_context=None))

    assert seen == []
    assert "did not report a user context" in caplog.text
    assert len(conn.commands_named("network.continueRequest")) == 1


def test_a_window_handle_and_a_user_context_together_are_rejected():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.raises(ValueError, match="never both"):
        network.add_request_handler(lambda request: None, window_handle="w", user_context="u")

    assert conn.commands == []


def test_handlers_with_different_scopes_coexist():
    conn = FakeConnection()
    network = Network(FakeDriver(conn, "window-1"))
    seen = []

    network.add_request_handler(lambda request: seen.append("broad"), user_context="isolated")
    network.add_request_handler(lambda request: seen.append("narrow"), user_context="other")
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2"), user_context="isolated"))

    assert seen == ["broad"]


# --------------------------------------------------------------------------
# Responses
# --------------------------------------------------------------------------


def test_request_parses_event_properties():
    request = Request(commands_for(FakeConnection()), make_before_request_event())

    assert request.url == "https://example.com/api/data"
    assert request.method == "GET"
    assert request.headers == {"accept": "*/*"}
    assert request.cookies[0]["name"] == "sid"
    assert request.cookies[0]["value"] == "abc"
    assert request.resource_type == "document"
    assert request.body is None


def test_response_parses_event_properties():
    response = Response(commands_for(FakeConnection()), make_response_started_event())

    assert response.url == "https://example.com/api/data"
    assert response.status == 200
    assert response.reason_phrase == "OK"
    assert response.headers == {"content-type": "text/html"}
    assert response.mime_type == "text/html"
    assert response.cookies == []
    assert response.body is None


def test_response_observer_auto_continues():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_response_handler(lambda response: seen.append((response.url, response.status)))
    dispatch_event(conn, make_response_started_event())

    assert seen == [("https://example.com/api/data", 200)]
    continues = conn.commands_named("network.continueResponse")
    assert len(continues) == 1
    assert continues[0]["params"] == {"request": "req-1"}
    intercept_params = conn.commands_named("network.addIntercept")[0]["params"]
    assert intercept_params["phases"] == ["responseStarted"]
    assert "urlPatterns" not in intercept_params


def test_response_mutations_continue_with_changes():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def mutate(response):
        response.add_header("x-modified", "true")
        response.set_status(204, reason_phrase="No Content")
        response.set_cookies([{"name": "session-id", "value": "abc123", "http_only": True, "path": "/"}])

    network.add_response_handler(mutate)
    dispatch_event(conn, make_response_started_event())

    continues = conn.commands_named("network.continueResponse")
    assert len(continues) == 1
    params = continues[0]["params"]
    assert params["statusCode"] == 204
    assert params["reasonPhrase"] == "No Content"
    assert {"name": "x-modified", "value": {"type": "string", "value": "true"}} in params["headers"]
    assert params["cookies"] == [
        {"name": "session-id", "value": {"type": "string", "value": "abc123"}, "httpOnly": True, "path": "/"}
    ]
    assert conn.commands_named("network.provideResponse") == []


def test_response_submit_with_a_body_uses_provide_response():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.submit(body="replacement body"))
    dispatch_event(conn, make_response_started_event())

    provides = conn.commands_named("network.provideResponse")
    assert len(provides) == 1
    params = provides[0]["params"]
    assert params["request"] == "req-1"
    assert params["body"] == {"type": "string", "value": "replacement body"}
    # The original status and headers are carried over with the new body.
    assert params["statusCode"] == 200
    assert params["headers"] == [{"name": "content-type", "value": {"type": "string", "value": "text/html"}}]
    assert conn.commands_named("network.continueResponse") == []


def test_response_submit_without_a_body_uses_continue_response():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.submit(status=503))
    dispatch_event(conn, make_response_started_event())

    assert conn.commands_named("network.provideResponse") == []
    continues = conn.commands_named("network.continueResponse")
    assert len(continues) == 1
    assert continues[0]["params"]["statusCode"] == 503


def test_response_body_mutation_uses_provide_response():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.set_body("replacement body"))
    dispatch_event(conn, make_response_started_event())

    provides = conn.commands_named("network.provideResponse")
    assert len(provides) == 1
    assert provides[0]["params"]["body"] == {"type": "string", "value": "replacement body"}
    assert conn.commands_named("network.continueResponse") == []


def test_response_body_and_header_mutations_provide_mutated_values():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def mutate(response):
        response.set_status(503)
        response.set_headers({"content-type": "application/json"})
        response.set_body('{"error": "maintenance"}')

    network.add_response_handler(mutate)
    dispatch_event(conn, make_response_started_event())

    params = conn.commands_named("network.provideResponse")[0]["params"]
    assert params["statusCode"] == 503
    assert params["headers"] == [{"name": "content-type", "value": {"type": "string", "value": "application/json"}}]
    assert params["body"] == {"type": "string", "value": '{"error": "maintenance"}'}


def test_response_fail_settles_the_event():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.fail())
    dispatch_event(conn, make_response_started_event())

    assert conn.commands_named("network.failRequest") == [
        {"method": "network.failRequest", "params": {"request": "req-1"}}
    ]
    assert conn.commands_named("network.continueResponse") == []


def test_later_response_handlers_see_earlier_mutations():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_response_handler(lambda response: seen.append(dict(response.headers)))
    network.add_response_handler(lambda response: response.set_headers({"x-first": "1"}))
    dispatch_event(conn, make_response_started_event(intercepts=("intercept-1", "intercept-2")))

    assert seen == [{"x-first": "1"}]
    assert len(conn.commands_named("network.continueResponse")) == 1


def test_blocked_response_owned_by_another_intercept_is_left_alone():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: None)
    dispatch_event(conn, make_response_started_event(intercepts=("foreign-intercept",)))

    assert conn.commands_named("network.continueResponse") == []


def test_add_response_handler_requires_callable():
    network = Network(FakeDriver(FakeConnection()))

    with pytest.raises(TypeError, match="callable"):
        network.add_response_handler([{"hostname": "example.com"}], "not-a-callback")


def test_remove_response_handler_removes_intercept_and_subscription():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_response_handler(lambda response: None)
    network.remove_response_handler(handle)

    assert conn.commands_named("network.removeIntercept") == [
        {"method": "network.removeIntercept", "params": {"intercept": "intercept-1"}}
    ]
    assert conn.commands_named("session.unsubscribe") == [
        {"method": "session.unsubscribe", "params": {"subscriptions": ["subscription-1"]}}
    ]
    with pytest.raises(ValueError, match=r"Response handler .* not found"):
        network.remove_response_handler(handle)


def test_clear_response_handlers_clears_only_response_handlers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(("request", request.url)))
    network.add_response_handler(lambda response: seen.append(("response", response.url)))
    network.clear_response_handlers()

    # Only the response handler's intercept (intercept-2) is removed.
    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-2"}

    dispatch_event_to(conn, make_before_request_event(), "network.beforeRequestSent")
    assert seen == [("request", "https://example.com/api/data")]


def test_clear_request_handlers_preserves_response_handlers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(("request", request.url)))
    network.add_response_handler(lambda response: seen.append(("response", response.url)))
    network.clear_request_handlers()

    # The request handler's intercept is removed; the response handler's stays.
    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-1"}

    # The response registry resubscribed after the event-handler sweep and
    # still observes and resolves responses.
    dispatch_event_to(conn, make_response_started_event(intercepts=("intercept-2",)), "network.responseStarted")
    assert seen == [("response", "https://example.com/api/data")]
    assert len(conn.commands_named("network.continueResponse")) == 1


def test_body_mutation_falls_back_to_continue_when_provide_response_unsupported():
    conn = FakeConnection(fail_methods=["network.provideResponse"])
    network = Network(FakeDriver(conn))

    def mutate(response):
        response.set_headers({"x-modified": "true"})
        response.set_body("replacement body")

    network.add_response_handler(mutate)
    dispatch_event(conn, make_response_started_event())

    # provideResponse was attempted, failed, and the response was continued
    # with the remaining mutations instead of staying blocked.
    assert len(conn.commands_named("network.provideResponse")) == 1
    continues = conn.commands_named("network.continueResponse")
    assert len(continues) == 1
    assert continues[0]["params"]["headers"] == [{"name": "x-modified", "value": {"type": "string", "value": "true"}}]


def test_data_url_responses_are_not_continued():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: None)
    dispatch_event(conn, make_response_started_event(url="data:image/gif;base64,R0lGODlh"))

    assert conn.commands_named("network.continueResponse") == []


# --------------------------------------------------------------------------
# Authentication
# --------------------------------------------------------------------------


def test_authentication_request_parses_event_properties():
    request = AuthenticationRequest(commands_for(FakeConnection()), make_auth_required_event())

    assert request.url == "https://secure.example.com/api/data"
    assert request.realm == "secure-area"
    assert request.scheme == "basic"
    assert request.challenges == [{"scheme": "basic", "realm": "secure-area"}]


def test_auth_observer_continues_with_default():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_authentication_handler(lambda auth: seen.append((auth.url, auth.realm)))
    dispatch_event(conn, make_auth_required_event())

    assert seen == [("https://secure.example.com/api/data", "secure-area")]
    continues = conn.commands_named("network.continueWithAuth")
    assert len(continues) == 1
    assert continues[0]["params"] == {"request": "req-1", "action": "default"}


def test_authenticate_sends_credentials():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_authentication_handler(lambda auth: auth.authenticate("user", "secret"))
    dispatch_event(conn, make_auth_required_event())

    continues = conn.commands_named("network.continueWithAuth")
    assert len(continues) == 1
    assert continues[0]["params"] == {
        "request": "req-1",
        "action": "provideCredentials",
        "credentials": {"type": "password", "username": "user", "password": "secret"},
    }


def test_cancel_sends_cancel_action():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_authentication_handler(lambda auth: auth.cancel())
    dispatch_event(conn, make_auth_required_event())

    continues = conn.commands_named("network.continueWithAuth")
    assert len(continues) == 1
    assert continues[0]["params"] == {"request": "req-1", "action": "cancel"}


def test_the_last_registered_auth_handler_settles_the_challenge():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_authentication_handler(lambda auth: auth.authenticate("first", "pw1"))
    network.add_authentication_handler(lambda auth: auth.cancel())
    dispatch_event(conn, make_auth_required_event(intercepts=("intercept-1", "intercept-2")))

    continues = conn.commands_named("network.continueWithAuth")
    assert len(continues) == 1
    assert continues[0]["params"] == {"request": "req-1", "action": "cancel"}


def test_settling_an_auth_challenge_twice_raises():
    challenge = AuthenticationRequest(commands_for(FakeConnection()), make_auth_required_event(), deferred=True)

    challenge.cancel()
    with pytest.raises(AlreadySettledError, match="already settled with 'cancel'"):
        challenge.authenticate("user", "secret")


def test_auth_intercept_uses_auth_required_phase():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_authentication_handler([{"hostname": "secure.example.com"}], lambda auth: None)

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["phases"] == ["authRequired"]
    assert params["urlPatterns"] == [{"type": "pattern", "hostname": "secure.example.com"}]


def test_blocked_auth_event_owned_by_another_intercept_is_left_alone():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_authentication_handler(lambda auth: None)
    dispatch_event(conn, make_auth_required_event(intercepts=("foreign-intercept",)))

    assert conn.commands_named("network.continueWithAuth") == []


def test_add_authentication_handler_requires_callable():
    network = Network(FakeDriver(FakeConnection()))

    with pytest.raises(TypeError, match="callable"):
        network.add_authentication_handler([{"hostname": "example.com"}], "not-a-callback")


def test_remove_authentication_handler_removes_intercept_and_subscription():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_authentication_handler(lambda auth: None)
    network.remove_authentication_handler(handle)

    assert conn.commands_named("network.removeIntercept") == [
        {"method": "network.removeIntercept", "params": {"intercept": "intercept-1"}}
    ]
    assert conn.commands_named("session.unsubscribe") == [
        {"method": "session.unsubscribe", "params": {"subscriptions": ["subscription-1"]}}
    ]
    with pytest.raises(ValueError, match=r"Authentication handler .* not found"):
        network.remove_authentication_handler(handle)


def test_clear_authentication_handlers_clears_only_authentication_handlers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(("request", request.url)))
    network.add_authentication_handler(lambda auth: seen.append(("auth", auth.url)))
    network.clear_authentication_handlers()

    # Only the authentication handler's intercept (intercept-2) is removed.
    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-2"}

    dispatch_event_to(conn, make_before_request_event(), "network.beforeRequestSent")
    assert seen == [("request", "https://example.com/api/data")]


def test_clear_request_handlers_preserves_authentication_handlers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(("request", request.url)))
    network.add_authentication_handler(lambda auth: seen.append(("auth", auth.url)))
    network.clear_request_handlers()

    # The request handler's intercept is removed; the auth handler's stays.
    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-1"}

    # The auth registry resubscribed after the event-handler sweep and still
    # observes and resolves challenges.
    dispatch_event_to(conn, make_auth_required_event(intercepts=("intercept-2",)), "network.authRequired")
    assert seen == [("auth", "https://secure.example.com/api/data")]
    assert len(conn.commands_named("network.continueWithAuth")) == 1


# --------------------------------------------------------------------------
# Extra headers
# --------------------------------------------------------------------------


def test_add_extra_header_injects_into_continued_requests():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    dispatch_event(conn, make_before_request_event())

    intercept_params = conn.commands_named("network.addIntercept")[0]["params"]
    assert intercept_params == {"phases": ["beforeRequestSent"]}
    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"]["headers"] == [
        {"name": "accept", "value": {"type": "string", "value": "*/*"}},
        {"name": "x-test", "value": {"type": "string", "value": "value"}},
    ]


def test_extra_header_replaces_existing_header_case_insensitively():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("Accept", "application/json")
    dispatch_event(conn, make_before_request_event())

    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"]["headers"] == [
        {"name": "accept", "value": {"type": "string", "value": "application/json"}}
    ]


def test_extra_headers_compose_with_request_handlers_in_one_continue():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    network.add_request_handler(lambda request: request.set_method("POST"))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"]["method"] == "POST"
    assert {"name": "x-test", "value": {"type": "string", "value": "value"}} in continues[0]["params"]["headers"]


def test_extra_headers_not_applied_to_failed_requests():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    network.add_request_handler(lambda request: request.fail())
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert conn.commands_named("network.continueRequest") == []
    assert len(conn.commands_named("network.failRequest")) == 1


def test_extra_headers_not_applied_to_stubbed_responses():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    network.add_request_handler(lambda request: request.respond(204, {"x-stub": "true"}))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    assert conn.commands_named("network.continueRequest") == []
    provides = conn.commands_named("network.provideResponse")
    assert len(provides) == 1
    assert provides[0]["params"]["headers"] == [{"name": "x-stub", "value": {"type": "string", "value": "true"}}]


def test_remove_extra_header_stops_injection_and_removes_intercept():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    network.remove_extra_header("X-Test")

    assert conn.commands_named("network.removeIntercept") == [
        {"method": "network.removeIntercept", "params": {"intercept": "intercept-1"}}
    ]
    assert conn.commands_named("session.unsubscribe") == [
        {"method": "session.unsubscribe", "params": {"subscriptions": ["subscription-1"]}}
    ]
    with pytest.raises(ValueError, match=r"Extra header .* not found"):
        network.remove_extra_header("x-test")


def test_clear_extra_headers_removes_intercept():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-one", "1")
    network.add_extra_header("x-two", "2")
    network.clear_extra_headers()

    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-1"}
    assert network._intercept_ids() == set()


def test_clear_request_handlers_preserves_extra_headers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    network.add_request_handler(lambda request: None)
    network.clear_request_handlers()

    # The user handler's intercept is removed; the extra-headers one stays.
    removed = {c["params"]["intercept"] for c in conn.commands_named("network.removeIntercept")}
    assert removed == {"intercept-2"}

    # The registry resubscribed after the event-handler sweep and still
    # merges the extra headers into continued requests.
    dispatch_event_to(conn, make_before_request_event(), "network.beforeRequestSent")
    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert {"name": "x-test", "value": {"type": "string", "value": "value"}} in continues[0]["params"]["headers"]


# --------------------------------------------------------------------------
# Deprecated surfaces
# --------------------------------------------------------------------------


def test_provide_response_is_a_deprecated_alias_for_respond():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/api", request_id="req-1")
    request = Request(commands_for(conn), params)

    with pytest.warns(DeprecationWarning, match="use respond instead"):
        request.provide_response(204)

    assert conn.commands_named("network.provideResponse")[0]["params"]["statusCode"] == 204


def test_continue_request_is_a_deprecated_alias_for_submit():
    conn = FakeConnection()
    params = make_before_request_event(url="https://example.com/api", request_id="req-1")
    request = Request(commands_for(conn), params)

    with pytest.warns(DeprecationWarning, match="use submit instead"):
        request.continue_request(method="POST")

    assert conn.commands_named("network.continueRequest")[0]["params"]["method"] == "POST"


def test_continue_response_is_a_deprecated_alias_for_submit():
    conn = FakeConnection()
    response = Response(commands_for(conn), make_response_started_event(url="https://example.com/api"))

    with pytest.warns(DeprecationWarning, match="use submit instead"):
        response.continue_response(status=503, reason_phrase="Service Unavailable", headers={"x-test": "1"})

    sent = conn.commands_named("network.continueResponse")[0]["params"]
    assert sent["statusCode"] == 503
    assert sent["reasonPhrase"] == "Service Unavailable"
    assert sent["headers"] == [{"name": "x-test", "value": {"type": "string", "value": "1"}}]


def test_provide_credentials_is_a_deprecated_alias_for_authenticate():
    conn = FakeConnection()
    challenge = AuthenticationRequest(commands_for(conn), make_auth_required_event())

    with pytest.warns(DeprecationWarning, match="use authenticate instead"):
        challenge.provide_credentials("user", "secret")

    assert conn.commands_named("network.continueWithAuth")[0]["params"]["action"] == "provideCredentials"


def test_add_auth_handler_is_deprecated():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.warns(DeprecationWarning, match="use add_authentication instead"):
        network.add_auth_handler("user", "secret")


def test_phase_based_add_request_handler_is_deprecated_but_works():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.warns(DeprecationWarning, match="phase-based"):
        callback_id = network.add_request_handler("before_request_sent", lambda request: None)
    network.remove_request_handler("before_request_sent", callback_id)

    assert callback_id == 1
    assert conn.added_callbacks[0][1] == "network.beforeRequestSent"
    assert conn.removed_callbacks[0] == (1, "network.beforeRequestSent")
    assert conn.commands == [
        {"method": "network.addIntercept", "params": {"phases": ["beforeRequestSent"]}},
        {"method": "session.subscribe", "params": {"events": ["network.beforeRequestSent"]}},
        {"method": "session.unsubscribe", "params": {"subscriptions": ["subscription-1"]}},
        {"method": "network.removeIntercept", "params": {"intercept": "intercept-1"}},
    ]


def test_add_request_handler_rejects_unsupported_alias():
    network = Network(FakeDriver(FakeConnection()))

    with (
        pytest.warns(DeprecationWarning, match="phase-based"),
        pytest.raises(ValueError, match="Unsupported request handler event"),
    ):
        network.add_request_handler("response_started", lambda request: None)


def test_protocol_members_are_deprecated_and_still_reachable():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.warns(DeprecationWarning, match="driver.network.remove_intercept is deprecated"):
        remove_intercept = network.remove_intercept

    assert callable(remove_intercept)


def test_an_unknown_attribute_is_not_forwarded():
    network = Network(FakeDriver(FakeConnection()))

    with pytest.raises(AttributeError, match="no attribute 'add_intercepts'"):
        _ = network.add_intercepts


def test_intercepts_is_deprecated_and_lists_the_handlers_intercepts():
    network = Network(FakeDriver(FakeConnection()))
    network.add_request_handler(lambda request: None)
    network.add_response_handler(lambda response: None)

    with pytest.warns(DeprecationWarning, match="intercepts is deprecated"):
        assert network.intercepts == ["intercept-1", "intercept-2"]


# --------------------------------------------------------------------------
# Registration failures and races
# --------------------------------------------------------------------------


def test_a_failed_subscription_installs_no_intercept():
    """An intercept with no subscription would block requests nothing resolves."""
    conn = FakeConnection(fail_methods={"session.subscribe"})
    network = Network(FakeDriver(conn))

    with pytest.raises(RuntimeError, match=r"session\.subscribe"):
        network.add_request_handler(lambda request: None)
    with pytest.raises(RuntimeError, match=r"session\.subscribe"):
        network.add_extra_header("x-test", "value")

    assert conn.commands_named("network.addIntercept") == []


@pytest.mark.parametrize(
    "register",
    [
        lambda network: network.add_request_handler(lambda request: None),
        lambda network: network.add_extra_header("x-test", "value"),
    ],
    ids=["add_request_handler", "add_extra_header"],
)
def test_a_failed_intercept_install_releases_the_subscription(register):
    conn = FakeConnection(fail_methods={"network.addIntercept"})
    network = Network(FakeDriver(conn))

    with pytest.raises(RuntimeError, match="addIntercept"):
        register(network)

    assert len(conn.commands_named("session.unsubscribe")) == 1
    assert len(conn.removed_callbacks) == 1


def test_a_request_paused_while_its_handler_registers_is_still_resolved():
    """The new intercept can pause a request before add_request_handler returns."""

    class RacingConnection(FakeConnection):
        racer = None

        def _reply(self, payload):
            response = super()._reply(payload)
            if payload["method"] == "network.addIntercept":
                event = make_before_request_event(intercepts=(response["intercept"],))
                self.racer = threading.Thread(target=dispatch_event, args=(self, event))
                self.racer.start()
                # Give the event thread every chance to classify the request
                # before the handler is recorded.
                self.racer.join(timeout=0.2)
            return response

    conn = RacingConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(lambda request: seen.append(request.url))
    conn.racer.join(timeout=5)

    assert seen == ["https://example.com/api/data"]
    assert len(conn.commands_named("network.continueRequest")) == 1


# --------------------------------------------------------------------------
# Rejected resolution commands
# --------------------------------------------------------------------------


def test_a_rejected_continue_fails_the_request_and_surfaces_the_error():
    conn = FakeConnection(fail_methods={"network.continueRequest"})
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.set_method("BREW"))
    dispatch_event(conn, make_before_request_event())

    assert conn.commands_named("network.failRequest") == [
        {"method": "network.failRequest", "params": {"request": "req-1"}}
    ]
    with pytest.raises(RuntimeError, match="continueRequest"):
        network.clear_request_handlers()


def test_a_rejected_request_submit_fails_the_request_instead_of_leaving_it_blocked():
    conn = FakeConnection(fail_methods={"network.continueRequest"})
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.submit(method="BREW"))
    dispatch_event(conn, make_before_request_event())

    assert [c["params"]["request"] for c in conn.commands_named("network.failRequest")] == ["req-1"]
    with pytest.raises(RuntimeError, match="continueRequest"):
        network.clear_request_handlers()


def test_a_rejected_response_submit_fails_the_response_instead_of_leaving_it_blocked():
    conn = FakeConnection(fail_methods={"network.continueResponse"})
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.submit(status=204))
    dispatch_event(conn, make_response_started_event())

    assert [c["params"]["request"] for c in conn.commands_named("network.failRequest")] == ["req-1"]
    with pytest.raises(RuntimeError, match="continueResponse"):
        network.clear_response_handlers()


def test_an_accepted_submit_is_not_sent_again():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.submit())
    dispatch_event(conn, make_before_request_event())

    assert len(conn.commands_named("network.continueRequest")) == 1


# --------------------------------------------------------------------------
# Extra headers and explicit submission
# --------------------------------------------------------------------------


def test_extra_headers_reach_a_request_a_handler_submits():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_extra_header("x-test", "value")
    network.add_request_handler(lambda request: request.submit(headers={"x-own": "1"}))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-1", "intercept-2")))

    continues = conn.commands_named("network.continueRequest")
    assert len(continues) == 1
    assert continues[0]["params"]["headers"] == [
        {"name": "x-own", "value": {"type": "string", "value": "1"}},
        {"name": "x-test", "value": {"type": "string", "value": "value"}},
    ]


# --------------------------------------------------------------------------
# Response body replacement keeps the headers it should
# --------------------------------------------------------------------------


def test_replacing_a_response_body_keeps_repeated_headers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    headers = [
        {"name": "set-cookie", "value": {"type": "string", "value": "a=1"}},
        {"name": "set-cookie", "value": {"type": "string", "value": "b=2"}},
    ]
    event = make_response_started_event(headers=headers)

    network.add_response_handler(lambda response: response.set_body("replaced"))
    dispatch_event(conn, event)

    params = conn.commands_named("network.provideResponse")[0]["params"]
    assert params["headers"] == headers


def test_replacing_a_response_body_after_clearing_its_headers_sends_none():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def clear_and_replace(response):
        response.set_headers({})
        response.set_body("replaced")

    network.add_response_handler(clear_and_replace)
    dispatch_event(conn, make_response_started_event())

    params = conn.commands_named("network.provideResponse")[0]["params"]
    assert params["headers"] == []


# --------------------------------------------------------------------------
# Exact URLs mixed with globs
# --------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("url", "expected"),
    [
        ("https://example.com/", True),
        ("https://EXAMPLE.com:443/", True),
        ("https://example.com/other", False),
        ("https://example.com/?q=1", False),
        ("http://example.com/", False),
    ],
)
def test_an_exact_url_mixed_with_a_glob_matches_as_the_remote_end_does(url, expected):
    patterns = normalize_url_patterns(["https://example.com", "https://*.example.org/**"])

    assert any(matcher(url) for matcher in patterns.matchers) is expected


def test_a_glob_in_a_string_mapping_is_matched_in_python():
    """The remote end rejects the wildcard, so the mapping is handled as the glob string it wraps."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    network.add_request_handler(
        {"type": "string", "pattern": "https://*.example.com/api/**"}, lambda request: seen.append(request.url)
    )

    params = conn.commands_named("network.addIntercept")[0]["params"]
    assert params["urlPatterns"] == [{"type": "pattern", "protocol": "https"}]

    dispatch_event(conn, make_before_request_event(url="https://shop.example.com/api/orders"))
    dispatch_event(conn, make_before_request_event(url="https://shop.example.com/static/app.js", request_id="req-2"))

    assert seen == ["https://shop.example.com/api/orders"]


def test_replacing_a_response_body_keeps_an_empty_reason_phrase():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def replace(response):
        response.set_status(200, reason_phrase="")
        response.set_body("replaced")

    network.add_response_handler(replace)
    dispatch_event(conn, make_response_started_event())

    params = conn.commands_named("network.provideResponse")[0]["params"]
    assert params["reasonPhrase"] == ""


def test_handlers_listen_through_the_generated_listeners():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    handle = network.add_request_handler(lambda request: None)
    network.remove_request_handler(handle)

    assert [(listener_id, event) for listener_id, event, _ in conn.added_callbacks] == [
        ("network.beforeRequestSent#1", "network.beforeRequestSent")
    ]
    assert conn.removed_callbacks == [("network.beforeRequestSent#1", "network.beforeRequestSent")]


# --------------------------------------------------------------------------
# Review follow-ups
# --------------------------------------------------------------------------


def test_an_event_blocked_by_an_intercept_removed_meanwhile_is_still_continued():
    """Removing an intercept does not release a request it already blocked."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    handle = network.add_request_handler(lambda request: request.fail())
    listener = conn.added_callbacks[-1][2]

    network.remove_request_handler(handle)
    listener(make_before_request_event(intercepts=("intercept-1",)))

    assert conn.commands_named("network.failRequest") == []
    assert [c["params"]["request"] for c in conn.commands_named("network.continueRequest")] == ["req-1"]


def test_an_event_blocked_by_the_removed_extra_headers_intercept_is_still_continued():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    network.add_extra_header("x-test", "1")
    listener = conn.added_callbacks[-1][2]

    network.clear_extra_headers()
    listener(make_before_request_event(intercepts=("intercept-1",)))

    assert [c["params"]["request"] for c in conn.commands_named("network.continueRequest")] == ["req-1"]


def test_a_handler_added_while_the_last_one_is_removed_keeps_its_listener():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    handle = network.add_request_handler(lambda request: None)
    remove_intercept = network._remove_intercept
    adding = threading.Thread(target=network._request_handlers.add_handler, args=(None, lambda request: None))

    def remove_while_another_thread_adds(intercept_id):
        adding.start()
        adding.join(timeout=0.2)
        # Still waiting, so it cannot have seen the subscription about to be released.
        assert adding.is_alive()
        remove_intercept(intercept_id)

    network._remove_intercept = remove_while_another_thread_adds
    network.remove_request_handler(handle)
    adding.join(timeout=5)

    assert not adding.is_alive()
    assert len(conn.added_callbacks) == 2
    assert [listener_id for listener_id, _ in conn.removed_callbacks] == [conn.added_callbacks[0][0]]


def test_response_and_authentication_handlers_are_still_removed_by_handler_id_keyword():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.remove_response_handler(handler_id=network.add_response_handler(lambda response: None))
    network.remove_authentication_handler(handler_id=network.add_authentication_handler(lambda challenge: None))

    assert len(conn.commands_named("network.removeIntercept")) == 2


@pytest.mark.parametrize(
    ("url", "expected"),
    [
        ("https://example.com/item?id=7", True),
        ("https://example.com/item?id=77", False),
        ("https://example.com/item", False),
    ],
)
def test_a_question_mark_after_the_query_delimiter_is_a_wildcard(url, expected):
    patterns = normalize_url_patterns("https://example.com/item?id=?")

    assert patterns.matches(url) is expected


def test_an_exact_query_is_still_left_to_the_remote_end():
    patterns = normalize_url_patterns("https://example.com/item?id=7")

    assert patterns.matchers == []
    assert [pattern.as_json() for pattern in patterns.wire] == [
        {"type": "string", "pattern": "https://example.com/item?id=7"}
    ]


def test_a_malformed_exact_pattern_is_rejected_alongside_a_glob_that_intercepts_everything():
    """The glob keeps every pattern off the wire, so the remote end never gets to reject it."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.raises(ValueError, match="neither a glob nor an absolute URL"):
        network.add_request_handler(["**/api/**", "example.com/orders"], lambda request: None)

    assert conn.commands == []


@pytest.mark.parametrize("option", [{"window_handle": "window-1"}, {"user_context": "default"}, {"collect_body": True}])
def test_the_phase_based_form_rejects_options_it_cannot_honor(option):
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    with pytest.raises(ValueError, match=next(iter(option))):
        network.add_request_handler("before_request_sent", lambda request: None, **option)

    assert conn.commands == []


@pytest.mark.parametrize("cookies", [[{"name": "c", "value": "3"}], []])
def test_replacing_a_response_body_and_its_cookies_drops_the_original_cookies(cookies):
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    kept = {"name": "content-type", "value": {"type": "string", "value": "text/html"}}
    headers = [kept, {"name": "Set-Cookie", "value": {"type": "string", "value": "a=1"}}]

    def replace(response):
        response.set_cookies(cookies)
        response.set_body("replaced")

    network.add_response_handler(replace)
    dispatch_event(conn, make_response_started_event(headers=headers))

    params = conn.commands_named("network.provideResponse")[0]["params"]
    assert params["headers"] == [kept]
    assert [cookie["name"] for cookie in params["cookies"]] == [cookie["name"] for cookie in cookies]


def test_an_escaped_asterisk_is_a_literal_the_remote_end_matches():
    patterns = normalize_url_patterns("https://example.com/a\\*b")

    assert patterns.matchers == []
    assert [pattern.as_json() for pattern in patterns.wire] == [
        {"type": "string", "pattern": "https://example.com/a\\*b"}
    ]


@pytest.mark.parametrize(
    ("url", "expected"),
    [
        ("https://example.com/a*b", True),
        ("https://example.com/axb", False),
        ("https://shop.example.org/x", True),
    ],
)
def test_an_escaped_asterisk_stays_literal_alongside_a_glob(url, expected):
    patterns = normalize_url_patterns(["https://example.com/a\\*b", "https://*.example.org/**"])

    assert patterns.matches(url) is expected


def test_an_escaped_asterisk_inside_a_glob_is_literal():
    patterns = normalize_url_patterns("https://example.com/*/a\\*b")

    assert patterns.matches("https://example.com/v1/a*b")
    assert not patterns.matches("https://example.com/v1/axb")


# --------------------------------------------------------------------------
# Binary bodies
# --------------------------------------------------------------------------


def test_a_binary_stub_body_is_sent_base64_encoded():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    png = b"\x89PNG\r\n\x1a\n\x00"

    network.add_request_handler(lambda request: request.respond(status=200, body=png))
    dispatch_event(conn, make_before_request_event())

    body = conn.commands_named("network.provideResponse")[0]["params"]["body"]
    assert body == {"type": "base64", "value": base64.b64encode(png).decode("ascii")}


@pytest.mark.parametrize("body", [b"\x00\xff", bytearray(b"\x00\xff")])
def test_a_binary_request_body_is_sent_base64_encoded(body):
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.submit(body=body))
    dispatch_event(conn, make_before_request_event())

    sent = conn.commands_named("network.continueRequest")[0]["params"]["body"]
    assert sent == {"type": "base64", "value": "AP8="}


def test_a_binary_response_body_is_sent_base64_encoded():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.set_body(b"\x00\xff"))
    dispatch_event(conn, make_response_started_event())

    sent = conn.commands_named("network.provideResponse")[0]["params"]["body"]
    assert sent == {"type": "base64", "value": "AP8="}


def test_a_text_body_is_still_sent_as_a_string():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.respond(status=200, body="hello"))
    dispatch_event(conn, make_before_request_event())

    body = conn.commands_named("network.provideResponse")[0]["params"]["body"]
    assert body == {"type": "string", "value": "hello"}


# --------------------------------------------------------------------------
# Handler errors surface from the next command
# --------------------------------------------------------------------------


def _record_a_handler_error(conn, network):
    def broken_once(request):
        if request.url.endswith("/broken"):
            raise RuntimeError("handler broke")

    network.add_request_handler(broken_once)
    dispatch_event(conn, make_before_request_event(url="https://example.com/broken"))


def test_a_handler_error_is_raised_from_the_next_command_the_user_sends():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    _record_a_handler_error(conn, network)

    with pytest.raises(RuntimeError, match="handler broke"):
        conn.run_command_guards()
    # Raised once, not from every command after it.
    conn.run_command_guards()


def test_a_handler_error_is_not_raised_from_a_command_sent_while_handling_an_event():
    """Those commands resolve events; the user is not waiting on them."""
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    _record_a_handler_error(conn, network)

    with handling_event():
        conn.run_command_guards()

    with pytest.raises(RuntimeError, match="handler broke"):
        conn.run_command_guards()


def test_resolving_an_event_does_not_raise_an_earlier_handler_error():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    _record_a_handler_error(conn, network)
    conn.guard_every_command = True

    dispatch_event(conn, make_before_request_event(request_id="req-2"))

    assert [c["params"]["request"] for c in conn.commands_named("network.continueRequest")] == ["req-2"]


# --------------------------------------------------------------------------
# Editing one header keeps the others, repeated ones included
# --------------------------------------------------------------------------

_TWO_COOKIES = [
    {"name": "set-cookie", "value": {"type": "string", "value": "a=1"}},
    {"name": "set-cookie", "value": {"type": "string", "value": "b=2"}},
]


def _string_header(name, value):
    return {"name": name, "value": {"type": "string", "value": value}}


def test_adding_a_response_header_keeps_repeated_headers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: response.add_header("x-test", "1"))
    dispatch_event(conn, make_response_started_event(headers=_TWO_COOKIES))

    params = conn.commands_named("network.continueResponse")[0]["params"]
    assert params["headers"] == [*_TWO_COOKIES, _string_header("x-test", "1")]


def test_removing_a_response_header_keeps_repeated_headers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    def remove(response):
        response.remove_header("X-Powered-By")
        seen.append(dict(response.headers))

    network.add_response_handler(remove)
    dispatch_event(conn, make_response_started_event(headers=[*_TWO_COOKIES, _string_header("x-powered-by", "tests")]))

    assert conn.commands_named("network.continueResponse")[0]["params"]["headers"] == _TWO_COOKIES
    assert seen == [{"set-cookie": "b=2"}]


def test_adding_a_header_replaces_one_of_the_same_name_whatever_its_case():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_request_handler(lambda request: request.add_header("Accept", "text/html"))
    dispatch_event(conn, make_before_request_event())

    params = conn.commands_named("network.continueRequest")[0]["params"]
    assert params["headers"] == [_string_header("Accept", "text/html")]


def test_an_extra_header_keeps_repeated_request_headers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    repeated = [_string_header("x-forwarded-for", "10.0.0.1"), _string_header("x-forwarded-for", "10.0.0.2")]

    network.add_extra_header("x-test", "1")
    dispatch_event(conn, make_before_request_event(headers=repeated))

    params = conn.commands_named("network.continueRequest")[0]["params"]
    assert params["headers"] == [*repeated, _string_header("x-test", "1")]


def test_replacing_the_headers_after_editing_one_sends_only_the_replacement():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    def edit_then_replace(response):
        response.add_header("x-test", "1")
        response.set_headers({"x-only": "yes"})
        response.add_header("x-more", "2")

    network.add_response_handler(edit_then_replace)
    dispatch_event(conn, make_response_started_event(headers=_TWO_COOKIES))

    params = conn.commands_named("network.continueResponse")[0]["params"]
    assert params["headers"] == [_string_header("x-only", "yes"), _string_header("x-more", "2")]


def test_a_response_nothing_edits_sends_no_headers():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))

    network.add_response_handler(lambda response: None)
    dispatch_event(conn, make_response_started_event(headers=_TWO_COOKIES))

    assert "headers" not in conn.commands_named("network.continueResponse")[0]["params"]


# --------------------------------------------------------------------------
# Assigning request.body
# --------------------------------------------------------------------------


def test_assigning_the_request_body_sends_it():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    seen = []

    def assign(request):
        request.set_body("first")
        request.body = "second"
        seen.append(request.body)

    network.add_request_handler(assign)
    dispatch_event(conn, make_before_request_event(method="POST", body_size=5))

    params = conn.commands_named("network.continueRequest")[0]["params"]
    assert params["body"] == {"type": "string", "value": "second"}
    assert seen == ["second"]


# --------------------------------------------------------------------------
# An escaped query delimiter in a glob
# --------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("pattern", "url", "expected"),
    [
        (r"https://example.com/item\?id=*", "https://example.com/item?id=7", True),
        (r"https://example.com/item\?id=*", "https://example.com/item?id=a/b", True),
        (r"https://example.com/item\?id=*", "https://example.com/other?id=7", False),
        (r"https://example.com/item\?id=?", "https://example.com/item?id=7", True),
        (r"https://example.com/item\?id=?", "https://example.com/item?id=77", False),
    ],
)
def test_an_escaped_query_delimiter_still_starts_the_query_of_a_glob(pattern, url, expected):
    with pytest.warns(DeprecationWarning, match="URL globs"):
        patterns = normalize_url_patterns(pattern)

    assert patterns.matches(url) is expected


def test_an_escaped_query_delimiter_without_a_wildcard_is_left_to_the_remote_end():
    patterns = normalize_url_patterns(r"https://example.com/item\?id=7")

    assert patterns.matchers == []


# --------------------------------------------------------------------------
# A refused unsubscribe
# --------------------------------------------------------------------------


def test_a_refused_unsubscribe_is_retried_when_the_family_is_cleared():
    conn = FakeConnection(fail_methods={"session.unsubscribe"})
    network = Network(FakeDriver(conn))
    handle = network.add_request_handler(lambda request: None)

    with pytest.raises(RuntimeError, match=r"session\.unsubscribe"):
        network.remove_request_handler(handle)
    assert conn.removed_callbacks == []

    conn.fail_methods.clear()
    network.clear_request_handlers()

    assert len(conn.commands_named("session.unsubscribe")) == 2
    assert len(conn.removed_callbacks) == 1


def test_a_handler_added_after_a_refused_unsubscribe_reuses_the_subscription():
    conn = FakeConnection(fail_methods={"session.unsubscribe"})
    network = Network(FakeDriver(conn))
    seen = []
    handle = network.add_request_handler(lambda request: None)
    with pytest.raises(RuntimeError, match=r"session\.unsubscribe"):
        network.remove_request_handler(handle)

    network.add_request_handler(lambda request: seen.append(request.url))
    dispatch_event(conn, make_before_request_event(intercepts=("intercept-2",)))

    assert len(conn.commands_named("session.subscribe")) == 1
    assert seen == ["https://example.com/api/data"]


# --------------------------------------------------------------------------
# Clearing the authentication family
# --------------------------------------------------------------------------


def test_clearing_authentication_handlers_removes_those_from_the_deprecated_helper():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    with pytest.warns(DeprecationWarning, match="use add_authentication instead"):
        network.add_auth_handler("user", "secret")
    removed_before = len(conn.removed_callbacks)

    network.clear_authentication_handlers()
    network.clear_authentication_handlers()

    assert len(conn.removed_callbacks) == removed_before + 1
    assert network._legacy_auth_handlers == []


# --------------------------------------------------------------------------
# Events blocked by a removed intercept
# --------------------------------------------------------------------------


def test_an_event_blocked_only_by_a_removed_intercept_is_still_continued():
    conn = FakeConnection()
    network = Network(FakeDriver(conn))
    keep = network.add_request_handler(lambda request: None)
    network.remove_request_handler(network.add_request_handler(lambda request: None))

    dispatch_event(conn, make_before_request_event(intercepts=("intercept-2",)))

    assert len(conn.commands_named("network.continueRequest")) == 1
    network.remove_request_handler(keep)
