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

"""High-level script-module helpers for the WebDriver BiDi script module.

This module is copied verbatim into the generated ``selenium.webdriver.common.bidi``
package by Bazel (see ``create-bidi-src`` in ``py/BUILD.bazel``).  The generated
``script`` module re-exports the public classes and instantiates the registries,
which layer the cross-binding BiDi API design's handler surface on top of the
CDDL-generated low-level commands:

- :class:`LogHandlerRegistry` owns a single ``log.entryAdded`` subscription and
  routes entries to console and JavaScript-error handlers.  Handlers registered
  through the doc-aligned ``add_console_handler`` / ``add_error_handler`` receive
  :class:`ConsoleMessage` / :class:`ScriptError` payloads carrying source URL,
  line and column numbers extracted from the BiDi stack trace; handlers
  registered through the longer-standing ``add_console_message_handler`` /
  ``add_javascript_error_handler`` keep receiving the generated log-entry
  dataclasses unchanged on this generated module.  ``driver.script`` passes its
  own ``payload`` builder so ``add_console_message_handler`` /
  ``add_javascript_error_handler`` deliver :class:`ConsoleMessage` /
  :class:`ScriptError` there (ADR 17776); those payloads also subclass the
  generated log-entry classes so existing handlers keep working.
- :class:`DomMutationRegistry` owns the DOM-observation preload script and the
  ``script.message`` channel subscription, and dispatches :class:`DomMutation`
  payloads.  Beyond attribute changes it can observe ``childList`` and
  ``characterData`` mutations on request.
- :func:`execute_pinned` implements ``execute(pinned, code)``, returning a
  non-raising :class:`ScriptResult`.

The payload types (:class:`ConsoleMessage`, :class:`ScriptError`,
:class:`DomMutation`, :class:`PinnedScript`, :class:`ScriptResult`) are defined
in ``selenium.webdriver.remote.script``, the supported API behind
``driver.script``.
"""

from __future__ import annotations

import json
import logging
import threading
import uuid
from collections.abc import Callable, Generator, Iterable
from dataclasses import dataclass
from typing import Any

# The payload and handle types are part of the supported driver.script API, so
# they live in a protocol-neutral module; importing them here keeps
# selenium.webdriver.common.bidi.script.<name> importable.
from selenium.webdriver.remote.script import (
    ConsoleMessage,
    DomMutation,
    PinnedScript,
    ScriptError,
    ScriptResult,
    StackTrace,
)

logger = logging.getLogger(__name__)

# DOM mutation listener used as a BiDi preload script.  This extends the
# shared javascript/bidi-support/bidi-mutation-listener.js (which only emits
# attribute mutations) with opt-in childList and characterData reporting,
# selected through the ``options`` argument so each registration only emits
# the mutation types it asked for.  Kept Python-side until the shared listener
# grows the same options across bindings.
DOM_MUTATION_LISTENER_JS = """\
function observeMutations(channel, options) {
  const config = options || { attributes: true }
  const idFor = (element) => {
    let id = element.dataset.__webdriver_id
    if (!id) {
      id = Math.random().toString(36).substring(2) + Date.now().toString(36)
      element.dataset.__webdriver_id = id
    }
    return id
  }
  const describeNode = (node) => {
    const description = { nodeType: node.nodeType, nodeName: node.nodeName }
    if (node.nodeType === Node.ELEMENT_NODE) {
      description.id = idFor(node)
    } else {
      description.value = node.nodeValue
    }
    return description
  }
  const observer = new MutationObserver((mutations) => {
    for (const mutation of mutations) {
      switch (mutation.type) {
        case 'attributes': {
          if (!config.attributes) break
          // Don't report our own attribute has changed.
          if (mutation.attributeName === 'data-__webdriver_id') break
          channel(JSON.stringify({
            type: 'attributes',
            target: idFor(mutation.target),
            name: mutation.attributeName,
            value: mutation.target.getAttribute(mutation.attributeName),
            oldValue: mutation.oldValue,
          }))
          break
        }
        case 'childList': {
          if (!config.childList) break
          channel(JSON.stringify({
            type: 'childList',
            target: mutation.target.nodeType === Node.ELEMENT_NODE ? idFor(mutation.target) : null,
            addedNodes: Array.from(mutation.addedNodes, describeNode),
            removedNodes: Array.from(mutation.removedNodes, describeNode),
          }))
          break
        }
        case 'characterData': {
          if (!config.characterData) break
          const parent = mutation.target.parentElement
          channel(JSON.stringify({
            type: 'characterData',
            target: parent ? idFor(parent) : null,
            value: mutation.target.data,
            oldValue: mutation.oldValue,
          }))
          break
        }
        default:
          break
      }
    }
  })
  const observeInit = { subtree: true }
  if (config.attributes) {
    observeInit.attributes = true
    observeInit.attributeOldValue = true
  }
  if (config.childList) {
    observeInit.childList = true
  }
  if (config.characterData) {
    observeInit.characterData = true
    observeInit.characterDataOldValue = true
  }
  observer.observe(document, observeInit)
}
"""


