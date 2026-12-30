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

import dataclasses
import json
import logging
import math
import time
from unittest.mock import MagicMock

import pytest

from selenium.common.exceptions import (
    InvalidArgumentException,
    JavascriptException,
    NoSuchWindowException,
    StaleElementReferenceException,
    TimeoutException,
    WebDriverException,
)
from selenium.webdriver.common.bidi._script_handlers import DomMutationRegistry, LogHandlerRegistry
from selenium.webdriver.common.bidi.log import ConsoleLogEntry, JavascriptLogEntry
from selenium.webdriver.remote.script import (
    ConsoleMessage,
    DomMutation,
    PinnedScript,
    Registration,
    Script,
    ScriptError,
    ScriptResult,
    StackTrace,
    deserialize_result,
    serialize_argument,
)
from selenium.webdriver.remote.shadowroot import ShadowRoot
from selenium.webdriver.remote.webelement import WebElement

WINDOW_KEY = "window-fcc6-11e5-b4f8-330a88ab9d7f"
FRAME_KEY = "frame-075b-4da1-b6ba-e579c2d3230a"


class FakeConnection:
    """Records the commands sent and answers each from the replies queued for its method."""

    def __init__(self):
        self.sent = []
        self.replies = {}
        self.callbacks = {}

    def reply(self, method, *results):
        self.replies.setdefault(method, []).extend(results)

    def execute(self, cmd, **kwargs):
        payload = next(cmd)
        self.sent.append((payload["method"], payload["params"], kwargs))
        queued = self.replies.get(payload["method"])
        result = queued.pop(0) if queued else {}
        if isinstance(result, Exception):
            raise result
        try:
            cmd.send(result)
        except StopIteration as exc:
            return exc.value
        raise AssertionError("command generator did not finish")

    def params(self, method):
        return [params for sent, params, _ in self.sent if sent == method]

    def add_callback(self, event, callback):
        callback_id = len(self.callbacks) + 1
        self.callbacks[callback_id] = callback
        return callback_id

    def remove_callback(self, event, callback_id):
        self.callbacks.pop(callback_id, None)

    def emit(self, params):
        for callback in list(self.callbacks.values()):
            callback(params)


def string(value):
    return {"type": "string", "value": value}


def number(value):
    return {"type": "number", "value": value}


def success(value):
    return {"type": "success", "result": value, "realm": "realm-1"}


def cloned(value, status="success"):
    """What the in-page JSON clone reports: a status and the value, or an error code and its message."""
    return {"type": "array", "value": [string(status), value]}


@pytest.fixture
def driver():
    driver = MagicMock()
    driver.current_window_handle = "context-1"
    driver.execute_script.return_value = None
    driver._script_timeout.return_value = 30.0
    driver.create_web_element.side_effect = lambda element_id: WebElement(driver, element_id)
    driver._shadowroot_cls = ShadowRoot
    return driver


@pytest.fixture
def conn():
    return FakeConnection()


@pytest.fixture
def implementation(conn):
    implementation = MagicMock()
    implementation._conn = conn
    return implementation


@pytest.fixture
def script(implementation, driver):
    return Script(implementation, driver)


@pytest.mark.parametrize(
    ("remote_value", "expected"),
    [
        ({"type": "undefined"}, None),
        ({"type": "null"}, None),
        ({"type": "string", "value": "hi"}, "hi"),
        ({"type": "boolean", "value": False}, False),
        ({"type": "number", "value": 1.5}, 1.5),
        ({"type": "number", "value": "Infinity"}, math.inf),
        ({"type": "number", "value": "-Infinity"}, -math.inf),
        ({"type": "bigint", "value": "9007199254740993"}, 9007199254740993),
        ({"type": "date", "value": "2026-10-30T10:00:00.000Z"}, "2026-10-30T10:00:00.000Z"),
        ({"type": "array", "value": [{"type": "number", "value": 1}, {"type": "null"}]}, [1, None]),
        ({"type": "set", "value": [{"type": "string", "value": "a"}]}, ["a"]),
        (
            {"type": "object", "value": [["a", {"type": "number", "value": 1}], ["b", {"type": "array", "value": []}]]},
            {"a": 1, "b": []},
        ),
        (
            {"type": "map", "value": [[{"type": "number", "value": 1}, {"type": "string", "value": "one"}]]},
            {"1": "one"},
        ),
        ({"type": "window", "value": {"context": "context-2"}}, "context-2"),
        ({"type": "function"}, None),
        ({"type": "promise"}, None),
    ],
)
def test_deserialize_result_matches_execute_script(remote_value, expected):
    assert deserialize_result(remote_value) == expected


def test_deserialize_result_nan():
    assert math.isnan(deserialize_result({"type": "number", "value": "NaN"}))


