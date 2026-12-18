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


import pytest

from selenium.common.exceptions import (
    InvalidArgumentException,
    JavascriptException,
    StaleElementReferenceException,
    TimeoutException,
    WebDriverException,
)
from selenium.webdriver.common.bidi.log import LogLevel
from selenium.webdriver.common.bidi.script import RealmType, ResultOwnership
from selenium.webdriver.common.by import By
from selenium.webdriver.remote.shadowroot import ShadowRoot
from selenium.webdriver.remote.webelement import WebElement
from selenium.webdriver.support.ui import WebDriverWait


def has_shadow_root(node):
    if isinstance(node, dict):
        shadow_root = node.get("shadowRoot")
        if shadow_root and isinstance(shadow_root, dict):
            return True

        children = node.get("children", [])
        for child in children:
            if "value" in child and has_shadow_root(child["value"]):
                return True

    return False


def test_logs_console_messages(driver, pages):
    pages.load("bidi/logEntryAdded.html")

    log_entries = []
    handler_id = driver.script.add_console_message_handler(log_entries.append)

    try:
        driver.find_element(By.ID, "jsException").click()
        driver.find_element(By.ID, "consoleLog").click()

        WebDriverWait(driver, 5).until(lambda _: log_entries)

        log_entry = log_entries[0]
        assert log_entry.level == LogLevel.INFO
        assert log_entry.method == "log"
        assert log_entry.text == "Hello, world!"
        assert log_entry.type == "console"
    finally:
        driver.script.remove_console_message_handler(handler_id)


def test_logs_console_errors(driver, pages):
    pages.load("bidi/logEntryAdded.html")
    log_entries = []

    def log_error(entry):
        if entry.level == LogLevel.ERROR:
            log_entries.append(entry)

    handler_id = driver.script.add_console_message_handler(log_error)

    try:
        driver.find_element(By.ID, "consoleLog").click()
        driver.find_element(By.ID, "consoleError").click()

        WebDriverWait(driver, 5).until(lambda _: log_entries)

        assert len(log_entries) == 1

        log_entry = log_entries[0]
        assert log_entry.level == LogLevel.ERROR
        assert log_entry.method == "error"
        assert log_entry.text == "I am console error"
        assert log_entry.type == "console"
    finally:
        driver.script.remove_console_message_handler(handler_id)


def test_logs_multiple_console_messages(driver, pages):
    pages.load("bidi/logEntryAdded.html")

    log_entries = []
    handler_id1 = driver.script.add_console_message_handler(log_entries.append)
    handler_id2 = driver.script.add_console_message_handler(log_entries.append)

    try:
        driver.find_element(By.ID, "jsException").click()
        driver.find_element(By.ID, "consoleLog").click()

        WebDriverWait(driver, 5).until(lambda _: len(log_entries) > 1)
        assert len(log_entries) == 2
    finally:
        driver.script.remove_console_message_handler(handler_id1)
        driver.script.remove_console_message_handler(handler_id2)


def test_removes_console_message_handler(driver, pages):
    pages.load("bidi/logEntryAdded.html")

    log_entries1 = []
    log_entries2 = []

    id1 = driver.script.add_console_message_handler(log_entries1.append)
    id2 = driver.script.add_console_message_handler(log_entries2.append)

    try:
        driver.find_element(By.ID, "consoleLog").click()
        WebDriverWait(driver, 5).until(lambda _: len(log_entries1) and len(log_entries2))

        driver.script.remove_console_message_handler(id1)
        driver.find_element(By.ID, "consoleLog").click()

        WebDriverWait(driver, 5).until(lambda _: len(log_entries2) == 2)
        assert len(log_entries1) == 1
    finally:
        driver.script.remove_console_message_handler(id1)
        driver.script.remove_console_message_handler(id2)


def test_javascript_error_messages(driver, pages):
    pages.load("bidi/logEntryAdded.html")

    log_entries = []
    handler_id = driver.script.add_javascript_error_handler(log_entries.append)

    try:
        driver.find_element(By.ID, "jsException").click()
        WebDriverWait(driver, 5).until(lambda _: log_entries)

        log_entry = log_entries[0]
        assert log_entry.message == "Error: Not working"
        assert log_entry.stacktrace
        assert log_entry.window_handle == driver.current_window_handle
    finally:
        driver.script.remove_javascript_error_handler(handler_id)


def test_removes_javascript_message_handler(driver, pages):
    pages.load("bidi/logEntryAdded.html")

    log_entries1 = []
    log_entries2 = []

    id1 = driver.script.add_javascript_error_handler(log_entries1.append)
    id2 = driver.script.add_javascript_error_handler(log_entries2.append)

    try:
        driver.find_element(By.ID, "jsException").click()
        WebDriverWait(driver, 5).until(lambda _: len(log_entries1) and len(log_entries2))

        driver.script.remove_javascript_error_handler(id1)
        driver.find_element(By.ID, "jsException").click()

        WebDriverWait(driver, 5).until(lambda _: len(log_entries2) == 2)
        assert len(log_entries1) == 1
    finally:
        driver.script.remove_javascript_error_handler(id1)
        driver.script.remove_javascript_error_handler(id2)


def test_add_preload_script(driver, pages):
    """Test adding a preload script."""
    function_declaration = "() => { window.preloadExecuted = true; }"

    script_id = driver.script._script._add_preload_script(function_declaration)
    assert script_id is not None
    assert isinstance(script_id, str)

    # Navigate to a page to trigger the preload script
    pages.load("blank.html")

    # Check if the preload script was executed
    result = driver.script._script._evaluate(
        "window.preloadExecuted",
        {"context": driver.current_window_handle},
        await_promise=False,
    )
    assert result.result["value"] is True


def test_add_preload_script_with_arguments(driver, pages):
    """Test adding a preload script with channel arguments."""
    function_declaration = "(channelFunc) => { channelFunc('test_value'); window.preloadValue = 'received'; }"

    arguments = [{"type": "channel", "value": {"channel": "test-channel", "ownership": "root"}}]

    script_id = driver.script._script._add_preload_script(function_declaration, arguments=arguments)
    assert script_id is not None

    pages.load("blank.html")

    result = driver.script._script._evaluate(
        "window.preloadValue",
        {"context": driver.current_window_handle},
        await_promise=False,
    )
    assert result.result["value"] == "received"


def test_add_preload_script_with_contexts(driver, pages):
    """Test adding a preload script with specific contexts."""
    function_declaration = "() => { window.contextSpecific = true; }"
    contexts = [driver.current_window_handle]

    script_id = driver.script._script._add_preload_script(function_declaration, contexts=contexts)
    assert script_id is not None

    pages.load("blank.html")

    result = driver.script._script._evaluate(
        "window.contextSpecific",
        {"context": driver.current_window_handle},
        await_promise=False,
    )
    assert result.result["value"] is True


