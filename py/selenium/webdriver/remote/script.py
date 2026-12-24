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

"""The supported script API, returned by ``driver.script``.

Pinned scripts, script execution and console, JavaScript-error, DOM-mutation
and page-defined event handlers. Nothing here hands back a protocol type:
results are plain Python values and elements come back as ``WebElement``, as
with ``execute_script``.
See https://github.com/SeleniumHQ/selenium/blob/trunk/docs/decisions/17670-bidi-implementation-boundaries.md
and https://github.com/SeleniumHQ/selenium/blob/trunk/docs/decisions/17776-bidi-script.md
"""

from __future__ import annotations

import datetime
import json
import logging
import math
import pkgutil
import threading
import uuid
import warnings
from collections.abc import Callable, Generator, Iterable
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

from selenium.common.exceptions import (
    DetachedShadowRootException,
    InvalidArgumentException,
    JavascriptException,
    NoSuchWindowException,
    StaleElementReferenceException,
    TimeoutException,
    WebDriverException,
)

if TYPE_CHECKING:
    from selenium.webdriver.remote.webdriver import WebDriver

logger = logging.getLogger(__name__)

BIDI_IMPLEMENTATION_DOC_URL = "https://www.selenium.dev/documentation/warnings/bidi-implementation/"

_MAX_SAFE_INTEGER = 9007199254740991
_SPECIAL_NUMBERS = {"NaN": math.nan, "-0": -0.0, "Infinity": math.inf, "-Infinity": -math.inf}
_LIST_TYPES = ("array", "set", "nodelist", "htmlcollection")
_ELEMENT_NODE = 1
_DOCUMENT_FRAGMENT_NODE = 11

# JSON has no NaN or Infinity, so execute_script returns them as null, and -0 as 0.
_JSON_SPECIAL_NUMBERS: dict[str, Any] = {"NaN": None, "-0": 0, "Infinity": None, "-Infinity": None}
_JSON_LIST_TYPES = ("array", "nodelist", "htmlcollection")
_WINDOW_KEY = "window-fcc6-11e5-b4f8-330a88ab9d7f"
_FRAME_KEY = "frame-075b-4da1-b6ba-e579c2d3230a"
_CLONE_ERRORS: dict[str, type[WebDriverException]] = {
    "stale element reference": StaleElementReferenceException,
    "detached shadow root": DetachedShadowRootException,
    "javascript error": JavascriptException,
}

# Scripts Selenium injects on its own behalf stay out of the page's globals.
_SANDBOX = "selenium"
_PINNED = "globalThis[Symbol.for('selenium.pinned')]"
_STARTED = "(globalThis[Symbol.for('selenium.started')] ??= new Set())"
_MESSAGE_EVENT = "script.message"

# Replacements named in the warning when a removed protocol command is called
# through driver.script; anything not listed has no supported replacement.
_REPLACEMENTS = {
    "evaluate": "driver.script.execute() or driver.execute_script()",
    "call_function": "driver.script.execute() or driver.execute_script()",
    "add_preload_script": "driver.script.pin()",
    "remove_preload_script": "driver.script.unpin()",
}


class StackTrace(dict):
    """A JavaScript stack trace.

    ``str()`` gives one ``at function (url:line:col)`` line per frame, and
    ``frames`` lists the frames. It is also the mapping the browser reported,
    so code that reads ``stacktrace["callFrames"]`` keeps working.
    """

    @property
    def frames(self) -> list[dict]:
        """The stack frames, innermost first."""
        frames = self.get("callFrames")
        return [frame for frame in frames if isinstance(frame, dict)] if isinstance(frames, list) else []

    def __str__(self) -> str:
        return "\n".join(
            f"    at {frame.get('functionName') or '<anonymous>'} "
            f"({frame.get('url')}:{frame.get('lineNumber')}:{frame.get('columnNumber')})"
            for frame in self.frames
        )


@dataclass
class ConsoleMessage:
    """A console message observed in the browser.

    Delivered to handlers added with ``driver.script.add_console_message_handler()``.

    Attributes:
        level: Console level (``debug``, ``info``, ``warn`` or ``error``).
        text: The console message text.
        source: Deprecated; use ``window_handle`` to tell where the message
            came from. A console message carries no stack trace.
        line_number: Deprecated.
        column_number: Deprecated.
        stack_trace: Deprecated.
        timestamp: Time the entry was generated, in milliseconds since epoch.
        method: The console method used (e.g. ``log``, ``warn``).
        args: The arguments passed to the console call.
        window_handle: Handle of the window the message came from, or ``None``
            if the window closed before it could be identified.
        type: The kind of log entry, always ``console``.
        frame: Identifier of the iframe the message came from, or ``None``
            when it came from the window's own document.
    """

    level: str | None = None
    text: str | None = None
    source: Any = None
    line_number: int | None = None
    column_number: int | None = None
    stack_trace: Any = None
    timestamp: float | None = None
    method: str | None = None
    args: list[Any] | None = None
    window_handle: str | None = None
    type: str = "console"
    frame: str | None = None