def test_deserialize_result_returns_elements_as_web_elements(driver):
    node = {"type": "node", "sharedId": "element-1", "value": {"nodeType": 1, "localName": "div"}}

    element = deserialize_result({"type": "array", "value": [node]}, driver)[0]

    assert isinstance(element, WebElement)
    assert element.id == "element-1"


def test_deserialize_result_returns_shadow_roots(driver):
    node = {"type": "node", "sharedId": "shadow-1", "value": {"nodeType": 11, "mode": "open"}}

    shadow_root = deserialize_result(node, driver)

    assert isinstance(shadow_root, ShadowRoot)
    assert shadow_root.id == "shadow-1"
    assert serialize_argument(shadow_root) == {"sharedId": "shadow-1"}


def test_deserialize_result_drops_plain_document_fragments(driver):
    fragment = {"type": "node", "sharedId": "fragment-1", "value": {"nodeType": 11}}

    assert deserialize_result(fragment, driver) is None


def test_deserialize_result_drops_non_element_nodes(driver):
    text_node = {"type": "node", "sharedId": "text-1", "value": {"nodeType": 3}}

    assert deserialize_result(text_node, driver) is None


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        (None, {"type": "null"}),
        (True, {"type": "boolean", "value": True}),
        (2, {"type": "number", "value": 2}),
        (2**60, {"type": "bigint", "value": str(2**60)}),
        (float("-inf"), {"type": "number", "value": "-Infinity"}),
        ("s", {"type": "string", "value": "s"}),
        ((1,), {"type": "array", "value": [{"type": "number", "value": 1}]}),
        ({"k": None}, {"type": "object", "value": [["k", {"type": "null"}]]}),
    ],
)
def test_serialize_argument(value, expected):
    assert serialize_argument(value) == expected


def test_serialize_argument_passes_elements_by_reference(driver):
    assert serialize_argument(WebElement(driver, "element-1")) == {"sharedId": "element-1"}


def test_execute_converts_arguments_and_result(script, conn, driver):
    conn.reply(
        "script.callFunction", success(cloned({"type": "node", "sharedId": "element-1", "value": {"nodeType": 1}}))
    )

    result = script.execute("(el, n) => el", WebElement(driver, "element-0"), 3)

    method, params, kwargs = conn.sent[0]
    assert method == "script.callFunction"
    assert params["target"] == {"context": "context-1"}
    assert params["awaitPromise"] is True
    assert params["arguments"] == [{"sharedId": "element-0"}, number(3)]
    assert "(el, n) => el" in params["functionDeclaration"]
    assert kwargs == {"timeout": 30.0}
    assert isinstance(result, WebElement)
    assert result.id == "element-1"


def test_execute_clones_the_result_in_the_page(script, conn):
    conn.reply("script.callFunction", success(cloned(number(1))))

    script.execute("() => 1")

    assert "function jsonClone(" in conn.sent[0][1]["functionDeclaration"]


def test_execute_uses_given_window(script, conn, driver):
    conn.reply("script.callFunction", success(cloned({"type": "null"})))

    assert script.execute("() => {}", window_handle="context-9") is None
    assert conn.sent[0][1]["target"] == {"context": "context-9"}
    assert "arguments" not in conn.sent[0][1]
    driver.execute_script.assert_not_called()


def test_execute_runs_in_the_frame_the_driver_switched_into(script, conn, driver):
    driver._switched_into_frame = True
    driver.execute_script.return_value = {FRAME_KEY: "frame-1"}
    conn.reply("script.callFunction", success(cloned({"type": "null"})))

    script.execute("() => {}")

    assert conn.sent[0][1]["target"] == {"context": "frame-1"}


def test_execute_does_not_run_a_classic_script_outside_a_frame(script, conn, driver):
    driver._switched_into_frame = False
    conn.reply("script.callFunction", success(cloned({"type": "null"})))

    script.execute("() => {}")

    driver.execute_script.assert_not_called()
    assert conn.sent[0][1]["target"] == {"context": "context-1"}


def test_execute_runs_in_a_sandbox(script, conn):
    conn.reply("script.callFunction", success(cloned({"type": "null"})))

    script.execute("() => {}", sandbox="mine")

    assert conn.sent[0][1]["target"] == {"context": "context-1", "sandbox": "mine"}


def test_execute_takes_a_function_body(script, conn):
    conn.reply("script.callFunction", success(cloned(string("title"))))

    assert script.execute("return document.title", body=True) == "title"
    assert "function () {\nreturn document.title\n}" in conn.sent[0][1]["functionDeclaration"]


def test_execute_context_id_is_deprecated(script, conn):
    conn.reply("script.callFunction", success(cloned({"type": "null"})))

    with pytest.warns(DeprecationWarning, match="context_id argument of driver.script.execute"):
        script.execute("() => {}", context_id="context-9")
    assert conn.sent[0][1]["target"] == {"context": "context-9"}