def test_add_preload_script_with_user_contexts(driver, pages):
    """Test adding a preload script with user contexts."""
    function_declaration = "() => { window.contextSpecific = true; }"
    original_handle = driver.current_window_handle
    user_context = driver.browser.create_user_context()

    context1 = driver.browsing_context.create(type="window", user_context=user_context)
    driver.switch_to.window(context1)

    try:
        user_contexts = [user_context]

        script_id = driver.script._script._add_preload_script(function_declaration, user_contexts=user_contexts)
        assert script_id is not None

        pages.load("blank.html")

        result = driver.script._script._evaluate(
            "window.contextSpecific",
            {"context": driver.current_window_handle},
            await_promise=False,
        )
        assert result.result["value"] is True
    finally:
        driver.switch_to.window(original_handle)
        driver.browsing_context.close(context1)
        driver.browser.remove_user_context(user_context)


def test_add_preload_script_with_sandbox(driver, pages):
    """Test adding a preload script with sandbox."""
    function_declaration = "() => { window.sandboxScript = true; }"

    script_id = driver.script._script._add_preload_script(function_declaration, sandbox="test-sandbox")
    assert script_id is not None

    pages.load("blank.html")

    # calling evaluate without sandbox should return undefined
    result = driver.script._script._evaluate(
        "window.sandboxScript",
        {"context": driver.current_window_handle},
        await_promise=False,
    )
    assert result.result["type"] == "undefined"

    # calling evaluate within the sandbox should return True
    result = driver.script._script._evaluate(
        "window.sandboxScript",
        {"context": driver.current_window_handle, "sandbox": "test-sandbox"},
        await_promise=False,
    )
    assert result.result["value"] is True


def test_add_preload_script_invalid_arguments(driver):
    """Test that providing both contexts and user_contexts raises an error."""
    function_declaration = "() => {}"

    with pytest.raises(ValueError, match="Cannot specify both contexts and user_contexts"):
        driver.script._script._add_preload_script(function_declaration, contexts=["context1"], user_contexts=["user1"])


def test_remove_preload_script(driver, pages):
    """Test removing a preload script."""
    function_declaration = "() => { window.removableScript = true; }"

    script_id = driver.script._script._add_preload_script(function_declaration)
    driver.script._script._remove_preload_script(script_id=script_id)

    # Navigate to a page after removing the script
    pages.load("blank.html")

    # The script should not have executed
    result = driver.script._script._evaluate(
        "typeof window.removableScript",
        {"context": driver.current_window_handle},
        await_promise=False,
    )
    assert result.result["value"] == "undefined"


def test_evaluate_expression(driver, pages):
    """Test evaluating a simple expression."""
    pages.load("blank.html")

    result = driver.script._script._evaluate("1 + 2", {"context": driver.current_window_handle}, await_promise=False)

    assert result.realm is not None
    assert result.result["type"] == "number"
    assert result.result["value"] == 3
    assert result.exception_details is None


def test_evaluate_with_await_promise(driver, pages):
    """Test evaluating an expression that returns a promise."""
    pages.load("blank.html")

    result = driver.script._script._evaluate(
        "Promise.resolve(42)",
        {"context": driver.current_window_handle},
        await_promise=True,
    )

    assert result.result["type"] == "number"
    assert result.result["value"] == 42


def test_evaluate_with_exception(driver, pages):
    """Test evaluating an expression that throws an exception."""
    pages.load("blank.html")

    result = driver.script._script._evaluate(
        "throw new Error('Test error')",
        {"context": driver.current_window_handle},
        await_promise=False,
    )

    assert result.exception_details is not None
    assert "Test error" in str(result.exception_details)


def test_evaluate_with_result_ownership(driver, pages):
    """Test evaluating with different result ownership settings."""
    pages.load("blank.html")

    # Test with ROOT ownership
    result = driver.script._script._evaluate(
        "({ test: 'value' })",
        {"context": driver.current_window_handle},
        await_promise=False,
        result_ownership=ResultOwnership.ROOT,
    )

    # ROOT result ownership should return a handle
    assert "handle" in result.result

    # Test with NONE ownership
    result = driver.script._script._evaluate(
        "({ test: 'value' })",
        {"context": driver.current_window_handle},
        await_promise=False,
        result_ownership=ResultOwnership.NONE,
    )

    assert "handle" not in result.result
    assert result.result is not None


def test_evaluate_with_serialization_options(driver, pages):
    """Test evaluating with serialization options."""
    pages.load("shadowRootPage.html")

    serialization_options = {
        "maxDomDepth": 2,
        "maxObjectDepth": 2,
        "includeShadowTree": "all",
    }

    result = driver.script._script._evaluate(
        "document.body",
        {"context": driver.current_window_handle},
        await_promise=False,
        serialization_options=serialization_options,
    )
    root_node = result.result["value"]

    # maxDomDepth will contain a children property
    assert "children" in result.result["value"]
    # the page will have atleast one shadow root
    assert has_shadow_root(root_node)


def test_evaluate_with_user_activation(driver, pages):
    """Test evaluating with user activation."""
    pages.load("blank.html")

    result = driver.script._script._evaluate(
        "navigator.userActivation ? navigator.userActivation.isActive : false",
        {"context": driver.current_window_handle},
        await_promise=False,
        user_activation=True,
    )

    # the value should be True if user activation is active
    assert result.result["value"] is True


def test_call_function(driver, pages):
    """Test calling a function."""
    pages.load("blank.html")

    result = driver.script._script._call_function(
        "(a, b) => a + b",
        await_promise=False,
        target={"context": driver.current_window_handle},
        arguments=[{"type": "number", "value": 5}, {"type": "number", "value": 3}],
    )

    assert result.result["type"] == "number"
    assert result.result["value"] == 8


def test_call_function_with_this(driver, pages):
    """Test calling a function with a specific 'this' value."""
    pages.load("blank.html")

    # First set up an object
    driver.script._script._evaluate(
        "window.testObj = { value: 10 }",
        {"context": driver.current_window_handle},
        await_promise=False,
    )

    result = driver.script._script._call_function(
        "function() { return this.value; }",
        await_promise=False,
        target={"context": driver.current_window_handle},
        this={"type": "object", "value": [["value", {"type": "number", "value": 20}]]},
    )

    assert result.result["type"] == "number"
    assert result.result["value"] == 20


def test_call_function_with_user_activation(driver, pages):
    """Test calling a function with user activation."""
    pages.load("blank.html")

    result = driver.script._script._call_function(
        "() => navigator.userActivation ? navigator.userActivation.isActive : false",
        await_promise=False,
        target={"context": driver.current_window_handle},
        user_activation=True,
    )

    # the value should be True if user activation is active
    assert result.result["value"] is True