@dataclass
class ScriptError:
    """A JavaScript error observed in the browser.

    Delivered to handlers added with
    ``driver.script.add_javascript_error_handler()``, and reported by
    ``ScriptResult.error``.

    Attributes:
        message: The error message.
        source: Deprecated; read the top frame of ``stacktrace`` instead.
        line_number: Deprecated; read the top frame of ``stacktrace`` instead.
        column_number: Deprecated; read the top frame of ``stacktrace`` instead.
        stack_trace: Deprecated; use ``str(stacktrace)`` instead.
        timestamp: Time the entry was generated, in milliseconds since epoch.
        stacktrace: The ``StackTrace`` where the error was thrown, or ``None``
            when the browser reported none.
        window_handle: Handle of the window the error came from, or ``None``
            if the window closed before it could be identified.
        frame: Identifier of the iframe the error came from, or ``None``
            when it came from the window's own document.
    """

    message: str | None = None
    source: Any = None
    line_number: int | None = None
    column_number: int | None = None
    stack_trace: Any = None
    timestamp: float | None = None
    stacktrace: StackTrace | None = None
    window_handle: str | None = None
    frame: str | None = None


@dataclass
class ScriptResult:
    """Result of executing code with a pinned script in scope, without raising on failure.

    Attributes:
        value: The value the code returned, converted as ``execute_script``
            converts it, or ``None`` when the code raised.
        error: A :class:`ScriptError` describing the failure, or ``None``
            on success.
        realm: Deprecated; an implementation detail that will be removed.
    """

    value: Any | None = None
    error: ScriptError | None = None
    realm: str | None = None


@dataclass
class DomMutation:
    """Represents a DOM mutation event from add_dom_mutation_handler.

    Attributes:
        element_id: The ``data-__webdriver_id`` attribute value set on the
            mutated element by the MutationObserver. Use this to locate the
            element from the main thread if needed.  For ``characterData``
            mutations this identifies the parent element of the text node.
        attribute_name: The name of the changed attribute (``attributes``
            mutations only).
        current_value: The value after the mutation (attribute value or
            character data; ``None`` if the attribute was removed).
        old_value: The value before the mutation.
        type: The mutation type: ``attributes``, ``childList`` or
            ``characterData``.
        target: Same identifier as ``element_id``; named per the
            cross-binding API design.
        added_nodes: Node descriptors added by a ``childList`` mutation.
            Element descriptors carry ``nodeType``/``nodeName``/``id``
            (a ``data-__webdriver_id`` value); other nodes carry
            ``nodeType``/``nodeName``/``value``.
        removed_nodes: Node descriptors removed by a ``childList`` mutation.
        window_handle: Handle of the window the mutation happened in, also
            for a mutation in one of its iframes, or ``None`` if the window
            closed before it could be identified.
    """

    element_id: str | None = None
    attribute_name: str | None = None
    current_value: str | None = None
    old_value: str | None = None
    type: str | None = None
    target: str | None = None
    added_nodes: list[Any] = field(default_factory=list)
    removed_nodes: list[Any] = field(default_factory=list)
    window_handle: str | None = None


class PinnedScript(str):
    """A pinned script, as returned by ``driver.script.pin()``.

    Pass it to ``driver.script.execute()`` to call the pinned function, and to
    ``driver.script.unpin()`` to remove it. Subclasses ``str`` so existing
    code that treats the return value of ``pin()`` as a plain script ID string
    keeps working.
    """

    _source: str | None
    _realm: str | None
    _key: str | None
    _sandbox: str | None
    _arity: int | None

    def __new__(
        cls,
        script_id: str,
        source: str | None = None,
        realm: str | None = None,
        key: str | None = None,
        sandbox: str | None = None,
        arity: int | None = None,
    ):
        instance = super().__new__(cls, script_id)
        instance._source = source
        instance._realm = realm
        # Where each page keeps the pinned function; None for a script not pinned through driver.script.
        instance._key = key
        instance._sandbox = sandbox
        # How many parameters the pinned function declares.
        instance._arity = arity
        return instance

    @property
    def id(self) -> str:
        """The unique identifier of the pinned script."""
        return str(self)

    @property
    def source(self) -> str | None:
        """The JavaScript source the script was pinned with."""
        return self._source

    @property
    def realm(self) -> str | None:
        """Deprecated: an implementation detail that is never populated by ``pin()``."""
        warnings.warn(
            "PinnedScript.realm is deprecated and will be removed; it is an implementation detail",
            DeprecationWarning,
            stacklevel=2,
        )
        return self._realm

    def __repr__(self) -> str:
        return f"PinnedScript(id={str.__repr__(self)})"