def test_execute_rejects_window_handle_and_context_id(script):
    with pytest.raises(TypeError):
        script.execute("() => {}", window_handle="context-1", context_id="context-9")


def test_execute_rejects_what_is_not_a_script(script):
    with pytest.raises(TypeError, match="not a script source"):
        script.execute(42)


def test_execute_raises_javascript_exception(script, conn):
    conn.reply(
        "script.callFunction",
        {"type": "exception", "exceptionDetails": {"text": "Error: boom", "stackTrace": STACK}, "realm": "realm-1"},
    )

    with pytest.raises(JavascriptException, match="boom") as exc_info:
        script.execute("() => { throw new Error('boom') }")
    assert exc_info.value.stacktrace == ["    at boom (https://example.com/page.html:7:21)"]


def test_execute_raises_what_the_clone_refuses(script, conn):
    conn.reply(
        "script.callFunction",
        success(cloned(string("the element is no longer attached to the DOM"), status="stale element reference")),
    )

    with pytest.raises(StaleElementReferenceException, match="no longer attached"):
        script.execute("() => document.createElement('div')")


@pytest.mark.parametrize(
    ("message", "exception"),
    [
        ("no such node: gone", StaleElementReferenceException),
        ("no such frame: closed", NoSuchWindowException),
    ],
)
def test_execute_raises_the_classic_error_for_a_protocol_error(script, conn, message, exception):
    conn.reply("script.callFunction", WebDriverException(message))

    with pytest.raises(exception):
        script.execute("(el) => el", 1)


@pytest.mark.parametrize(
    ("remote_value", "expected"),
    [
        (number("NaN"), None),
        (number("Infinity"), None),
        (number("-0"), 0),
        ({"type": "undefined"}, None),
        ({"type": "array", "value": [number(1), {"type": "null"}]}, [1, None]),
        ({"type": "object", "value": [["a", {"type": "nodelist", "value": [string("b")]}]]}, {"a": ["b"]}),
        ({"type": "map", "value": []}, {}),
        ({"type": "regexp", "value": {"pattern": "a"}}, {}),
        ({"type": "node", "sharedId": "text-1", "value": {"nodeType": 3}}, {}),
    ],
)
def test_execute_returns_what_execute_script_returns(script, conn, remote_value, expected):
    conn.reply("script.callFunction", success(cloned(remote_value)))

    assert script.execute("() => value") == expected


def test_execute_reads_a_repeated_value_from_where_it_was_first_sent(script, conn, driver):
    element = {"type": "node", "sharedId": "element-1", "value": {"nodeType": 1}, "internalId": "1"}
    repeated = {"type": "node", "sharedId": "element-1", "internalId": "1"}
    conn.reply("script.callFunction", success(cloned({"type": "array", "value": [element, repeated]})))

    first, second = script.execute("() => [document.body, document.body]")

    assert isinstance(second, WebElement)
    assert first.id == second.id == "element-1"


@pytest.mark.parametrize(("parent", "key"), [(None, WINDOW_KEY), ("context-1", FRAME_KEY)])
def test_execute_returns_a_window_as_execute_script_does(script, conn, parent, key):
    conn.reply("script.callFunction", success(cloned({"type": "window", "value": {"context": "context-5"}})))
    conn.reply("browsingContext.getTree", {"contexts": [{"context": "context-5", "parent": parent}]})

    assert script.execute("() => window") == {key: "context-5"}


def test_execute_times_out_after_the_script_timeout(script, conn):
    conn.reply("script.callFunction", TimeoutException("Timed out waiting for response to BiDi command 1"))

    with pytest.raises(TimeoutException, match=r"within 30\.0 seconds"):
        script.execute("() => new Promise(() => {})")


def test_execute_waits_indefinitely_without_a_script_timeout(script, conn, driver):
    driver._script_timeout.return_value = None
    conn.reply("script.callFunction", success(cloned(number(1))))

    script.execute("() => 1")

    assert conn.sent[0][2] == {"timeout": None}


def test_script_timeout_of_zero_only_times_out_a_promise(script, conn, driver):
    driver._script_timeout.return_value = 0
    conn.reply("script.callFunction", success(cloned(number(1))), success({"type": "promise"}))

    assert script.execute("() => 1") == 1
    assert conn.sent[0][1]["awaitPromise"] is False
    with pytest.raises(TimeoutException):
        script.execute("() => new Promise(() => {})")