def test_call_function_with_serialization_options(driver, pages):
    """Test calling a function with serialization options."""
    pages.load("shadowRootPage.html")

    serialization_options = {
        "maxDomDepth": 2,
        "maxObjectDepth": 2,
        "includeShadowTree": "all",
    }

    result = driver.script._script._call_function(
        "() => document.body",
        await_promise=False,
        target={"context": driver.current_window_handle},
        serialization_options=serialization_options,
    )

    root_node = result.result["value"]

    # maxDomDepth will contain a children property
    assert "children" in result.result["value"]
    # the page will have atleast one shadow root
    assert has_shadow_root(root_node)


def test_call_function_with_exception(driver, pages):
    """Test calling a function that throws an exception."""
    pages.load("blank.html")

    result = driver.script._script._call_function(
        "() => { throw new Error('Function error'); }",
        await_promise=False,
        target={"context": driver.current_window_handle},
    )

    assert result.exception_details is not None
    assert "Function error" in str(result.exception_details)


def test_call_function_with_await_promise(driver, pages):
    """Test calling a function that returns a promise."""
    pages.load("blank.html")

    result = driver.script._script._call_function(
        "() => Promise.resolve('async result')",
        await_promise=True,
        target={"context": driver.current_window_handle},
    )

    assert result.result["type"] == "string"
    assert result.result["value"] == "async result"


def test_call_function_with_result_ownership(driver, pages):
    """Test calling a function with different result ownership settings."""
    pages.load("blank.html")

    # Call a function that returns an object with ownership "root"
    result = driver.script._script._call_function(
        "function() { return { greet: 'Hi', number: 42 }; }",
        await_promise=False,
        target={"context": driver.current_window_handle},
        result_ownership="root",
    )

    # Verify that a handle is returned
    assert result.result["type"] == "object"
    assert "handle" in result.result
    handle = result.result["handle"]

    # Use the handle in another function call
    result2 = driver.script._script._call_function(
        "function() { return this.number + 1; }",
        await_promise=False,
        target={"context": driver.current_window_handle},
        this={"handle": handle},
    )

    assert result2.result["type"] == "number"
    assert result2.result["value"] == 43


def test_get_realms(driver, pages):
    """Test getting all realms."""
    pages.load("blank.html")

    realms = driver.script._script._get_realms()

    assert len(realms) > 0
    assert all(hasattr(realm, "realm") for realm in realms)
    assert all(hasattr(realm, "origin") for realm in realms)
    assert all(hasattr(realm, "type") for realm in realms)


def test_get_realms_filtered_by_context(driver, pages):
    """Test getting realms filtered by context."""
    pages.load("blank.html")

    realms = driver.script._script._get_realms(context=driver.current_window_handle)

    assert len(realms) > 0
    # All realms should be associated with the specified context
    for realm in realms:
        if realm.context is not None:
            assert realm.context == driver.current_window_handle


def test_get_realms_filtered_by_type(driver, pages):
    """Test getting realms filtered by type."""
    pages.load("blank.html")

    realms = driver.script._script._get_realms(type=RealmType.WINDOW)

    assert len(realms) > 0
    # All realms should be of the WINDOW type
    for realm in realms:
        assert realm.type == RealmType.WINDOW


def test_disown_handles(driver, pages):
    """Test disowning handles."""
    pages.load("blank.html")

    # Create an object with root ownership (this will return a handle)
    result = driver.script._script._evaluate(
        "({foo: 'bar'})",
        target={"context": driver.current_window_handle},
        await_promise=False,
        result_ownership="root",
    )

    handle = result.result["handle"]
    assert handle is not None

    # Use the handle in a function call (this should succeed)
    result_before = driver.script._script._call_function(
        "function(obj) { return obj.foo; }",
        await_promise=False,
        target={"context": driver.current_window_handle},
        arguments=[{"handle": handle}],
    )

    assert result_before.result["value"] == "bar"

    # Disown the handle
    driver.script._script._disown(handles=[handle], target={"context": driver.current_window_handle})

    # Try using the disowned handle (this should fail)
    with pytest.raises(WebDriverException):
        driver.script._script._call_function(
            "function(obj) { return obj.foo; }",
            await_promise=False,
            target={"context": driver.current_window_handle},
            arguments=[{"handle": handle}],
        )


# Tests for high-level SCRIPT API commands - pin, unpin, and execute


def test_pin_script(driver, pages):
    """Test pinning a script."""
    function_declaration = "() => { window.pinnedScriptExecuted = 'yes'; }"

    script_id = driver.script.pin(function_declaration)
    assert script_id is not None
    assert isinstance(script_id, str)

    pages.load("blank.html")

    result = driver.script.execute("() => window.pinnedScriptExecuted")
    assert result == "yes"


def test_unpin_script(driver, pages):
    """Test unpinning a script."""
    function_declaration = "() => { window.unpinnableScript = 'executed'; }"

    script_id = driver.script.pin(function_declaration)
    driver.script.unpin(script_id)

    pages.load("blank.html")

    result = driver.script.execute("() => typeof window.unpinnableScript")
    assert result == "undefined"


def test_execute_script_with_null_argument(driver, pages):
    """Test executing script with undefined argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(arg!==null)
                throw Error("Argument should be null, but was "+arg);
            return arg;
        }""",
        None,
    )

    assert result is None


def test_execute_script_with_number_argument(driver, pages):
    """Test executing script with number argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(arg!==1.4)
                throw Error("Argument should be 1.4, but was "+arg);
            return arg;
        }""",
        1.4,
    )

    assert result == 1.4


def test_execute_script_with_nan(driver, pages):
    """Test executing script with NaN argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(!Number.isNaN(arg))
                throw Error("Argument should be NaN, but was "+arg);
            return arg;
        }""",
        float("nan"),
    )

    # JSON has no NaN, so it comes back as execute_script returns it.
    assert result is None


def test_execute_script_with_inf(driver, pages):
    """Test executing script with number argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(arg!==Infinity)
                throw Error("Argument should be Infinity, but was "+arg);
            return arg;
        }""",
        float("inf"),
    )

    assert result is None


def test_execute_script_with_minus_inf(driver, pages):
    """Test executing script with number argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(arg!==-Infinity)
                throw Error("Argument should be -Infinity, but was "+arg);
            return arg;
        }""",
        float("-inf"),
    )

    assert result is None


def test_execute_script_with_bigint_argument(driver, pages):
    """Test executing script with BigInt argument."""
    pages.load("blank.html")

    # Use a large integer that exceeds JavaScript safe integer limit
    large_int = 9007199254740992
    result = driver.script.execute(
        """(arg) => {
            if(arg !== 9007199254740992n)
                throw Error("Argument should be 9007199254740992n (BigInt), but was "+arg+" (type: "+typeof arg+")");
            return arg.toString();
        }""",
        large_int,
    )

    assert result == str(large_int)