def serialize_argument(value: Any) -> Any:
    """Convert a Python value into a script argument.

    Accepts what ``execute_script`` accepts: ``None``, ``bool``, ``int``,
    ``float`` (including ``NaN`` and infinities), ``str``, lists and tuples,
    dicts, ``datetime.datetime``, ``WebElement`` and ``ShadowRoot``.
    """
    from selenium.webdriver.remote.shadowroot import ShadowRoot
    from selenium.webdriver.remote.webelement import WebElement

    if value is None:
        return {"type": "null"}
    if isinstance(value, bool):
        return {"type": "boolean", "value": value}
    if isinstance(value, datetime.datetime):
        return {"type": "date", "value": value.isoformat()}
    if isinstance(value, float):
        if math.isnan(value):
            return {"type": "number", "value": "NaN"}
        if math.isinf(value):
            return {"type": "number", "value": "Infinity" if value > 0 else "-Infinity"}
        return {"type": "number", "value": value}
    if isinstance(value, int):
        if abs(value) > _MAX_SAFE_INTEGER:
            return {"type": "bigint", "value": str(value)}
        return {"type": "number", "value": value}
    if isinstance(value, str):
        return {"type": "string", "value": value}
    if isinstance(value, (list, tuple)):
        return {"type": "array", "value": [serialize_argument(v) for v in value]}
    if isinstance(value, dict):
        return {"type": "object", "value": [[str(k), serialize_argument(v)] for k, v in value.items()]}
    if isinstance(value, (WebElement, ShadowRoot)):
        return {"sharedId": value.id}
    return value


def deserialize_result(value: Any, driver: WebDriver | None = None) -> Any:
    """Convert a script result into the Python value ``execute_script`` would return.

    Primitives map to their Python types, arrays and sets to lists, objects
    and maps to dicts, element nodes to ``WebElement`` and shadow roots to
    ``ShadowRoot`` (when a driver is given) and windows to their window handle. Values with no JSON form, such
    as functions, promises and symbols, become ``None``.
    """
    if not isinstance(value, dict) or "type" not in value:
        return value
    kind = value["type"]
    inner = value.get("value")
    if kind in ("string", "boolean", "date"):
        return inner
    if kind == "number":
        return _SPECIAL_NUMBERS.get(inner, inner) if isinstance(inner, str) else inner
    if kind == "bigint":
        return int(inner) if inner is not None else None
    if kind in _LIST_TYPES:
        return [deserialize_result(item, driver) for item in inner or []]
    if kind in ("object", "map"):
        result = {}
        for key, item in inner or []:
            result[key if isinstance(key, str) else str(deserialize_result(key, driver))] = deserialize_result(
                item, driver
            )
        return result
    if kind == "regexp":
        return inner
    if kind == "node":
        shared_id = value.get("sharedId")
        properties = inner if isinstance(inner, dict) else {}
        if not shared_id or driver is None:
            return None
        if properties.get("nodeType") == _ELEMENT_NODE:
            return driver.create_web_element(shared_id)
        # Only shadow roots carry a mode; other document fragments have no classic equivalent.
        if properties.get("nodeType") == _DOCUMENT_FRAGMENT_NODE and "mode" in properties:
            return driver._shadowroot_cls(driver, shared_id)
        return None
    if kind == "window":
        return inner.get("context") if isinstance(inner, dict) else None
    return None


class Registration(int):
    """A handler registration, as returned by the ``driver.script.add_*_handler()`` methods.

    Pass it to the matching ``remove_*_handler()`` method to detach the handler.
    Subclasses ``int`` so existing code that treats the return value as a plain
    handler id keeps working.
    """

    def __repr__(self) -> str:
        return f"Registration({int(self)})"


def _registration(callback_id: Any) -> Registration:
    return callback_id if isinstance(callback_id, Registration) else Registration(callback_id)


def _warn_deprecated_method(name: str, replacement: str) -> None:
    warnings.warn(
        f"driver.script.{name}() is deprecated and will be removed; use driver.script.{replacement}() instead",
        DeprecationWarning,
        stacklevel=3,
    )


def _command(method: str, params: dict) -> Generator[dict, Any, Any]:
    result = yield {"method": method, "params": params}
    return result


class _Event:
    """The event wrapper a websocket connection's callbacks take."""

    def __init__(self, event_class: str) -> None:
        self.event_class = event_class

    def from_json(self, params: Any) -> Any:
        return params


_clone_atom_source: str | None = None


def _clone_atom() -> str:
    """The WebDriver specification's JSON clone, as a JavaScript function expression.

    It runs in the page, which alone can tell whether an element is still
    attached, call a ``toJSON`` or read the properties of a typed array.
    """
    global _clone_atom_source
    if _clone_atom_source is None:
        data = pkgutil.get_data(__package__ or "selenium.webdriver.remote", "bidiJsonClone.js")
        if data is None:
            raise FileNotFoundError("Could not find bidiJsonClone.js in the selenium package")
        _clone_atom_source = data.decode("utf8").strip()
    return _clone_atom_source


def _cloning(declaration: str) -> str:
    # Only a thenable is awaited, so a script timeout of 0 lets any other result return. The arguments are cloned
    # only to refuse, before the script runs, what a Classic driver refuses, such as an element no longer on the page.
    return (
        "function () {\n"
        "  return ((declaration, clone, self, args) => {\n"
        "    const checked = clone(args);\n"
        "    if (checked[0] !== 'success') return checked;\n"
        "    const result = declaration.apply(self, args);\n"
        "    return typeof result?.then === 'function' ? Promise.resolve(result).then(clone) : clone(result);\n"
        "  })(\n" + declaration + "\n,\n" + _clone_atom() + "\n, this, arguments);\n"
        "}"
    )