def test_pin_registers_a_preload_script(script, conn):
    conn.reply("script.callFunction", success(number(1)))
    conn.reply("script.addPreloadScript", {"script": "preload-1"})

    pinned = script.pin("(el) => el.offsetParent !== null")

    compiled, preload = conn.params("script.callFunction")[0], conn.params("script.addPreloadScript")[0]
    assert compiled["target"] == {"context": "context-1", "sandbox": "selenium"}
    assert "const pinned = (\n(el) => el.offsetParent !== null\n)" in compiled["functionDeclaration"]
    assert "(el) => el.offsetParent !== null" in preload["functionDeclaration"]
    assert "if (pinned.length === 0) pinned();" in preload["functionDeclaration"]
    assert "contexts" not in preload
    assert "sandbox" not in preload
    assert isinstance(pinned, PinnedScript)
    assert pinned.id == "preload-1"
    assert pinned.source == "(el) => el.offsetParent !== null"


def test_pin_can_be_narrowed_sandboxed_and_kept_from_running_on_load(script, conn):
    conn.reply("script.callFunction", success(number(0)))
    conn.reply("script.addPreloadScript", {"script": "preload-1"})

    script.pin("() => document.links.length", window_handle="context-9", sandbox="mine", run_on_load=False)

    preload = conn.params("script.addPreloadScript")[0]
    assert preload["contexts"] == ["context-9"]
    assert preload["sandbox"] == "mine"
    assert "pinned();" not in preload["functionDeclaration"]
    assert conn.params("script.callFunction")[0]["target"]["context"] == "context-9"


def test_pin_raises_when_the_source_does_not_compile(script, conn):
    conn.reply("script.callFunction", {"type": "exception", "exceptionDetails": {"text": "SyntaxError: bad"}})

    with pytest.raises(JavascriptException, match="SyntaxError"):
        script.pin("return 1")
    assert conn.params("script.addPreloadScript") == []


def test_pin_rejects_what_is_not_a_function(script, conn):
    conn.reply("script.callFunction", success({"type": "null"}))

    with pytest.raises(InvalidArgumentException, match="function expression"):
        script.pin("42")
    assert conn.params("script.addPreloadScript") == []


def test_pin_accepts_a_trailing_semicolon(script, conn):
    conn.reply("script.callFunction", success(number(0)))
    conn.reply("script.addPreloadScript", {"script": "preload-1"})

    script.pin("() => {};\n")

    assert "(\n() => {}\n)" in conn.params("script.callFunction")[0]["functionDeclaration"]


def test_unpin_removes_the_preload_script(script, conn):
    script.unpin(PinnedScript("preload-1"))

    assert conn.params("script.removePreloadScript") == [{"script": "preload-1"}]


@pytest.fixture
def pinned(script, conn):
    conn.reply("script.callFunction", success(number(1)))
    conn.reply("script.addPreloadScript", {"script": "preload-1"})
    pinned = script.pin("(el) => el.offsetParent !== null", sandbox="mine")
    conn.sent.clear()
    return pinned


@pytest.fixture
def pinned_without_parameters(script, conn):
    conn.reply("script.callFunction", success(number(0)))
    conn.reply("script.addPreloadScript", {"script": "preload-2"})
    pinned = script.pin("function f() { return 1 }")
    conn.sent.clear()
    return pinned


def called(value):
    return success(cloned({"type": "array", "value": [string("called"), value]}))


def not_called(state):
    return success(cloned({"type": "array", "value": [string(state)]}))


def test_execute_calls_a_pinned_script_by_its_handle(script, conn, driver, pinned):
    conn.reply("script.callFunction", called({"type": "boolean", "value": True}))

    assert script.execute(pinned, WebElement(driver, "element-0")) is True

    params = conn.sent[0][1]
    assert params["arguments"] == [{"sharedId": "element-0"}]
    assert params["target"] == {"context": "context-1", "sandbox": "mine"}
    assert pinned._key in params["functionDeclaration"]
    assert "offsetParent" not in params["functionDeclaration"]


def test_execute_raises_on_a_page_the_pinned_script_has_not_reached(script, conn, pinned):
    conn.reply("script.callFunction", not_called("missing"))

    with pytest.raises(InvalidArgumentException, match="not on this page"):
        script.execute(pinned, 1)


def test_execute_with_code_for_a_pinned_script_is_deprecated(script, conn, implementation, pinned_without_parameters):
    pinned = pinned_without_parameters
    implementation.execute.return_value = ScriptResult(value=number(1), realm="realm-1")

    with pytest.warns(DeprecationWarning, match="code to run alongside a pinned script"):
        result = script.execute(pinned, "return f();", window_handle="context-9")

    implementation.execute.assert_called_once_with(pinned, "return f();", context_id="context-9")
    assert result.value == 1
    assert result.error is None
    assert conn.sent == []