def _stack_frames(stack_trace: Any) -> list[dict]:
    if isinstance(stack_trace, dict):
        frames = stack_trace.get("callFrames")
        if isinstance(frames, list):
            return [frame for frame in frames if isinstance(frame, dict)]
    return []


def _format_stack_trace(stack_trace: Any) -> str | None:
    frames = _stack_frames(stack_trace)
    if not frames:
        return None
    lines = []
    for frame in frames:
        name = frame.get("functionName") or "<anonymous>"
        lines.append(f"    at {name} ({frame.get('url')}:{frame.get('lineNumber')}:{frame.get('columnNumber')})")
    return "\n".join(lines)


Origin = tuple["str | None", "str | None"]
"""Where a log entry came from: ``(window_handle, frame)``."""


def _source_context(params: dict) -> str | None:
    source = params.get("source")
    return source.get("context") if isinstance(source, dict) else None


def _origin(params: dict, origin: Origin | None) -> Origin:
    # Without a resolver, the entry's own context is the best guess at its window.
    return origin if origin is not None else (_source_context(params), None)


def _get_tree_command(root: str) -> Generator[dict, Any, Any]:
    result = yield {"method": "browsingContext.getTree", "params": {"root": root, "maxDepth": 0}}
    return result


class WindowResolver:
    """Maps a browsing context to the window (top-level context) that contains it.

    A log entry names the context of the document that logged it, which for an
    iframe is the frame's context rather than a window handle. The protocol has
    no flag for "this is a frame", so the parent chain is read with
    ``browsingContext.getTree`` the first time a context is seen and cached;
    context ids are never reused, so cached answers stay valid. Lookups run on
    the event callback's own thread, never on the websocket reader thread.
    """

    _UNKNOWN: Any = object()

    def __init__(self, conn: Any) -> None:
        self._conn = conn
        self._lock = threading.Lock()
        self._lookup_lock = threading.Lock()
        self._windows: dict[str, str] = {}

    def _parent_of(self, context: str) -> Any:
        try:
            result = self._conn.execute(_get_tree_command(context))
        except Exception:
            logger.debug("Could not read the parent of browsing context %s", context, exc_info=True)
            return self._UNKNOWN
        contexts = result.get("contexts") if isinstance(result, dict) else None
        if not contexts or not isinstance(contexts[0], dict):
            return self._UNKNOWN
        return contexts[0].get("parent")

    def window_of(self, context: str | None) -> str | None:
        """The window handle containing ``context``, or ``None`` if the browser no longer knows it."""
        if context is None:
            return None
        with self._lock:
            cached = self._windows.get(context)
        if cached is not None:
            return cached
        # One lookup at a time, so a burst of entries from a new context asks the browser once.
        with self._lookup_lock:
            return self._resolve(context)

    def _resolve(self, context: str) -> str | None:
        chain = []
        current = context
        window = None
        while True:
            with self._lock:
                cached = self._windows.get(current)
            if cached is not None:
                window = cached
                break
            parent = self._parent_of(current)
            if parent is self._UNKNOWN:
                break
            chain.append(current)
            if parent is None:
                window = current
                break
            current = parent
        if window is not None:
            with self._lock:
                for seen in chain:
                    self._windows[seen] = window
        return window

    def origin_of(self, params: dict) -> Origin:
        """``(window_handle, frame)`` for a log entry; ``frame`` is ``None`` for a window's own document."""
        context = _source_context(params)
        window = self.window_of(context)
        if window is None:
            return None, None
        return window, (context if context != window else None)


def _stack_trace(stack_trace: Any) -> StackTrace | None:
    return StackTrace(stack_trace) if isinstance(stack_trace, dict) else None