def test_execute_script_with_boolean_argument(driver, pages):
    """Test executing script with boolean argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(arg!==true)
                throw Error("Argument should be true, but was "+arg);
            return arg;
        }""",
        True,
    )

    assert result is True


def test_execute_script_with_string_argument(driver, pages):
    """Test executing script with string argument."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(arg) => {
            if(arg!=="hello world")
                throw Error("Argument should be 'hello world', but was "+arg);
            return arg;
        }""",
        "hello world",
    )

    assert result == "hello world"


def test_execute_script_with_date_argument(driver, pages):
    """Test executing script with date argument."""
    import datetime

    pages.load("blank.html")

    date = datetime.datetime(2023, 12, 25, 10, 30, 45)
    result = driver.script.execute(
        """(arg) => {
            if(!(arg instanceof Date))
                throw Error("Argument type should be Date, but was "+
                    Object.prototype.toString.call(arg));
            if(arg.getFullYear() !== 2023)
                throw Error("Year should be 2023, but was "+arg.getFullYear());
            return arg.toISOString();
        }""",
        date,
    )

    assert result.startswith("2023-12-2")


def test_execute_script_with_array_argument(driver, pages):
    """Test executing script with array argument."""
    pages.load("blank.html")

    test_list = [1, 2, 3]

    result = driver.script.execute(
        """(arg) => {
            if(!(arg instanceof Array))
                throw Error("Argument type should be Array, but was "+
                    Object.prototype.toString.call(arg));
            if(arg.length !== 3)
                throw Error("Array should have 3 elements, but had "+arg.length);
            return arg;
        }""",
        test_list,
    )

    assert result == [1, 2, 3]


def test_execute_script_with_multiple_arguments(driver, pages):
    """Test executing script with multiple arguments."""
    pages.load("blank.html")

    result = driver.script.execute(
        """(a, b, c) => {
            if(a !== 1) throw Error("First arg should be 1");
            if(b !== "test") throw Error("Second arg should be 'test'");
            if(c !== true) throw Error("Third arg should be true");
            return a + b.length + (c ? 1 : 0);
        }""",
        1,
        "test",
        True,
    )

    assert result == 6  # 1 + 4 + 1


def test_execute_script_returns_promise(driver, pages):
    """Test executing script that returns a promise."""
    pages.load("blank.html")

    result = driver.script.execute(
        """() => {
            return Promise.resolve("async result");
        }""",
    )

    assert result == "async result"


def test_execute_script_with_exception(driver, pages):
    """Test executing script that throws an exception."""
    pages.load("blank.html")

    with pytest.raises(JavascriptException) as exc_info:
        driver.script.execute(
            """() => {
                throw new Error("Test error message");
            }""",
        )

    assert "Test error message" in str(exc_info.value)


def test_execute_script_accessing_dom(driver, pages):
    """Test executing script that accesses DOM elements."""
    pages.load("formPage.html")

    result = driver.script.execute(
        """() => {
            return document.title;
        }""",
    )

    assert result == "We Leave From Here"


def test_execute_script_passes_and_returns_elements(driver, pages):
    """Test that elements round-trip as WebElement, as with execute_script."""
    pages.load("formPage.html")
    element = driver.find_element(By.ID, "email")

    result = driver.script.execute("(el) => el.parentElement", element)

    assert isinstance(result, WebElement)
    assert result == element.find_element(By.XPATH, "..")


def test_execute_script_returns_shadow_root(driver, pages):
    """Test that a shadow root comes back as ShadowRoot, as with execute_script."""
    pages.load("shadowRootPage.html")
    host = driver.find_element(By.TAG_NAME, "custom-checkbox-element")

    shadow_root = driver.script.execute("(el) => el.shadowRoot", host)

    assert isinstance(shadow_root, ShadowRoot)
    assert shadow_root.find_element(By.CSS_SELECTOR, "input").get_attribute("type") == "checkbox"


def test_execute_script_with_nested_objects(driver, pages):
    """Test executing script with nested object arguments."""
    pages.load("blank.html")

    nested_data = {
        "user": {
            "name": "John",
            "age": 30,
            "hobbies": ["reading", "coding"],
        },
        "settings": {"theme": "dark", "notifications": True},
    }

    result = driver.script.execute(
        """(data) => {
            return {
                userName: data.user.name,
                userAge: data.user.age,
                hobbyCount: data.user.hobbies.length,
                theme: data.settings.theme
            };
        }""",
        nested_data,
    )

    assert result == {"userName": "John", "userAge": 30, "hobbyCount": 2, "theme": "dark"}


class TestBidiScriptExecution:
    """Test script execution via execute_script."""

    @pytest.fixture(autouse=True)
    def setup(self, driver, pages):
        """Setup for each test."""
        pages.load("blank.html")

    def test_execute_script_returns_string(self, driver):
        """Test executing script that returns string."""
        result = driver.execute_script("return 'hello';")
        assert result == "hello"

    def test_execute_script_returns_number(self, driver):
        """Test executing script that returns number."""
        result = driver.execute_script("return 42;")
        assert result == 42

    def test_execute_script_returns_boolean(self, driver):
        """Test executing script that returns boolean."""
        result = driver.execute_script("return true;")
        assert result is True

    def test_execute_script_returns_null(self, driver):
        """Test executing script that returns null."""
        result = driver.execute_script("return null;")
        assert result is None

    def test_execute_script_returns_object(self, driver):
        """Test executing script that returns object."""
        result = driver.execute_script("return {x: 1, y: 2};")
        assert isinstance(result, dict)
        assert result["x"] == 1

    def test_execute_script_returns_array(self, driver):
        """Test executing script that returns array."""
        result = driver.execute_script("return [1, 2, 3, 4, 5];")
        assert isinstance(result, list)
        assert len(result) == 5

    def test_execute_script_dom_query(self, driver, pages):
        """Test executing script that queries DOM."""
        pages.load("formPage.html")
        result = driver.execute_script("return document.querySelectorAll('input').length;")
        assert result > 0

    def test_execute_script_with_arguments(self, driver):
        """Test executing script with arguments."""
        result = driver.execute_script("return arguments[0] * arguments[1];", 3, 5)
        assert result == 15