def test_string_for_a_pinned_script_is_never_run_as_code(script, conn, implementation, pinned):
    conn.reply("script.callFunction", not_called("missing"))

    with pytest.raises(InvalidArgumentException, match="not on this page"):
        script.execute(pinned, "alert(1)")
    implementation.execute.assert_not_called()


def test_execute_rejects_a_script_pinned_elsewhere_without_code(script):
    with pytest.raises(InvalidArgumentException, match=r"not pinned with driver\.script\.pin"):
        script.execute(PinnedScript("preload-1"), 1)


def test_execute_passes_a_string_to_a_pinned_script_that_takes_one(script, conn, implementation, pinned, recwarn):
    conn.reply("script.callFunction", called(string("HELLO")))

    assert script.execute(pinned, "hello") == "HELLO"
    implementation.execute.assert_not_called()
    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_execute_with_code_for_a_script_pinned_elsewhere_is_deprecated(script, conn, implementation):
    pinned = PinnedScript("preload-1", source="function f() { return 1 }")
    implementation.execute.return_value = ScriptResult(value=number(1))

    with pytest.warns(DeprecationWarning, match="code to run alongside a pinned script"):
        assert script.execute(pinned, "return f();").value == 1
    assert conn.sent == []


@pytest.mark.parametrize("options", [{"body": True}, {"sandbox": "other"}])
def test_execute_rejects_options_a_pinned_script_cannot_take(script, pinned, options):
    with pytest.raises(TypeError):
        script.execute(pinned, **options)


def test_keyword_arguments_keep_their_previous_names(script, conn):
    conn.reply("script.addPreloadScript", {"script": "preload-1"})
    conn.reply("script.callFunction", success(number(0)), success(cloned(number(1))))

    script.pin(function_declaration="() => {}")
    script.unpin(script_id="preload-1")
    assert script.execute(function_declaration="() => 1") == 1


def test_pinned_script_repr_has_no_realm():
    assert repr(PinnedScript("preload-1", realm="realm-1")) == "PinnedScript(id='preload-1')"


def test_pinned_script_realm_is_deprecated():
    with pytest.warns(DeprecationWarning, match="PinnedScript.realm"):
        assert PinnedScript("preload-1", realm="realm-1").realm == "realm-1"


@pytest.mark.parametrize(
    ("name", "replacement"),
    [
        ("evaluate", "driver.script.execute()"),
        ("call_function", "driver.script.execute()"),
        ("add_preload_script", "driver.script.pin()"),
        ("remove_preload_script", "driver.script.unpin()"),
        ("get_realms", "no supported replacement"),
        ("disown", "no supported replacement"),
    ],
)
def test_protocol_commands_still_work_but_are_deprecated(script, implementation, name, replacement):
    with pytest.warns(DeprecationWarning, match=rf"driver\.script\.{name} is deprecated") as record:
        command = getattr(script, name)

    assert command is getattr(implementation, name)
    assert replacement in str(record[0].message)


def test_missing_attribute_still_raises(implementation, driver):
    del implementation.no_such_command
    script = Script(implementation, driver)

    with pytest.raises(AttributeError):
        _ = script.no_such_command


def test_dunder_lookups_are_not_forwarded(script):
    with pytest.raises(AttributeError):
        _ = script.__deepcopy__


@pytest.mark.parametrize(
    ("method", "args"),
    [
        ("remove_console_message_handler", (1,)),
        ("clear_console_handlers", ()),
        ("remove_javascript_error_handler", (1,)),
        ("clear_error_handlers", ()),
        ("remove_dom_mutation_handler", (1,)),
        ("clear_dom_mutation_handlers", ()),
    ],
)
def test_handler_methods_delegate_without_warning(script, implementation, method, args, recwarn):
    getattr(script, method)(*args)

    getattr(implementation, method).assert_called_once_with(*args)
    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


@pytest.mark.parametrize(
    ("method", "args", "replacement"),
    [
        ("add_console_handler", (print,), "add_console_message_handler"),
        ("remove_console_handler", (1,), "remove_console_message_handler"),
        ("add_error_handler", (print,), "add_javascript_error_handler"),
        ("remove_error_handler", (1,), "remove_javascript_error_handler"),
    ],
)
def test_short_handler_names_are_deprecated(script, implementation, method, args, replacement):
    implementation.add_console_handler.return_value = 1
    implementation.add_error_handler.return_value = 2

    with pytest.warns(DeprecationWarning, match=rf"driver\.script\.{method}\(\) is deprecated.*{replacement}"):
        getattr(script, method)(*args)

    getattr(implementation, method).assert_called_once_with(*args)