def console_message_from_log_entry(params: dict, origin: Origin | None = None) -> ConsoleMessage:
    """Build a :class:`ConsoleMessage` from raw ``log.entryAdded`` params."""
    frames = _stack_frames(params.get("stackTrace"))
    top = frames[0] if frames else {}
    window_handle, frame = _origin(params, origin)
    return ConsoleMessage(
        level=params.get("level"),
        text=params.get("text"),
        source=top.get("url"),
        line_number=top.get("lineNumber"),
        column_number=top.get("columnNumber"),
        stack_trace=_format_stack_trace(params.get("stackTrace")),
        timestamp=params.get("timestamp"),
        method=params.get("method"),
        args=params.get("args"),
        window_handle=window_handle,
        frame=frame,
        type=params.get("type") or "console",
    )


def script_error_from_log_entry(params: dict, origin: Origin | None = None) -> ScriptError:
    """Build a :class:`ScriptError` from raw ``log.entryAdded`` params."""
    frames = _stack_frames(params.get("stackTrace"))
    top = frames[0] if frames else {}
    window_handle, frame = _origin(params, origin)
    return ScriptError(
        message=params.get("text"),
        source=top.get("url"),
        line_number=top.get("lineNumber"),
        column_number=top.get("columnNumber"),
        stack_trace=_format_stack_trace(params.get("stackTrace")),
        timestamp=params.get("timestamp"),
        stacktrace=_stack_trace(params.get("stackTrace")),
        window_handle=window_handle,
        frame=frame,
    )


_log_entry_payload_classes: dict[str, type] = {}


def _log_entry_payload_class(name: str) -> type:
    """A payload class that is both the ADR payload and the generated log entry.

    ``driver.script.add_console_message_handler`` and
    ``add_javascript_error_handler`` used to deliver the generated
    ``ConsoleLogEntry`` / ``JavascriptLogEntry``. Their payloads subclass both
    those and :class:`ConsoleMessage` / :class:`ScriptError`, so ``isinstance``
    checks, dataclass helpers and the old field values keep working until the
    old fields are removed.
    """
    if name not in _log_entry_payload_classes:
        from selenium.webdriver.common.bidi import log as log_mod

        if name == "console":
            cls: type = dataclass(type("ConsoleLogMessage", (log_mod.ConsoleLogEntry, ConsoleMessage), {}))
        else:
            cls = dataclass(type("JavascriptLogError", (log_mod.JavascriptLogEntry, ScriptError), {}))
        cls.__module__ = __name__
        _log_entry_payload_classes[name] = cls
    return _log_entry_payload_classes[name]


def console_log_message(params: dict, origin: Origin | None = None) -> ConsoleMessage:
    """Build the payload ``driver.script.add_console_message_handler`` delivers.

    ``source``, ``stack_trace`` and ``type_`` keep the protocol values the
    generated ``ConsoleLogEntry`` carried.
    """
    frames = _stack_frames(params.get("stackTrace"))
    top = frames[0] if frames else {}
    window_handle, frame = _origin(params, origin)
    return _log_entry_payload_class("console")(
        type_=params.get("type"),
        level=params.get("level"),
        text=params.get("text"),
        source=params.get("source"),
        line_number=top.get("lineNumber"),
        column_number=top.get("columnNumber"),
        stack_trace=_stack_trace(params.get("stackTrace")),
        timestamp=params.get("timestamp"),
        method=params.get("method"),
        args=params.get("args"),
        window_handle=window_handle,
        frame=frame,
        type=params.get("type") or "console",
    )


def javascript_log_error(params: dict, origin: Origin | None = None) -> ScriptError:
    """Build the payload ``driver.script.add_javascript_error_handler`` delivers.

    ``text``, ``level``, ``source``, ``stacktrace`` and ``type_`` keep the
    values the generated ``JavascriptLogEntry`` carried; ``stacktrace`` is a
    :class:`StackTrace`, which is the same mapping.
    """
    frames = _stack_frames(params.get("stackTrace"))
    top = frames[0] if frames else {}
    window_handle, frame = _origin(params, origin)
    return _log_entry_payload_class("javascript")(
        type_=params.get("type"),
        level=params.get("level"),
        text=params.get("text"),
        message=params.get("text"),
        source=params.get("source"),
        line_number=top.get("lineNumber"),
        column_number=top.get("columnNumber"),
        stack_trace=_format_stack_trace(params.get("stackTrace")),
        timestamp=params.get("timestamp"),
        stacktrace=_stack_trace(params.get("stackTrace")),
        window_handle=window_handle,
        frame=frame,
    )