class TestBidiScriptGlobalState:
    """Test script execution with global state management."""

    @pytest.fixture(autouse=True)
    def setup(self, driver, pages):
        """Setup for each test."""
        pages.load("blank.html")

    def test_global_state_persistence(self, driver):
        """Test that global state persists across script calls."""
        driver.execute_script("window.testVar = 42;")
        result = driver.execute_script("return window.testVar;")
        assert result == 42

    def test_multiple_global_variables(self, driver):
        """Test managing multiple global variables."""
        driver.execute_script(
            """
            window.var1 = 'first';
            window.var2 = 'second';
            window.var3 = 'third';
        """
        )

        result = driver.execute_script(
            """
            return {
                v1: window.var1,
                v2: window.var2,
                v3: window.var3
            };
        """
        )

        assert result["v1"] == "first"
        assert result["v2"] == "second"
        assert result["v3"] == "third"

    def test_function_definition_in_global_scope(self, driver):
        """Test defining functions in global scope."""
        driver.execute_script(
            """
            window.multiply = function(a, b) {
                return a * b;
            };
        """
        )

        result = driver.execute_script("return window.multiply(3, 7);")
        assert result == 21

    def test_complex_object_in_global_scope(self, driver):
        """Test storing complex objects globally."""
        driver.execute_script(
            """
            window.data = {
                users: [
                    {name: 'Alice', age: 30},
                    {name: 'Bob', age: 25}
                ],
                metadata: {
                    version: '1.0',
                    timestamp: Date.now()
                }
            };
        """
        )

        result = driver.execute_script("return window.data.users.length;")
        assert result == 2


class TestBidiScriptPreloadScripts:
    """Test preload script lifecycle and edge cases."""

    @pytest.fixture(autouse=True)
    def setup(self, driver, pages):
        """Setup for each test."""
        pages.load("blank.html")

    def test_multiple_preload_scripts(self, driver, pages):
        """Test adding multiple preload scripts."""
        id1 = driver.script._script._add_preload_script("() => { window.test1 = 'loaded'; }")
        id2 = driver.script._script._add_preload_script("() => { window.test2 = 'loaded'; }")

        try:
            pages.load("blank.html")

            result1 = driver.script._script._evaluate(
                "window.test1",
                {"context": driver.current_window_handle},
                await_promise=False,
            )
            result2 = driver.script._script._evaluate(
                "window.test2",
                {"context": driver.current_window_handle},
                await_promise=False,
            )

            assert result1.result["value"] == "loaded"
            assert result2.result["value"] == "loaded"
        finally:
            driver.script._script._remove_preload_script(script_id=id1)
            driver.script._script._remove_preload_script(script_id=id2)

    def test_preload_script_with_function(self, driver, pages):
        """Test preload script defining functions."""
        script_id = driver.script._script._add_preload_script("() => { window.customFunc = (x) => x * 2; }")

        try:
            pages.load("blank.html")
            result = driver.script._script._evaluate(
                "window.customFunc(5)",
                {"context": driver.current_window_handle},
                await_promise=False,
            )
            assert result.result["value"] == 10
        finally:
            driver.script._script._remove_preload_script(script_id=script_id)

    def test_preload_script_removal_prevents_execution(self, driver, pages):
        """Test that removing preload script prevents its execution."""
        script_id = driver.script._script._add_preload_script("() => { window.shouldNotExist = true; }")
        driver.script._script._remove_preload_script(script_id=script_id)

        pages.load("blank.html")
        result = driver.script._script._evaluate(
            "typeof window.shouldNotExist",
            {"context": driver.current_window_handle},
            await_promise=False,
        )
        assert result.result["value"] == "undefined"

    def test_preload_script_with_dom_manipulation(self, driver, pages):
        """Test preload script that manipulates DOM."""
        script_id = driver.script._script._add_preload_script(
            """
            () => {
                document.addEventListener('DOMContentLoaded', function() {
                    var div = document.createElement('div');
                    div.id = 'injected-element';
                    div.textContent = 'injected';
                    document.body.appendChild(div);
                });
            }
        """
        )

        try:
            pages.load("blank.html")
            element = driver.find_element(By.ID, "injected-element")
            assert element is not None
            assert element.text == "injected"
        finally:
            driver.script._script._remove_preload_script(script_id=script_id)


class TestBidiScriptContextManagement:
    """Test script execution across browsing contexts."""

    @pytest.fixture(autouse=True)
    def setup(self, driver, pages):
        """Setup for each test."""
        pages.load("blank.html")

    def test_script_executes_in_current_context(self, driver):
        """Test that scripts execute in the current browsing context."""
        # Set variable in current context
        driver.execute_script("window.contextVar = 'main';")

        # Verify it's accessible
        result = driver.execute_script("return window.contextVar;")
        assert result == "main"

    def test_multiple_navigations_maintain_context(self, driver, pages):
        """Test script context changes with navigation."""
        # Load first page
        pages.load("blank.html")
        driver.execute_script("window.page = 'blank';")

        # Load second page - context should reset
        pages.load("formPage.html")
        result = driver.execute_script("return window.page;")
        assert result is None

        # Set new value
        driver.execute_script("window.page = 'form';")
        result = driver.execute_script("return window.page;")
        assert result == "form"

    def test_script_can_access_dom_elements(self, driver, pages):
        """Test that scripts can access and manipulate DOM."""
        pages.load("formPage.html")

        # Find element count
        result = driver.execute_script(
            """
            return document.querySelectorAll('input[type="text"]').length;
        """
        )
        assert result > 0

    def test_script_context_with_console_handler(self, driver, pages):
        """Test script execution with console message handler active."""
        log_entries = []
        handler_id = driver.script.add_console_message_handler(log_entries.append)

        try:
            pages.load("bidi/logEntryAdded.html")
            driver.execute_script("console.log('test message');")

            # Give some time for handler to capture
            WebDriverWait(driver, 3).until(lambda _: log_entries)
            assert len(log_entries) > 0
        finally:
            driver.script.remove_console_message_handler(handler_id)

    def test_script_error_handler_active(self, driver, pages):
        """Test script execution with error handler active."""
        errors = []
        handler_id = driver.script.add_javascript_error_handler(errors.append)

        try:
            pages.load("bidi/logEntryAdded.html")
            # Click element that triggers JS error
            driver.find_element(By.ID, "jsException").click()

            # Give time for error handler to capture
            WebDriverWait(driver, 5).until(lambda _: errors)
            assert len(errors) > 0
        finally:
            driver.script.remove_javascript_error_handler(handler_id)