@pytest.mark.parametrize(
    ("method", "category"),
    [("add_console_message_handler", "console"), ("add_javascript_error_handler", "error")],
)
def test_add_handlers_return_registrations(script, implementation, method, category, recwarn):
    implementation._log_handlers.add_handler.return_value = 7

    handler = getattr(script, method)(print)

    assert isinstance(handler, Registration)
    assert handler == 7
    assert repr(handler) == "Registration(7)"
    assert implementation._log_handlers.add_handler.call_args.args[1] == category
    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_add_dom_mutation_handler_returns_registration(script, implementation):
    implementation.add_dom_mutation_handler.return_value = 3

    handler = script.add_dom_mutation_handler(print)

    assert isinstance(handler, Registration)
    script.remove_dom_mutation_handler(handler)
    implementation.remove_dom_mutation_handler.assert_called_once_with(handler)


class FakeLogConnection:
    # Browsing contexts and their parents: two windows, one iframe in the first.
    TREE = {"context-1": None, "context-2": None, "frame-1": "context-1", "frame-2": "frame-1"}

    def __init__(self):
        self.callbacks = {}
        self.tree_lookups = []

    def execute(self, cmd):
        payload = next(cmd)
        assert payload["method"] == "browsingContext.getTree"
        root = payload["params"]["root"]
        self.tree_lookups.append(root)
        time.sleep(0.01)  # a real round trip, so concurrent misses overlap
        if root not in self.TREE:
            raise WebDriverException("no such frame")
        try:
            cmd.send({"contexts": [{"context": root, "parent": self.TREE[root], "children": []}]})
        except StopIteration as exc:
            return exc.value
        raise AssertionError("command generator did not finish")

    def add_callback(self, event, callback):
        callback_id = len(self.callbacks) + 1
        self.callbacks[callback_id] = callback
        return callback_id

    def remove_callback(self, event, callback_id):
        self.callbacks.pop(callback_id, None)

    def emit(self, params):
        for callback in list(self.callbacks.values()):
            callback(params)


@pytest.fixture
def log_script(driver, monkeypatch):
    import selenium.webdriver.common.bidi._script_handlers as handlers

    monkeypatch.setattr(handlers, "_subscribe_to_event", lambda conn, event: "subscription-1")
    monkeypatch.setattr(handlers, "_unsubscribe_from_event", lambda conn, event, subscription: None)
    implementation = MagicMock()
    implementation._conn = FakeLogConnection()
    implementation._log_handlers = LogHandlerRegistry(implementation)
    implementation.remove_console_message_handler.side_effect = implementation._log_handlers.remove_handler
    return Script(implementation, driver), implementation._conn


STACK = {
    "callFrames": [
        {"functionName": "boom", "url": "https://example.com/page.html", "lineNumber": 7, "columnNumber": 21}
    ]
}


def console_entry():
    return {
        "type": "console",
        "method": "log",
        "level": "info",
        "text": "Hello, world!",
        "args": [{"type": "string", "value": "Hello, world!"}],
        "source": {"realm": "realm-1", "context": "context-1"},
        "timestamp": 1234,
        "stackTrace": STACK,
    }


def error_entry():
    return {
        "type": "javascript",
        "level": "error",
        "text": "Error: Not working",
        "source": {"realm": "realm-1", "context": "context-2"},
        "timestamp": 99,
        "stackTrace": STACK,
    }


def test_console_message_handler_delivers_console_message(log_script, recwarn):
    script, conn = log_script
    messages = []

    script.add_console_message_handler(messages.append)
    conn.emit(console_entry())
    conn.emit(error_entry())

    assert len(messages) == 1
    message = messages[0]
    assert isinstance(message, ConsoleMessage)
    assert (message.level, message.text, message.type, message.method) == ("info", "Hello, world!", "console", "log")
    assert message.args == [{"type": "string", "value": "Hello, world!"}]
    assert message.timestamp == 1234
    assert message.window_handle == "context-1"
    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_console_message_is_still_a_console_log_entry(log_script):
    script, conn = log_script
    messages = []

    script.add_console_message_handler(messages.append)
    conn.emit(console_entry())

    message = messages[0]
    assert isinstance(message, ConsoleLogEntry)
    assert dataclasses.is_dataclass(message)
    assert dataclasses.asdict(message)["window_handle"] == "context-1"
    assert message.type_ == "console"
    assert message.source == {"realm": "realm-1", "context": "context-1"}
    assert message.stack_trace == STACK


def test_javascript_error_handler_delivers_script_error(log_script, recwarn):
    script, conn = log_script
    errors = []

    script.add_javascript_error_handler(errors.append)
    conn.emit(console_entry())
    conn.emit(error_entry())

    assert len(errors) == 1
    error = errors[0]
    assert isinstance(error, ScriptError)
    assert error.message == "Error: Not working"
    assert isinstance(error.stacktrace, StackTrace)
    assert str(error.stacktrace) == "    at boom (https://example.com/page.html:7:21)"
    assert error.window_handle == "context-2"
    assert error.timestamp == 99
    assert not [w for w in recwarn if issubclass(w.category, DeprecationWarning)]