def script_error_from_exception_details(details: dict, window_handle: str | None = None) -> ScriptError:
    """Build a :class:`ScriptError` from BiDi ``script.ExceptionDetails``."""
    frames = _stack_frames(details.get("stackTrace"))
    top = frames[0] if frames else {}
    return ScriptError(
        message=details.get("text"),
        source=top.get("url"),
        line_number=details.get("lineNumber"),
        column_number=details.get("columnNumber"),
        stack_trace=_format_stack_trace(details.get("stackTrace")),
        stacktrace=_stack_trace(details.get("stackTrace")),
        window_handle=window_handle,
    )


def dom_mutation_from_payload(payload: dict) -> DomMutation:
    """Build a :class:`DomMutation` from a mutation-listener channel payload."""
    target = payload.get("target")
    target_id = None if target is None else str(target)
    return DomMutation(
        element_id=target_id,
        attribute_name=payload.get("name"),
        current_value=payload.get("value"),
        old_value=payload.get("oldValue"),
        type=payload.get("type", "attributes"),
        target=target_id,
        added_nodes=list(payload.get("addedNodes") or []),
        removed_nodes=list(payload.get("removedNodes") or []),
    )


class _EventRef:
    """Minimal event wrapper accepted by WebSocketConnection callbacks."""

    def __init__(self, event_class: str) -> None:
        self.event_class = event_class

    def from_json(self, params: Any) -> Any:
        return params


def _subscribe_to_event(conn: Any, event: str) -> str | None:
    from selenium.webdriver.common.bidi.session import Session

    result = Session(conn).subscribe([event])
    return result.get("subscription") if isinstance(result, dict) else None


def _unsubscribe_from_event(conn: Any, event: str, subscription_id: str | None) -> None:
    from selenium.webdriver.common.bidi.session import Session

    session = Session(conn)
    if subscription_id:
        session.unsubscribe(subscriptions=[subscription_id])
    else:
        session.unsubscribe(events=[event])


def _legacy_log_entry(params: dict) -> Any:
    """Deserialize raw log params into the generated log-entry dataclasses."""
    from selenium.webdriver.common.bidi import log as log_mod

    cls_name = {"console": "ConsoleLogEntry", "javascript": "JavascriptLogEntry"}.get(params.get("type"))
    if cls_name:
        cls = getattr(log_mod, cls_name, None)
        if cls is not None and hasattr(cls, "from_json"):
            try:
                return cls.from_json(params)
            except Exception:
                pass
    return params


def execute_pinned(script: Any, pinned: PinnedScript, code: str, context_id: str | None = None) -> ScriptResult:
    """Execute ``code`` with a pinned script's source in scope.

    The pinned source and the code are wrapped into a single function and
    evaluated via ``script.callFunction`` in the given (or current) browsing
    context, so functions declared by the pinned source are callable from
    ``code``.  Unlike ``Script.execute``, failures do not raise: they are
    reported through :attr:`ScriptResult.error`.
    """
    source = pinned.source if isinstance(pinned, PinnedScript) else None
    declaration = "function() {\n" + (source or "") + "\n" + (code or "") + "\n}"
    if context_id is None and getattr(script, "_driver", None) is not None:
        try:
            context_id = script._driver.current_window_handle
        except Exception:
            pass
    target = {"context": context_id} if context_id else {}
    raw = script.call_function(
        function_declaration=declaration,
        await_promise=True,
        target=target,
    )
    if isinstance(raw, dict):
        realm = raw.get("realm")
        if raw.get("type") == "exception":
            details = raw.get("exceptionDetails")
            details = details if isinstance(details, dict) else {}
            return ScriptResult(value=None, error=script_error_from_exception_details(details, context_id), realm=realm)
        if raw.get("type") == "success":
            return ScriptResult(value=raw.get("result"), error=None, realm=realm)
    return ScriptResult(value=raw, error=None, realm=None)