def _emitting(source: str) -> str:
    return (
        "function () {\n"
        "  return ((handler, clone, emit) => handler((value) => emit(clone(value))))(\n"
        + source
        + "\n,\n"
        + _clone_atom()
        + "\n, arguments[0]);\n"
        "}"
    )


def _once(source: str, channel: str) -> str:
    # A document that replaces the page while the handler is added can be reached by the preload script and by
    # the run on the documents already loaded.
    name = json.dumps(channel)
    return (
        "function () {\n"
        "  return ((handler, emit, started) => {\n"
        "    if (started.has(" + name + ")) return;\n"
        "    started.add(" + name + ");\n"
        "    return handler(emit);\n"
        "  })(\n" + source + "\n, arguments[0], " + _STARTED + ");\n"
        "}"
    )


def _preload(source: str, key: str, run_on_load: bool) -> str:
    # The source is evaluated as an argument, outside the wrapper's own names, so it still reads the page's globals.
    run = "    if (pinned.length === 0) pinned();\n" if run_on_load else ""
    return (
        "function () {\n"
        "  ((pinned) => {\n"
        "    ("
        + _PINNED
        + " ??= new Map()).set("
        + json.dumps(key)
        + ", pinned);\n"
        + run
        + "  })(\n"
        + source
        + "\n);\n"
        "}"
    )


def _invoke(key: str) -> str:
    return (
        "function (...args) {\n"
        "    const pinned = " + _PINNED + "?.get(" + json.dumps(key) + ");\n"
        "    if (!pinned) return ['missing'];\n"
        "    const value = pinned(...args);\n"
        "    return typeof value?.then === 'function'\n"
        "      ? Promise.resolve(value).then((resolved) => ['called', resolved])\n"
        "      : ['called', value];\n"
        "}"
    )


def _javascript_exception(raw: dict) -> JavascriptException:
    details = raw.get("exceptionDetails")
    if not isinstance(details, dict):
        return JavascriptException(str(details))
    trace = details.get("stackTrace")
    frames = str(StackTrace(trace)).splitlines() if isinstance(trace, dict) else []
    return JavascriptException(details.get("text", str(details)), stacktrace=frames or None)


def _each_context(contexts: Any) -> Iterable[str]:
    for info in contexts or []:
        if not isinstance(info, dict):
            continue
        if info.get("context"):
            yield info["context"]
        yield from _each_context(info.get("children"))


def _guarded(callback: Callable[..., Any], kind: str, window_handle: str | None = None) -> Callable[..., Any]:
    """Wrap a handler so it only sees its own window, and so an exception it raises is logged, not raised.

    A passive monitor must not fail the session or stall the page.
    """

    def handler(payload: Any) -> None:
        if window_handle is not None and getattr(payload, "window_handle", None) != window_handle:
            return
        try:
            callback(payload)
        except Exception:
            logger.exception("A %s handler raised an exception", kind)

    return handler