def test_script_error_is_still_a_javascript_log_entry(log_script):
    script, conn = log_script
    errors = []

    script.add_javascript_error_handler(errors.append)
    conn.emit(error_entry())

    error = errors[0]
    assert isinstance(error, JavascriptLogEntry)
    assert dataclasses.is_dataclass(error)
    assert error.text == "Error: Not working"
    assert error.level == "error"
    assert error.type_ == "javascript"
    assert error.source == {"realm": "realm-1", "context": "context-2"}
    assert error.stacktrace == STACK
    assert isinstance(error.stacktrace, dict)
    assert json.dumps(error.stacktrace) == json.dumps(STACK)


def iframe_entry(context):
    entry = console_entry()
    entry["source"] = {"realm": "realm-9", "context": context}
    return entry


def test_console_message_from_an_iframe_names_its_window(log_script):
    script, conn = log_script
    messages = []

    script.add_console_message_handler(messages.append)
    conn.emit(iframe_entry("frame-2"))

    assert messages[0].window_handle == "context-1"
    assert messages[0].frame == "frame-2"
    assert messages[0].source == {"realm": "realm-9", "context": "frame-2"}


def test_console_message_from_a_window_has_no_frame(log_script):
    script, conn = log_script
    messages = []

    script.add_console_message_handler(messages.append)
    conn.emit(console_entry())

    assert messages[0].window_handle == "context-1"
    assert messages[0].frame is None


def test_window_lookups_are_cached(log_script):
    script, conn = log_script
    messages = []

    script.add_console_message_handler(messages.append)
    conn.emit(iframe_entry("frame-2"))
    conn.emit(iframe_entry("frame-1"))
    conn.emit(console_entry())

    assert conn.tree_lookups == ["frame-2", "frame-1", "context-1"]
    assert [m.window_handle for m in messages] == ["context-1"] * 3