class TestBidiScriptComplexOperations:
    """Test complex script operations and edge cases."""

    @pytest.fixture(autouse=True)
    def setup(self, driver, pages):
        """Setup for each test."""
        pages.load("blank.html")

    def test_execute_script_with_timeout(self, driver):
        """Test script execution within time constraints."""
        # Execute script that completes quickly
        result = driver.execute_script(
            """
            return new Promise((resolve) => {
                setTimeout(() => resolve('completed'), 10);
            });
        """
        )
        # Note: synchronous execute_script may not wait for promises
        # This just tests that the method handles the call
        assert result is not None

    def test_execute_script_with_dom_creation(self, driver):
        """Test script that creates and manipulates DOM."""
        driver.execute_script(
            """
            const div = document.createElement('div');
            div.id = 'created-element';
            div.textContent = 'Created by script';
            document.body.appendChild(div);
        """
        )

        # Verify element was created
        result = driver.execute_script(
            """
            const elem = document.getElementById('created-element');
            return elem ? elem.textContent : null;
        """
        )
        assert result == "Created by script"

    def test_execute_script_with_nested_objects(self, driver):
        """Test script that returns deeply nested objects."""
        result = driver.execute_script(
            """
            return {
                level1: {
                    level2: {
                        level3: {
                            value: 'deep'
                        }
                    }
                }
            };
        """
        )

        assert result["level1"]["level2"]["level3"]["value"] == "deep"

    def test_execute_script_with_exception_handling(self, driver):
        """Test script that handles exceptions internally."""
        result = driver.execute_script(
            """
            try {
                throw new Error('test error');
            } catch (e) {
                return 'error caught: ' + e.message;
            }
        """
        )
        assert "error caught" in result


class TestBidiScriptErrorHandling:
    """Test script error and logging scenarios."""

    @pytest.fixture(autouse=True)
    def setup(self, driver, pages):
        """Setup for each test."""
        pages.load("blank.html")

    def test_script_error_handler_captures_errors(self, driver, pages):
        """Test that error handler can capture script errors."""
        errors = []

        def error_handler(entry):
            errors.append(entry)

        handler_id = driver.script.add_javascript_error_handler(error_handler)

        try:
            pages.load("bidi/logEntryAdded.html")
            driver.find_element(By.ID, "jsException").click()

            WebDriverWait(driver, 5).until(lambda _: errors)
            assert len(errors) > 0
        finally:
            driver.script.remove_javascript_error_handler(handler_id)

    def test_multiple_error_handlers(self, driver, pages):
        """Test multiple error handlers can be registered."""
        errors1 = []
        errors2 = []

        handler_id1 = driver.script.add_javascript_error_handler(errors1.append)
        handler_id2 = driver.script.add_javascript_error_handler(errors2.append)

        try:
            pages.load("bidi/logEntryAdded.html")
            driver.find_element(By.ID, "jsException").click()

            # Both handlers should receive events when error occurs
            WebDriverWait(driver, 5).until(lambda _: len(errors1) > 0 and len(errors2) > 0)
            assert len(errors1) > 0
            assert len(errors2) > 0
        finally:
            driver.script.remove_javascript_error_handler(handler_id1)
            driver.script.remove_javascript_error_handler(handler_id2)

    def test_console_message_with_logging(self, driver, pages):
        """Test console message handler with actual logging."""
        log_entries = []
        handler_id = driver.script.add_console_message_handler(log_entries.append)

        try:
            pages.load("bidi/logEntryAdded.html")
            driver.find_element(By.ID, "consoleLog").click()

            WebDriverWait(driver, 5).until(lambda _: log_entries)
            assert len(log_entries) > 0
        finally:
            driver.script.remove_console_message_handler(handler_id)

    def test_execute_script_syntax_error(self, driver):
        """Test executing script with syntax errors."""
        # This should raise an exception
        with pytest.raises(JavascriptException):
            driver.execute_script("{{invalid syntax}}")


class TestBidiDomMutationHandler:
    """Tests for add_dom_mutation_handler and remove_dom_mutation_handler."""

    @pytest.fixture(autouse=True)
    def load_page(self, driver, pages):
        pages.load("dynamic.html")

    def test_add_dom_mutation_handler(self, driver):
        """Test that add_dom_mutation_handler fires when a DOM attribute changes."""
        from selenium.webdriver.common.bidi.script import DomMutation

        mutations = []
        handler_id = driver.script.add_dom_mutation_handler(mutations.append)

        try:
            # Reveal the hidden element — this changes the style attribute
            driver.find_element(By.ID, "reveal").click()
            WebDriverWait(driver, 10).until(lambda _: len(mutations) > 0)

            assert len(mutations) > 0
            mutation = mutations[0]
            assert isinstance(mutation, DomMutation)
            assert mutation.element_id is not None
            assert mutation.attribute_name == "style"
            # Firefox BiDi may return None for old_value; accept either case
            if mutation.old_value is not None:
                assert "display" in mutation.old_value.lower()
                assert "none" in mutation.old_value.lower()
            assert mutation.current_value in (None, "")
        finally:
            driver.script.remove_dom_mutation_handler(handler_id)

    def test_remove_dom_mutation_handler(self, driver):
        """Test that remove_dom_mutation_handler stops further callbacks."""
        mutations = []
        handler_id = driver.script.add_dom_mutation_handler(mutations.append)
        driver.script.remove_dom_mutation_handler(handler_id)

        # Trigger a mutation after the handler was removed
        driver.find_element(By.ID, "reveal").click()

        # Wait for the DOM mutation to actually complete, then assert no callback fired.
        # If the subscription was properly removed, events should not arrive at all.
        WebDriverWait(driver, 10).until(lambda d: d.find_element(By.ID, "revealed").is_displayed())
        assert len(mutations) == 0

    def test_add_multiple_dom_mutation_handlers(self, driver):
        """Test that multiple handlers all receive mutations."""
        mutations1 = []
        mutations2 = []
        id1 = driver.script.add_dom_mutation_handler(mutations1.append)
        id2 = driver.script.add_dom_mutation_handler(mutations2.append)

        try:
            driver.find_element(By.ID, "reveal").click()
            WebDriverWait(driver, 10).until(lambda _: len(mutations1) > 0 and len(mutations2) > 0)

            assert len(mutations1) > 0
            assert len(mutations2) > 0
        finally:
            driver.script.remove_dom_mutation_handler(id1)
            driver.script.remove_dom_mutation_handler(id2)

    def test_dom_mutation_handler_child_list(self, driver):
        """Handlers registered for childList receive added-node mutations."""
        mutations = []
        handler_id = driver.script.add_dom_mutation_handler(mutations.append, mutation_types=("childList",))

        try:
            driver.find_element(By.ID, "adder").click()
            WebDriverWait(driver, 10).until(lambda _: any(m.type == "childList" for m in mutations))

            mutation = next(m for m in mutations if m.type == "childList")
            assert mutation.added_nodes
            added = mutation.added_nodes[0]
            assert added.get("nodeName") == "DIV"
            assert added.get("id") is not None
        finally:
            driver.script.remove_dom_mutation_handler(handler_id)

    def test_dom_mutation_handler_character_data(self, driver):
        """Handlers registered for characterData receive text mutations."""
        driver.execute_script(
            "var el = document.createElement('div');"
            "el.id = 'cdata';"
            "el.textContent = 'before';"
            "document.body.appendChild(el);"
        )
        mutations = []
        handler_id = driver.script.add_dom_mutation_handler(mutations.append, mutation_types="characterData")

        try:
            driver.execute_script("document.getElementById('cdata').firstChild.data = 'after';")
            WebDriverWait(driver, 10).until(lambda _: any(m.type == "characterData" for m in mutations))

            mutation = next(m for m in mutations if m.type == "characterData")
            assert mutation.current_value == "after"
            assert mutation.old_value == "before"
            assert mutation.element_id is not None
        finally:
            driver.script.remove_dom_mutation_handler(handler_id)

    def test_dom_mutation_handlers_only_receive_requested_types(self, driver):
        """Each handler only receives the mutation types it registered for.

        In particular the default (attributes-only) handler never receives
        childList or characterData payloads.
        """
        attribute_mutations = []
        child_list_mutations = []
        id1 = driver.script.add_dom_mutation_handler(attribute_mutations.append)
        id2 = driver.script.add_dom_mutation_handler(child_list_mutations.append, mutation_types="childList")

        try:
            driver.find_element(By.ID, "adder").click()
            WebDriverWait(driver, 10).until(lambda _: child_list_mutations)

            assert all(m.type == "attributes" for m in attribute_mutations)
            assert all(m.type == "childList" for m in child_list_mutations)
        finally:
            driver.script.remove_dom_mutation_handler(id1)
            driver.script.remove_dom_mutation_handler(id2)

    def test_clear_dom_mutation_handlers(self, driver):
        """clear_dom_mutation_handlers removes every mutation handler."""
        mutations = []
        driver.script.add_dom_mutation_handler(mutations.append)
        driver.script.add_dom_mutation_handler(mutations.append, mutation_types="childList")

        driver.script.clear_dom_mutation_handlers()

        driver.find_element(By.ID, "reveal").click()
        WebDriverWait(driver, 10).until(lambda d: d.find_element(By.ID, "revealed").is_displayed())
        assert mutations == []