class LogHandlerRegistry:
    """Routes ``log.entryAdded`` events to console and error handlers.

    All console and JavaScript-error handlers share one BiDi session
    subscription, created when the first handler is added and removed when
    the last one is removed.  Each handler is tracked under a category
    (``console`` or ``error``) so ``clear_console_handlers`` /
    ``clear_error_handlers`` can remove every handler of that category,
    regardless of which ``add_*`` method registered it.
    """

    EVENT = "log.entryAdded"
    CONSOLE = "console"
    ERROR = "error"
    _CATEGORY_ENTRY_TYPES = {CONSOLE: "console", ERROR: "javascript"}

    def __init__(self, script: Any) -> None:
        self._script = script
        self._lock = threading.Lock()
        self._subscription_id: str | None = None
        self._categories: dict[int, str] = {}
        self._windows: WindowResolver | None = None

    def _origin_of(self, params: dict) -> Origin:
        if self._windows is None:
            self._windows = WindowResolver(self._script._conn)
        return self._windows.origin_of(params)

    def add_handler(
        self,
        callback: Callable,
        category: str,
        legacy: bool = False,
        payload: Callable[[dict, Origin], Any] | None = None,
    ) -> int:
        """Register a handler and subscribe to ``log.entryAdded`` if needed.

        Args:
            callback: User callback invoked with the shaped payload.
            category: ``console`` or ``error``.
            legacy: When ``True`` the callback receives the generated
                ``ConsoleLogEntry`` / ``JavascriptLogEntry`` dataclasses;
                otherwise it receives :class:`ConsoleMessage` /
                :class:`ScriptError`.
            payload: Builds the payload from the raw entry params and its
                ``(window_handle, frame)`` origin, in place of the default for
                ``category``; overrides ``legacy``.
        """
        entry_type = self._CATEGORY_ENTRY_TYPES[category]
        build = payload
        default_build: Callable[[dict, Origin], Any] = (
            console_message_from_log_entry if category == self.CONSOLE else script_error_from_log_entry
        )

        def _dispatch(params: Any) -> None:
            if not isinstance(params, dict) or params.get("type") != entry_type:
                return
            if legacy and build is None:
                payload = _legacy_log_entry(params)
            else:
                payload = (build or default_build)(params, self._origin_of(params))
            callback(payload)

        conn = self._script._conn
        with self._lock:
            callback_id = conn.add_callback(_EventRef(self.EVENT), _dispatch)
            if not self._categories:
                try:
                    self._subscription_id = _subscribe_to_event(conn, self.EVENT)
                except Exception:
                    conn.remove_callback(_EventRef(self.EVENT), callback_id)
                    raise
            self._categories[callback_id] = category
        return callback_id

    def remove_handler(self, callback_id: int) -> None:
        """Remove a handler; drops the session subscription with the last one."""
        conn = self._script._conn
        conn.remove_callback(_EventRef(self.EVENT), callback_id)
        with self._lock:
            removed = self._categories.pop(callback_id, None)
            if removed is not None and not self._categories:
                _unsubscribe_from_event(conn, self.EVENT, self._subscription_id)
                self._subscription_id = None

    def clear_handlers(self, category: str) -> None:
        """Remove every handler registered under ``category``."""
        with self._lock:
            ids = [callback_id for callback_id, cat in self._categories.items() if cat == category]
        for callback_id in ids:
            self.remove_handler(callback_id)