class Script:
    """Pinned scripts, script execution and page event handlers.

    A script is a JavaScript function expression, such as ``"(a, b) => a + b"``.
    A ``window_handle`` limits an operation to one window and its frames;
    without one, ``execute()`` runs in the current window or frame, and
    ``pin()`` and the handlers apply to every window. A ``sandbox`` names an
    isolated world, which shares the page's DOM but not its globals.

    Obtain it with ``driver.script``; do not construct it directly.
    """

    def __init__(self, script: Any, driver: WebDriver | None = None) -> None:
        self._script = script
        self._driver = driver
        self._lock = threading.Lock()
        self._windows: Any = None
        # registration -> (subscription id, preload script id) of each page-defined event handler
        self._event_handlers: dict[int, tuple[str | None, str | None]] = {}

    def _context(self, window_handle: str | None) -> str | None:
        if window_handle is not None or self._driver is None:
            return window_handle
        # BiDi does not know which frame the driver has switched into; the Classic session does. It is only
        # asked inside a frame, since a Classic script handles an open user prompt and reading the handle does not.
        if getattr(self._driver, "_switched_into_frame", False) is True:
            try:
                window = self._driver.execute_script("return window")
            except WebDriverException:
                logger.debug("Could not read the current frame; running in the top-level window", exc_info=True)
                window = None
            if isinstance(window, dict):
                context = window.get(_FRAME_KEY) or window.get(_WINDOW_KEY)
                if isinstance(context, str):
                    return context
        return self._driver.current_window_handle

    def _send(self, method: str, params: dict, **kwargs: Any) -> Any:
        try:
            return self._script._conn.execute(_command(method, params), **kwargs)
        except TimeoutException:
            raise
        except WebDriverException as error:
            # The errors a Classic command raises for the same condition.
            message = error.msg or ""
            if message.startswith("no such node"):
                raise StaleElementReferenceException(message) from None
            if message.startswith("no such frame"):
                raise NoSuchWindowException(message) from None
            raise

    def _call(
        self,
        declaration: str,
        arguments: list[Any],
        context: str | None,
        sandbox: str | None,
        await_promise: bool = False,
        **kwargs: Any,
    ) -> dict:
        """Call a function in the page and return its result, raising if it threw."""
        target: dict[str, Any] = {"context": context} if context else {}
        if sandbox is not None:
            target["sandbox"] = sandbox
        params: dict[str, Any] = {
            "functionDeclaration": declaration,
            "awaitPromise": await_promise,
            "target": target,
        }
        if arguments:
            params["arguments"] = arguments
        raw = self._send("script.callFunction", params, **kwargs)
        if not isinstance(raw, dict):
            return {}
        if raw.get("type") == "exception":
            raise _javascript_exception(raw)
        result = raw.get("result")
        return result if isinstance(result, dict) else {}

    def _run(self, declaration: str, args: tuple[Any, ...], context: str | None, sandbox: str | None) -> Any:
        """Run a function with the session's script timeout and convert its result as Execute Script does."""
        timeout = self._driver._script_timeout() if self._driver is not None else None
        arguments = [serialize_argument(arg) for arg in args]
        declaration = _cloning(declaration)
        if timeout == 0:
            # No reply arrives within 0 seconds, so a result is still waited for and only a promise times out,
            # as with execute_script.
            result = self._call(declaration, arguments, context, sandbox)
            if result.get("type") == "promise":
                raise TimeoutException("script did not return a result within 0 seconds")
            return self._cloned(result)
        try:
            result = self._call(declaration, arguments, context, sandbox, await_promise=True, timeout=timeout)
        except TimeoutException:
            # The script keeps running in the browser; the client has no way to stop it.
            raise TimeoutException(f"script did not return a result within {timeout} seconds") from None
        return self._cloned(result)

    def _cloned(self, remote: dict) -> Any:
        """The value the in-page JSON clone reported, or the error it refused the value with."""
        outcome = self._from_remote(remote, (), {})
        if not isinstance(outcome, list) or len(outcome) != 2:
            raise WebDriverException(f"unexpected script result: {outcome!r}")
        status, value = outcome
        if status == "success":
            return value
        raise _CLONE_ERRORS.get(status, WebDriverException)(value)

    def _from_remote(self, remote: Any, ancestors: tuple[str, ...], seen: dict[str, dict]) -> Any:
        if not isinstance(remote, dict):
            return remote
        # A value sent more than once carries its contents only the first time, and one that repeats an
        # ancestor is a cycle.
        internal_id = remote.get("internalId")
        if internal_id is not None:
            if internal_id in ancestors:
                raise JavascriptException("cyclic object value")
            remote = seen.setdefault(internal_id, remote)
            ancestors = (*ancestors, internal_id)
        kind = remote.get("type")
        value = remote.get("value")
        if kind in ("string", "boolean"):
            return value
        if kind == "number":
            return _JSON_SPECIAL_NUMBERS.get(value, value) if isinstance(value, str) else value
        if kind in ("undefined", "null"):
            return None
        if kind == "node":
            return self._node(remote)
        if kind == "window":
            return self._window(value.get("context") if isinstance(value, dict) else None)
        if kind in _JSON_LIST_TYPES:
            return [self._from_remote(item, ancestors, seen) for item in value or []]
        if kind == "object":
            return {str(key): self._from_remote(item, ancestors, seen) for key, item in value or []}
        # Anything else has no enumerable properties the protocol reports.
        return {}

    def _node(self, remote: dict) -> Any:
        shared_id = remote.get("sharedId")
        value = remote.get("value")
        properties: dict = value if isinstance(value, dict) else {}
        if shared_id and self._driver is not None:
            if properties.get("nodeType") == _ELEMENT_NODE:
                return self._driver.create_web_element(shared_id)
            # Only a shadow root carries a mode.
            if properties.get("nodeType") == _DOCUMENT_FRAGMENT_NODE and "mode" in properties:
                return self._driver._shadowroot_cls(self._driver, shared_id)
        return {}

    def _window(self, context: str | None) -> dict:
        """A window as ``execute_script`` returns it: a reference keyed as a window or as a frame."""
        try:
            tree = self._send("browsingContext.getTree", {"root": context, "maxDepth": 0})
        except NoSuchWindowException:
            raise StaleElementReferenceException(f"the browsing context of window {context} is gone") from None
        contexts = tree.get("contexts") if isinstance(tree, dict) else None
        parent = contexts[0].get("parent") if contexts and isinstance(contexts[0], dict) else None
        return {(_WINDOW_KEY if parent is None else _FRAME_KEY): context}

    def pin(
        self,
        function_declaration: str,
        *,
        window_handle: str | None = None,
        sandbox: str | None = None,
        run_on_load: bool = True,
    ) -> PinnedScript:
        """Keep a function on every page loaded from now on, before the page's own scripts.

        A function that declares parameters waits for ``execute()`` to call it.
        One that declares none also runs on each load; rest and defaulted
        parameters do not count. The page already loaded does not get it.

        Args:
            function_declaration: The JavaScript function expression to pin,
                e.g. ``"(el) => el.offsetParent !== null"``.
            window_handle: Limits it to one window and its frames. Defaults to
                every window, including ones opened later.
            sandbox: Name of the isolated world to keep it in.
            run_on_load: ``False`` keeps a function that declares no
                parameters from running on each load.

        Returns:
            A ``PinnedScript`` to pass to ``execute()`` and ``unpin()``.

        Raises:
            JavascriptException: If the script does not compile, such as a
                function body.

        Example:
            ```
            displayed = driver.script.pin("(el) => el.offsetParent !== null")
            driver.get("https://example.com")
            driver.script.execute(displayed, driver.find_element(By.ID, "menu"))
            ```
        """
        source = function_declaration.strip()
        while source.endswith(";"):
            source = source[:-1].rstrip()
        # The browser only evaluates a preload script on a later load, so it compiles the source here. The
        # function is created, not called, to read how many parameters it declares.
        declared = self._call(
            "function () { const pinned = (\n" + source + "\n); "
            "return typeof pinned === 'function' ? pinned.length : null; }",
            [],
            self._context(window_handle),
            _SANDBOX,
        )
        arity = declared.get("value") if declared.get("type") == "number" else None
        if not isinstance(arity, int):
            raise InvalidArgumentException("pin() takes a JavaScript function expression, such as '(a, b) => a + b'")
        key = uuid.uuid4().hex
        params: dict[str, Any] = {"functionDeclaration": _preload(source, key, run_on_load)}
        if window_handle is not None:
            params["contexts"] = [window_handle]
        if sandbox is not None:
            params["sandbox"] = sandbox
        result = self._send("script.addPreloadScript", params)
        return PinnedScript(result["script"], source=function_declaration, key=key, sandbox=sandbox, arity=arity)

    def unpin(self, script_id: PinnedScript | str) -> None:
        """Stop a pinned script from reaching pages loaded from now on; pages it already reached keep it.

        Args:
            script_id: The ``PinnedScript`` returned by ``pin()``.
        """
        self._send("script.removePreloadScript", {"script": str(script_id)})

    def execute(
        self,
        function_declaration: str | PinnedScript,
        *args: Any,
        window_handle: str | None = None,
        sandbox: str | None = None,
        body: bool = False,
        context_id: str | None = None,
    ) -> Any:
        """Run a script and return its result, waiting for a promise it returns.

        Arguments, results and errors are those of the WebDriver
        specification's Execute Script: a ``WebElement`` argument reaches the
        script as its DOM node, a DOM node returned comes back as a
        ``WebElement``, and a script that throws raises the same exception as
        ``execute_script``.

        Args:
            function_declaration: The function expression to run, e.g.
                ``"(a, b) => a + b"``, or a ``PinnedScript`` returned by
                ``pin()``.
            *args: Arguments passed to the function.
            window_handle: The handle of the window to run in. Defaults to
                the current window, or the frame the driver has switched into.
            sandbox: Name of the isolated world to run in. A pinned script
                runs in the sandbox it was pinned with.
            body: ``True`` takes the script as a function body, as
                ``execute_script`` does, e.g. ``"return document.title"``.
            context_id: Deprecated; use ``window_handle`` instead.

        Returns:
            The function's return value.

        Raises:
            JavascriptException: If the script throws.
            StaleElementReferenceException: If an element given or returned
                is no longer on the page.
            TimeoutException: If the result does not arrive within the
                session's script timeout; the script keeps running.
            InvalidArgumentException: If the page has no such pinned script,
                such as a page loaded before ``pin()``.

        Examples:
            `total = driver.script.execute("(a, b) => a + b", 1, 2)`
            `title = driver.script.execute("return document.title", body=True)`
        """
        if context_id is not None:
            if window_handle is not None:
                raise TypeError("pass window_handle or context_id, not both")
            warnings.warn(
                "The context_id argument of driver.script.execute() is deprecated and will be removed; "
                "use window_handle instead",
                DeprecationWarning,
                stacklevel=2,
            )
            window_handle = context_id
        if isinstance(function_declaration, PinnedScript):
            if body:
                raise TypeError("body applies to a script source, not to a pinned script")
            if sandbox is not None:
                raise TypeError("a pinned script runs in the sandbox it was pinned with")
            return self._execute_pinned(function_declaration, args, window_handle)
        if not isinstance(function_declaration, str):
            raise TypeError(f"{function_declaration!r} is not a script source or a pinned script")
        declaration = "function () {\n" + function_declaration + "\n}" if body else function_declaration
        return self._run(declaration, args, self._context(window_handle), sandbox)

    def _execute_pinned(self, pinned: PinnedScript, args: tuple[Any, ...], window_handle: str | None) -> Any:
        # Code to run alongside the pinned source used to be the one argument, a string. Only a function that
        # declares no parameters, which has no use for an argument, is still read that way, so a string meant
        # for a pinned function is never run as code.
        code_given = len(args) == 1 and isinstance(args[0], str)
        if not (code_given and (pinned._key is None or pinned._arity == 0)):
            if pinned._key is None:
                raise InvalidArgumentException("the script was not pinned with driver.script.pin()")
            state = self._run(_invoke(pinned._key), args, self._context(window_handle), pinned._sandbox)
            if state[0] == "called":
                return state[1]
            raise InvalidArgumentException(
                "the pinned script is not on this page; pages loaded before pin(), or outside its window, "
                "do not have it"
            )
        warnings.warn(
            "Passing driver.script.execute() code to run alongside a pinned script is deprecated and will be "
            "removed, along with the ScriptResult it returns; pin a function and pass its arguments instead",
            DeprecationWarning,
            stacklevel=3,
        )
        result = self._script.execute(pinned, *args, context_id=window_handle)
        result.value = deserialize_result(result.value, self._driver)
        return result

    def add_console_message_handler(
        self, callback: Callable[[ConsoleMessage], Any], *, window_handle: str | None = None
    ) -> Registration:
        """Add a handler called with a ``ConsoleMessage`` for each console message.

        An exception the handler raises is logged, not raised.

        Args:
            callback: Function called with a ``ConsoleMessage``.
            window_handle: Limits it to one window and its frames. Defaults to
                every window, including ones opened later.

        Returns:
            A ``Registration`` for ``remove_console_message_handler()``.

        Example:
            `handler = driver.script.add_console_message_handler(messages.append)`
        """
        from selenium.webdriver.common.bidi._script_handlers import console_log_message

        handler = _guarded(callback, "console message", window_handle)
        return _registration(self._script._log_handlers.add_handler(handler, "console", payload=console_log_message))

    def remove_console_message_handler(self, handler: Registration | int) -> None:
        """Remove a handler added by ``add_console_message_handler()``.

        Args:
            handler: The ``Registration`` returned when the handler was added.
        """
        self._script.remove_console_message_handler(handler)

    def clear_console_handlers(self) -> None:
        """Remove every console message handler."""
        self._script.clear_console_handlers()

    def add_javascript_error_handler(
        self, callback: Callable[[ScriptError], Any], *, window_handle: str | None = None
    ) -> Registration:
        """Add a handler called with a ``ScriptError`` for each uncaught JavaScript error.

        An exception the handler raises is logged, not raised.

        Args:
            callback: Function called with a ``ScriptError``.
            window_handle: Limits it to one window and its frames. Defaults to
                every window, including ones opened later.

        Returns:
            A ``Registration`` for ``remove_javascript_error_handler()``.

        Example:
            `handler = driver.script.add_javascript_error_handler(errors.append)`
        """
        from selenium.webdriver.common.bidi._script_handlers import javascript_log_error

        handler = _guarded(callback, "JavaScript error", window_handle)
        return _registration(self._script._log_handlers.add_handler(handler, "error", payload=javascript_log_error))

    def remove_javascript_error_handler(self, handler: Registration | int) -> None:
        """Remove a handler added by ``add_javascript_error_handler()``.

        Args:
            handler: The ``Registration`` returned when the handler was added.
        """
        self._script.remove_javascript_error_handler(handler)

    def clear_error_handlers(self) -> None:
        """Remove every JavaScript error handler."""
        self._script.clear_error_handlers()

    def add_console_handler(self, callback: Callable[[ConsoleMessage], Any]) -> Registration:
        """Deprecated: use ``add_console_message_handler()`` instead."""
        _warn_deprecated_method("add_console_handler", "add_console_message_handler")
        return _registration(self._script.add_console_handler(callback))

    def remove_console_handler(self, callback_id: Registration | int) -> None:
        """Deprecated: use ``remove_console_message_handler()`` instead."""
        _warn_deprecated_method("remove_console_handler", "remove_console_message_handler")
        self._script.remove_console_handler(callback_id)

    def add_error_handler(self, callback: Callable[[ScriptError], Any]) -> Registration:
        """Deprecated: use ``add_javascript_error_handler()`` instead."""
        _warn_deprecated_method("add_error_handler", "add_javascript_error_handler")
        return _registration(self._script.add_error_handler(callback))

    def remove_error_handler(self, callback_id: Registration | int) -> None:
        """Deprecated: use ``remove_javascript_error_handler()`` instead."""
        _warn_deprecated_method("remove_error_handler", "remove_javascript_error_handler")
        self._script.remove_error_handler(callback_id)

    def add_dom_mutation_handler(
        self,
        callback: Callable[[DomMutation], Any],
        mutation_types: str | Iterable[str] | None = None,
        *,
        window_handle: str | None = None,
    ) -> Registration:
        """Add a handler called with a ``DomMutation`` for each observed DOM mutation.

        An exception the handler raises is logged, not raised.

        Args:
            callback: Function called with a ``DomMutation``.
            mutation_types: Any of ``attributes``, ``childList`` and
                ``characterData``, as a string or an iterable of strings.
                Defaults to ``("attributes",)``.
            window_handle: Limits it to one window and its frames. Defaults to
                every window, including ones opened later.

        Returns:
            A ``Registration`` for ``remove_dom_mutation_handler()``.
        """
        handler = _guarded(callback, "DOM mutation", window_handle)
        return _registration(self._script.add_dom_mutation_handler(handler, mutation_types))

    def remove_dom_mutation_handler(self, handler: Registration | int) -> None:
        """Remove a handler added by ``add_dom_mutation_handler()``.

        Args:
            handler: The ``Registration`` returned when the handler was added.
        """
        self._script.remove_dom_mutation_handler(handler)

    def clear_dom_mutation_handlers(self) -> None:
        """Remove every DOM mutation handler."""
        self._script.clear_dom_mutation_handlers()

    def add_event_handler(
        self,
        script: str,
        callback: Callable[[Any, str | None], Any],
        *,
        window_handle: str | None = None,
        sandbox: str | None = None,
        persistent: bool = True,
    ) -> Registration:
        """Add a handler for the values a page-side script emits.

        The script is called with an ``emit`` function. Each value it emits
        reaches the handler converted as an ``execute()`` result, together
        with the handle of the window it was emitted in. The script runs in
        the documents already loaded and again on every later load. An
        exception the handler raises is logged, not raised.

        Args:
            script: A JavaScript function expression, called with ``emit``.
            callback: Function called with the emitted value and the handle
                of the window it came from.
            window_handle: Limits it to one window and its frames. Defaults to
                every window, including ones opened later.
            sandbox: Name of the isolated world to run the script in.
            persistent: ``False`` runs it only in the documents already loaded.

        Returns:
            A ``Registration`` for ``remove_event_handler()``.

        Raises:
            JavascriptException: If the script throws when it is started.

        Example:
            ```
            handler = driver.script.add_event_handler(
                "(emit) => new PerformanceObserver(l => emit(l.getEntries())).observe({type: 'paint'})",
                lambda entries, window_handle: print(window_handle, entries),
            )
            ```
        """
        conn = self._script._conn
        channel = f"selenium.{uuid.uuid4().hex}"
        argument = {"type": "channel", "value": {"channel": channel}}
        source = _once(_emitting(script), channel)

        def dispatch(message: Any) -> None:
            if not isinstance(message, dict) or message.get("channel") != channel:
                return
            try:
                value = self._cloned(message.get("data") or {})
                origin = message.get("source")
                window = self._window_of(origin.get("context") if isinstance(origin, dict) else None)
                if window_handle is None or window == window_handle:
                    callback(value, window)
            except Exception:
                logger.exception("An event handler raised an exception")

        subscribe: dict[str, Any] = {"events": [_MESSAGE_EVENT]}
        if window_handle is not None:
            subscribe["contexts"] = [window_handle]
        subscribed = self._send("session.subscribe", subscribe)
        subscription = subscribed.get("subscription") if isinstance(subscribed, dict) else None
        registration = Registration(conn.add_callback(_Event(_MESSAGE_EVENT), dispatch))
        with self._lock:
            self._event_handlers[registration] = (subscription, None)
        try:
            if persistent:
                preload: dict[str, Any] = {"functionDeclaration": source, "arguments": [argument]}
                if window_handle is not None:
                    preload["contexts"] = [window_handle]
                if sandbox is not None:
                    preload["sandbox"] = sandbox
                added = self._send("script.addPreloadScript", preload)
                with self._lock:
                    self._event_handlers[registration] = (subscription, added["script"])
            self._start_in_loaded_documents(source, argument, window_handle, sandbox)
        except Exception:
            self.remove_event_handler(registration)
            raise
        return registration

    def remove_event_handler(self, handler: Registration | int) -> None:
        """Remove a handler added by ``add_event_handler()``.

        The script stops reaching later loads; one already running in a page
        keeps running until the page navigates, but its values are dropped.

        Args:
            handler: The ``Registration`` returned when the handler was added.
        """
        with self._lock:
            found = self._event_handlers.pop(int(handler), None)
        if found is None:
            return
        subscription, preload = found
        self._script._conn.remove_callback(_Event(_MESSAGE_EVENT), int(handler))
        try:
            if preload is not None:
                self._send("script.removePreloadScript", {"script": preload})
        finally:
            # A browser that subscribes without returning an id stays subscribed until the session ends.
            if subscription is not None:
                self._send("session.unsubscribe", {"subscriptions": [subscription]})

    def _start_in_loaded_documents(
        self, source: str, argument: dict, window_handle: str | None, sandbox: str | None
    ) -> None:
        tree = self._send("browsingContext.getTree", {"root": window_handle} if window_handle is not None else {})
        for context in _each_context(tree.get("contexts") if isinstance(tree, dict) else None):
            try:
                self._call(source, [argument], context, sandbox)
            except NoSuchWindowException:
                logger.debug("Not running a handler's script in %s, which is gone", context)

    def _window_of(self, context: str | None) -> str | None:
        # An iframe has no window handle, so it reports the window that holds it.
        if self._windows is None:
            from selenium.webdriver.common.bidi._script_handlers import WindowResolver

            self._windows = WindowResolver(self._script._conn)
        return self._windows.window_of(context)

    def __getattr__(self, name: str) -> Any:
        # Only reached for names Script does not define: the protocol commands
        # (and helpers) driver.script used to expose. Keep them working while deprecated.
        if name.startswith("__"):
            raise AttributeError(name)
        attribute = getattr(self._script, name)
        replacement = _REPLACEMENTS.get(name)
        if replacement:
            advice = f"use {replacement} instead"
        else:
            advice = f"there is no supported replacement; see {BIDI_IMPLEMENTATION_DOC_URL}"
        warnings.warn(
            f"driver.script.{name} is deprecated and will be removed; {advice}",
            DeprecationWarning,
            stacklevel=2,
        )
        return attribute