class TestBidiScriptAlignment:
    """Tests for the cross-binding API design surface.

    Covers ScriptError/ConsoleMessage handlers with clear_* counterparts,
    and PinnedScript/ScriptResult.
    """

    def test_error_handler_receives_script_error(self, driver, pages):
        from selenium.webdriver.remote.script import Registration, ScriptError

        pages.load("bidi/logEntryAdded.html")
        errors = []
        handler = driver.script.add_javascript_error_handler(errors.append)

        try:
            assert isinstance(handler, Registration)
            driver.find_element(By.ID, "jsException").click()
            WebDriverWait(driver, 5).until(lambda _: errors)

            error = errors[0]
            assert isinstance(error, ScriptError)
            assert error.message == "Error: Not working"
            assert "logEntryAdded" in str(error.stacktrace)
            assert error.window_handle == driver.current_window_handle
        finally:
            driver.script.remove_javascript_error_handler(handler)

    def test_console_handler_receives_console_message(self, driver, pages):
        from selenium.webdriver.remote.script import ConsoleMessage, Registration

        pages.load("bidi/logEntryAdded.html")
        messages = []
        handler = driver.script.add_console_message_handler(messages.append)

        try:
            assert isinstance(handler, Registration)
            driver.find_element(By.ID, "consoleLog").click()
            WebDriverWait(driver, 5).until(lambda _: messages)

            message = messages[0]
            assert isinstance(message, ConsoleMessage)
            assert message.level == "info"
            assert message.text == "Hello, world!"
            assert message.type == "console"
            assert message.window_handle == driver.current_window_handle
        finally:
            driver.script.remove_console_message_handler(handler)

    def test_console_message_from_iframe_names_its_window(self, driver, pages):
        pages.load("blank.html")
        messages = []
        handler = driver.script.add_console_message_handler(messages.append)

        try:
            driver.execute_script(
                "const frame = document.createElement('iframe');"
                "frame.srcdoc = '<script>console.log(\"from frame\")</' + 'script>';"
                "document.body.appendChild(frame);"
            )
            WebDriverWait(driver, 5).until(lambda _: [m for m in messages if m.text == "from frame"])

            message = next(m for m in messages if m.text == "from frame")
            assert message.window_handle == driver.current_window_handle
            assert message.frame is not None
            assert message.frame != driver.current_window_handle
        finally:
            driver.script.remove_console_message_handler(handler)

    def test_deprecated_handler_names_still_work(self, driver, pages):
        pages.load("bidi/logEntryAdded.html")
        messages = []
        errors = []
        with pytest.warns(DeprecationWarning, match="add_console_handler"):
            console_handler = driver.script.add_console_handler(messages.append)
        with pytest.warns(DeprecationWarning, match="add_error_handler"):
            error_handler = driver.script.add_error_handler(errors.append)

        try:
            driver.find_element(By.ID, "consoleLog").click()
            driver.find_element(By.ID, "jsException").click()
            WebDriverWait(driver, 5).until(lambda _: messages and errors)

            assert messages[0].text == "Hello, world!"
            assert errors[0].message == "Error: Not working"
        finally:
            with pytest.warns(DeprecationWarning, match="remove_console_handler"):
                driver.script.remove_console_handler(console_handler)
            with pytest.warns(DeprecationWarning, match="remove_error_handler"):
                driver.script.remove_error_handler(error_handler)

    def test_clear_console_handlers(self, driver, pages):
        pages.load("bidi/logEntryAdded.html")
        messages = []
        errors = []
        driver.script.add_console_message_handler(messages.append)
        driver.script.add_console_message_handler(messages.append)
        sentinel = driver.script.add_javascript_error_handler(errors.append)

        try:
            driver.script.clear_console_handlers()

            driver.find_element(By.ID, "consoleLog").click()
            # The error sentinel proves log events still flow after the clear.
            driver.find_element(By.ID, "jsException").click()
            WebDriverWait(driver, 5).until(lambda _: errors)

            assert messages == []
        finally:
            driver.script.remove_javascript_error_handler(sentinel)

    def test_clear_error_handlers(self, driver, pages):
        pages.load("bidi/logEntryAdded.html")
        messages = []
        errors = []
        driver.script.add_javascript_error_handler(errors.append)
        driver.script.add_javascript_error_handler(errors.append)
        sentinel = driver.script.add_console_message_handler(messages.append)

        try:
            driver.script.clear_error_handlers()

            driver.find_element(By.ID, "jsException").click()
            # The console sentinel proves log events still flow after the clear.
            driver.find_element(By.ID, "consoleLog").click()
            WebDriverWait(driver, 5).until(lambda _: messages)

            assert errors == []
        finally:
            driver.script.remove_console_message_handler(sentinel)

    def test_pin_returns_pinned_script(self, driver, pages):
        from selenium.webdriver.common.bidi.script import PinnedScript

        pages.load("xhtmlTest.html")
        pinned = driver.script.pin("function getTitle() { return document.title; }")

        try:
            assert isinstance(pinned, PinnedScript)
            assert isinstance(pinned, str)
            assert pinned.id == str(pinned)
            assert "getTitle" in pinned.source
        finally:
            driver.script.unpin(pinned)

    def test_execute_pinned_script_returns_script_result(self, driver, pages):
        from selenium.webdriver.common.bidi.script import ScriptResult

        pages.load("xhtmlTest.html")
        pinned = driver.script.pin("function getTitle() { return document.title; }")

        try:
            with pytest.warns(DeprecationWarning, match="code to run alongside a pinned script"):
                result = driver.script.execute(pinned, "return getTitle();")

            assert isinstance(result, ScriptResult)
            assert result.error is None
            assert result.value == "XHTML Test Page"
        finally:
            driver.script.unpin(pinned)

    def test_execute_pinned_script_reports_error(self, driver, pages):
        from selenium.webdriver.common.bidi.script import ScriptError

        pages.load("xhtmlTest.html")
        pinned = driver.script.pin("function getTitle() { return document.title; }")

        try:
            with pytest.warns(DeprecationWarning, match="code to run alongside a pinned script"):
                result = driver.script.execute(pinned, "return missingFunction();")

            assert result.value is None
            assert isinstance(result.error, ScriptError)
            assert "missingFunction" in result.error.message
        finally:
            driver.script.unpin(pinned)