class DomMutationRegistry:
    """Owns the DOM-observation preload script and channel subscription.

    The first handler installs a preload script observing the requested
    mutation types and subscribes to ``script.message``; later handlers that
    request additional mutation types install one further observer covering
    only the missing types, so no mutation is reported twice.  Each handler
    only receives the mutation types it asked for.  When the last handler is
    removed the subscription and every observer preload script are removed.
    """

    EVENT = "script.message"
    MUTATION_TYPES = ("attributes", "childList", "characterData")
    DEFAULT_MUTATION_TYPES = ("attributes",)

    def __init__(self, script: Any) -> None:
        self._script = script
        self._lock = threading.Lock()
        self._channel: str | None = None
        self._subscription_id: str | None = None
        self._handlers: dict[int, frozenset[str]] = {}
        self._preload_script_ids: list[str] = []
        self._active_types: set[str] = set()
        self._windows: WindowResolver | None = None

    def _window_of(self, message: dict) -> str | None:
        # An iframe has no window handle, so its mutations report the window that holds it.
        if self._windows is None:
            self._windows = WindowResolver(self._script._conn)
        return self._windows.window_of(_source_context(message))

    def _normalize_types(self, mutation_types: str | Iterable[str] | None) -> frozenset[str]:
        if mutation_types is None:
            return frozenset(self.DEFAULT_MUTATION_TYPES)
        if isinstance(mutation_types, str):
            mutation_types = (mutation_types,)
        types = frozenset(mutation_types)
        unknown = types - set(self.MUTATION_TYPES)
        if unknown:
            raise ValueError(
                f"Unsupported DOM mutation type(s) {sorted(unknown)}; expected a subset of {self.MUTATION_TYPES}"
            )
        if not types:
            raise ValueError("mutation_types must name at least one mutation type")
        return types

    def _channel_argument(self) -> dict:
        if self._channel is None:
            # Stable, namespaced channel to avoid collisions with user scripts.
            self._channel = f"selenium.domMutation.{uuid.uuid4().hex}"
        return {"type": "channel", "value": {"channel": self._channel}}

    def _listener_declaration(self, types: set[str]) -> str:
        # script.addPreloadScript arguments may only be channels, so the
        # observation options are inlined into the function declaration.
        options = json.dumps(dict.fromkeys(sorted(types), True))
        return "function(channel) { return (" + DOM_MUTATION_LISTENER_JS + ")(channel, " + options + "); }"

    def _observe_types(self, channel_arg: dict, types: set[str]) -> None:
        declaration = self._listener_declaration(types)
        preload_script_id = self._script._add_preload_script(declaration, arguments=[channel_arg])
        self._preload_script_ids.append(preload_script_id)
        # Preload scripts only fire on future document creations, so also
        # invoke the observer immediately on the current page.
        driver = getattr(self._script, "_driver", None)
        if driver is not None:
            context = None
            try:
                context = driver.current_window_handle
            except Exception:
                pass
            if context is not None:
                self._script.call_function(
                    function_declaration=declaration,
                    target={"context": context},
                    await_promise=False,
                    arguments=[channel_arg],
                )

    def add_handler(self, callback: Callable, mutation_types: str | Iterable[str] | None = None) -> int:
        """Register a mutation handler for the given mutation types."""
        types = self._normalize_types(mutation_types)

        def _dispatch(message: Any) -> None:
            if not isinstance(message, dict) or message.get("channel") != self._channel:
                return
            data = message.get("data")
            value = data.get("value") if isinstance(data, dict) else None
            if value is None:
                return
            try:
                payload = json.loads(value)
            except (ValueError, TypeError):
                return
            if not isinstance(payload, dict):
                return
            mutation = dom_mutation_from_payload(payload)
            if mutation.type == "attributes" and not mutation.element_id and mutation.element_id != "0":
                return
            if mutation.type in types:
                mutation.window_handle = self._window_of(message)
                callback(mutation)

        conn = self._script._conn
        with self._lock:
            channel_arg = self._channel_argument()
            missing = set(types) - self._active_types
            if missing:
                self._observe_types(channel_arg, missing)
                self._active_types |= missing
            if not self._handlers:
                self._subscription_id = _subscribe_to_event(conn, self.EVENT)
            # Register the callback AFTER setup to avoid leaking it if setup fails.
            callback_id = conn.add_callback(_EventRef(self.EVENT), _dispatch)
            self._handlers[callback_id] = types
        return callback_id

    def remove_handler(self, callback_id: int) -> None:
        """Remove a handler; tears down observers with the last one."""
        conn = self._script._conn
        conn.remove_callback(_EventRef(self.EVENT), callback_id)
        with self._lock:
            removed = self._handlers.pop(callback_id, None)
            if removed is not None and not self._handlers:
                self._teardown(conn)

    def clear_handlers(self) -> None:
        """Remove every DOM mutation handler."""
        with self._lock:
            ids = list(self._handlers)
        for callback_id in ids:
            self.remove_handler(callback_id)

    def _teardown(self, conn: Any) -> None:
        try:
            _unsubscribe_from_event(conn, self.EVENT, self._subscription_id)
        finally:
            self._subscription_id = None
            preload_script_ids, self._preload_script_ids = self._preload_script_ids, []
            self._active_types = set()
            for preload_script_id in preload_script_ids:
                try:
                    self._script._remove_preload_script(preload_script_id)
                except Exception:
                    logger.warning("Failed to remove DOM mutation preload script %s", preload_script_id)