def test_concurrent_entries_from_a_new_context_look_it_up_once(log_script):
    import threading

    script, conn = log_script
    messages = []
    started = threading.Barrier(8)

    script.add_console_message_handler(messages.append)

    def emit():
        started.wait()
        conn.emit(iframe_entry("frame-1"))

    threads = [threading.Thread(target=emit) for _ in range(8)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()

    assert conn.tree_lookups == ["frame-1", "context-1"]
    assert [m.window_handle for m in messages] == ["context-1"] * 8


def test_unknown_context_has_no_window(log_script):
    script, conn = log_script
    errors = []

    script.add_javascript_error_handler(errors.append)
    conn.emit(dict(error_entry(), source={"realm": "realm-1", "context": "gone"}))

    assert errors[0].window_handle is None
    assert errors[0].frame is None


def test_removing_a_registration_detaches_the_handler(log_script):
    script, conn = log_script
    messages = []

    handler = script.add_console_message_handler(messages.append)
    script.remove_console_message_handler(handler)
    conn.emit(console_entry())

    assert messages == []


def test_stack_trace_formats_as_text():
    trace = StackTrace(STACK)

    assert str(trace) == "    at boom (https://example.com/page.html:7:21)"
    assert trace.frames == STACK["callFrames"]
    assert str(StackTrace({})) == ""


def test_handler_given_a_window_only_sees_that_window(log_script):
    script, conn = log_script
    messages = []

    script.add_console_message_handler(messages.append, window_handle="context-1")
    conn.emit(iframe_entry("context-2"))
    conn.emit(iframe_entry("frame-2"))

    assert [message.frame for message in messages] == ["frame-2"]


def test_exception_in_a_handler_is_logged_not_raised(log_script, caplog):
    script, conn = log_script

    def broken(message):
        raise ValueError("handler bug")

    script.add_console_message_handler(broken)
    with caplog.at_level(logging.ERROR, logger="selenium.webdriver.remote.script"):
        conn.emit(console_entry())

    assert "A console message handler raised an exception" in caplog.text
    assert "handler bug" in caplog.text


def test_dom_mutation_names_its_window(driver, conn, implementation, monkeypatch):
    import selenium.webdriver.common.bidi._script_handlers as handlers

    monkeypatch.setattr(handlers, "_subscribe_to_event", lambda conn, event: "subscription-1")
    registry = DomMutationRegistry(implementation)
    implementation.add_dom_mutation_handler.side_effect = registry.add_handler
    script = Script(implementation, driver)
    everywhere, elsewhere = [], []
    script.add_dom_mutation_handler(everywhere.append)
    script.add_dom_mutation_handler(elsewhere.append, window_handle="context-1")
    conn.reply("browsingContext.getTree", {"contexts": [{"context": "context-2", "parent": None}]})

    payload = json.dumps({"type": "attributes", "target": "abc", "name": "class", "value": "on", "oldValue": None})
    conn.emit({"channel": registry._channel, "data": string(payload), "source": {"context": "context-2"}})

    assert elsewhere == []
    assert isinstance(everywhere[0], DomMutation)
    assert everywhere[0].window_handle == "context-2"


TREE = {
    "contexts": [
        {"context": "context-1", "children": [{"context": "frame-1", "children": []}]},
        {"context": "context-2", "children": None},
    ]
}


def add_event_handler(script, conn, callback, **options):
    conn.reply("session.subscribe", {"subscription": "subscription-1"})
    conn.reply("script.addPreloadScript", {"script": "preload-9"})
    conn.reply("browsingContext.getTree", TREE)
    return script.add_event_handler("(emit) => emit(1)", callback, **options)


def emitted(conn, context, value=None, channel=None):
    started = conn.params("script.callFunction")[0]
    channel = channel or started["arguments"][0]["value"]["channel"]
    conn.emit({"channel": channel, "data": cloned(value or number(1)), "source": {"realm": "r", "context": context}})


def test_add_event_handler_arms_loaded_documents_and_future_loads(script, conn):
    handler = add_event_handler(script, conn, lambda value, window_handle: None)

    assert isinstance(handler, Registration)
    assert conn.params("session.subscribe") == [{"events": ["script.message"]}]
    preload = conn.params("script.addPreloadScript")[0]
    assert "(emit) => emit(1)" in preload["functionDeclaration"]
    assert preload["arguments"][0]["type"] == "channel"
    assert "contexts" not in preload
    started = conn.params("script.callFunction")
    assert [call["target"] for call in started] == [{"context": c} for c in ("context-1", "frame-1", "context-2")]
    assert all(call["functionDeclaration"] == preload["functionDeclaration"] for call in started)
    assert all(call["arguments"] == preload["arguments"] for call in started)


def test_add_event_handler_can_be_narrowed_sandboxed_and_kept_to_loaded_documents(script, conn):
    conn.reply("session.subscribe", {"subscription": "subscription-1"})
    conn.reply("browsingContext.getTree", {"contexts": [{"context": "context-2"}]})

    script.add_event_handler("(emit) => emit(1)", print, window_handle="context-2", sandbox="mine", persistent=False)

    assert conn.params("session.subscribe") == [{"events": ["script.message"], "contexts": ["context-2"]}]
    assert conn.params("script.addPreloadScript") == []
    assert conn.params("browsingContext.getTree") == [{"root": "context-2"}]
    assert conn.params("script.callFunction")[0]["target"] == {"context": "context-2", "sandbox": "mine"}


def test_event_handler_receives_the_value_and_its_window(script, conn):
    events = []
    add_event_handler(script, conn, lambda value, window_handle: events.append((value, window_handle)))
    conn.reply(
        "browsingContext.getTree",
        {"contexts": [{"context": "frame-1", "parent": "context-1"}]},
        {"contexts": [{"context": "context-1", "parent": None}]},
    )

    emitted(conn, "frame-1", {"type": "array", "value": [number(1), string("a")]})
    emitted(conn, "frame-1", channel="selenium.someone-else")

    assert events == [([1, "a"], "context-1")]


def test_exception_in_an_event_handler_is_logged_not_raised(script, conn, caplog):
    def broken(value, window_handle):
        raise ValueError("handler bug")

    add_event_handler(script, conn, broken)
    conn.reply("browsingContext.getTree", {"contexts": [{"context": "context-1", "parent": None}]})

    with caplog.at_level(logging.ERROR, logger="selenium.webdriver.remote.script"):
        emitted(conn, "context-1")

    assert "handler bug" in caplog.text


def test_remove_event_handler_stops_future_loads_and_delivery(script, conn):
    events = []
    handler = add_event_handler(script, conn, lambda value, window_handle: events.append(value))

    script.remove_event_handler(handler)
    emitted(conn, "context-1")
    script.remove_event_handler(handler)

    assert events == []
    assert conn.params("script.removePreloadScript") == [{"script": "preload-9"}]
    assert conn.params("session.unsubscribe") == [{"subscriptions": ["subscription-1"]}]


def test_add_event_handler_cleans_up_when_the_script_throws(script, conn):
    conn.reply("script.callFunction", {"type": "exception", "exceptionDetails": {"text": "Error: boom"}})

    with pytest.raises(JavascriptException, match="boom"):
        add_event_handler(script, conn, print)

    assert conn.callbacks == {}
    assert conn.params("script.removePreloadScript") == [{"script": "preload-9"}]
    assert conn.params("session.unsubscribe") == [{"subscriptions": ["subscription-1"]}]