class TestScriptDecisionRecord:
    """driver.script as docs/decisions/17776-bidi-script.md defines it."""

    def test_execute_takes_a_function_body(self, driver, pages):
        pages.load("xhtmlTest.html")

        assert driver.script.execute("return document.title", body=True) == "XHTML Test Page"
        assert driver.script.execute("return arguments[0] + arguments[1]", 1, 2, body=True) == 3

    def test_execute_raises_for_a_body_sent_as_a_function(self, driver, pages):
        pages.load("blank.html")

        with pytest.raises(JavascriptException):
            driver.script.execute("return document.title")

    def test_execute_raises_for_an_element_no_longer_on_the_page(self, driver, pages):
        pages.load("xhtmlTest.html")

        with pytest.raises(StaleElementReferenceException):
            driver.script.execute("() => document.createElement('div')")

    def test_execute_runs_in_the_frame_the_driver_switched_into(self, driver, pages):
        pages.load("iframes.html")
        driver.switch_to.frame("iframe1")

        try:
            assert driver.script.execute("() => window !== window.top") is True
        finally:
            driver.switch_to.default_content()

    def test_execute_times_out_after_the_script_timeout(self, driver, pages):
        pages.load("blank.html")
        driver.set_script_timeout(0.5)

        try:
            with pytest.raises(TimeoutException):
                driver.script.execute("() => new Promise(() => {})")
        finally:
            driver.set_script_timeout(30)

    def test_sandbox_keeps_its_own_globals(self, driver, pages):
        pages.load("blank.html")

        driver.script.execute("() => { window.onlyInSandbox = 1 }", sandbox="mine")

        assert driver.script.execute("() => window.onlyInSandbox", sandbox="mine") == 1
        assert driver.script.execute("() => typeof window.onlyInSandbox") == "undefined"

    def test_pinned_script_with_parameters_waits_to_be_called(self, driver, pages):
        pinned = driver.script.pin("(el) => { window.pinnedCalls = (window.pinnedCalls || 0) + 1; return el.tagName }")

        try:
            pages.load("xhtmlTest.html")

            assert driver.script.execute("() => window.pinnedCalls") is None
            assert driver.script.execute(pinned, driver.find_element(By.TAG_NAME, "body")) == "BODY"
            assert driver.script.execute("() => window.pinnedCalls") == 1
        finally:
            driver.script.unpin(pinned)

    def test_pinned_script_without_parameters_runs_on_each_load(self, driver, pages):
        pinned = driver.script.pin("() => (window.pinnedRuns = (window.pinnedRuns || 0) + 1)")

        try:
            pages.load("blank.html")

            assert driver.script.execute("() => window.pinnedRuns") == 1
            assert driver.script.execute(pinned) == 2
        finally:
            driver.script.unpin(pinned)

    def test_run_on_load_false_keeps_a_pinned_script_from_running(self, driver, pages):
        pinned = driver.script.pin("() => document.links.length", run_on_load=False)

        try:
            pages.load("xhtmlTest.html")

            assert driver.script.execute(pinned) > 0
        finally:
            driver.script.unpin(pinned)

    def test_execute_raises_on_a_page_loaded_before_pin(self, driver, pages):
        pages.load("blank.html")
        pinned = driver.script.pin("(a) => a")

        try:
            with pytest.raises(InvalidArgumentException):
                driver.script.execute(pinned, 1)
        finally:
            driver.script.unpin(pinned)

    def test_pin_raises_when_the_source_does_not_compile(self, driver, pages):
        pages.load("blank.html")

        with pytest.raises(JavascriptException):
            driver.script.pin("return 1")

    def test_event_handler_receives_emitted_values(self, driver, pages):
        pages.load("blank.html")
        events = []
        handler = driver.script.add_event_handler(
            "(emit) => { window.emitToSelenium = emit }",
            lambda value, window_handle: events.append((value, window_handle)),
        )

        try:
            driver.script.execute("() => window.emitToSelenium({answer: 42, where: document.body})")
            WebDriverWait(driver, 5).until(lambda _: events)

            value, window_handle = events[0]
            assert value["answer"] == 42
            assert isinstance(value["where"], WebElement)
            assert window_handle == driver.current_window_handle
        finally:
            driver.script.remove_event_handler(handler)

    def test_event_handler_is_armed_again_on_each_load(self, driver, pages):
        events = []
        handler = driver.script.add_event_handler(
            "(emit) => emit(location.pathname)", lambda value, window_handle: events.append(value)
        )

        try:
            pages.load("blank.html")
            WebDriverWait(driver, 5).until(lambda _: any("blank.html" in value for value in events))
        finally:
            driver.script.remove_event_handler(handler)

    def test_console_handler_given_a_window_ignores_other_windows(self, driver, pages):
        pages.load("bidi/logEntryAdded.html")
        original = driver.current_window_handle
        messages = []
        handler = driver.script.add_console_message_handler(messages.append, window_handle=original)

        try:
            driver.switch_to.new_window("tab")
            other = driver.current_window_handle
            driver.script.execute("() => console.log('from the other tab')")
            driver.close()
            driver.switch_to.window(original)
            driver.find_element(By.ID, "consoleLog").click()
            WebDriverWait(driver, 5).until(lambda _: messages)

            assert other != original
            assert [message.text for message in messages] == ["Hello, world!"]
        finally:
            driver.script.remove_console_message_handler(handler)
