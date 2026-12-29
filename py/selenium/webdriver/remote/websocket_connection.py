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
import threading
import warnings
from ssl import CERT_NONE
from threading import Thread

from websocket import WebSocketApp

from selenium.common import WebDriverException
from selenium.webdriver.common._bidi.dispatcher import handling_event


def _snake_to_camel(name: str) -> str:
    """Convert snake_case field name to camelCase for BiDi protocol."""
    parts = name.split("_")
    return parts[0] + "".join(p.title() for p in parts[1:])


class _BiDiEncoder(json.JSONEncoder):
    """JSON encoder for BiDi dataclass instances.

    Converts snake_case field names to camelCase, strips ``None`` values,
    and flattens a ``properties`` field (e.g. ``PointerCommonProperties``)
    directly into its parent action dict as required by the BiDi spec.
    """

    def _convert(self, value):
        """Recursively convert a value, handling nested dataclasses, lists, and dicts."""
        if dataclasses.is_dataclass(value) and not isinstance(value, type):
            return self.default(value)
        if isinstance(value, list):
            return [self._convert(item) for item in value]
        if isinstance(value, dict):
            return {k: self._convert(v) for k, v in value.items()}
        return value

    def default(self, o):
        if dataclasses.is_dataclass(o) and not isinstance(o, type):
            result = {}
            for f in dataclasses.fields(o):
                value = getattr(o, f.name)
                # Skip None values unless the field is explicitly marked
                # retain_none=True in its metadata (e.g. for required-but-nullable
                # BiDi fields that must be sent as JSON null rather than omitted).
                if value is None and not f.metadata.get("retain_none"):
                    continue
                camel_key = _snake_to_camel(f.name)
                # Flatten PointerCommonProperties fields inline into the parent
                if camel_key == "properties" and dataclasses.is_dataclass(value):
                    for pf in dataclasses.fields(value):
                        pv = getattr(value, pf.name)
                        if pv is not None:
                            result[_snake_to_camel(pf.name)] = self._convert(pv)
                else:
                    result[camel_key] = self._convert(value)
            return result
        return super().default(o)


logger = logging.getLogger(__name__)


def _handle_event(callback, params):
    with handling_event():
        callback(params)


class WebSocketConnection:
    _max_log_message_size = 9999

    def __init__(self, url, timeout, interval=None):
        if not isinstance(timeout, (int, float)) or timeout < 0:
            raise WebDriverException("timeout must be a positive number")
        if interval is not None:
            warnings.warn(
                "interval does nothing and will be removed",
                DeprecationWarning,
                stacklevel=2,
            )

        self.url = url
        self.response_wait_timeout = timeout
        self.response_wait_interval = interval

        self.callbacks = {}
        self._command_guards = []
        self._event_receiver = None
        self._event_receiver_lock = threading.Lock()
        self._closing = False
        self.session_id = None
        self._id = 0
        self._id_lock = threading.Lock()
        self._messages = {}
        self._started = threading.Event()
        self._events = {}
        self._events_lock = threading.Lock()

        self._start_ws()
        if not self._started.wait(timeout=self.response_wait_timeout):
            # Stop the listener thread so a failed connection doesn't keep retrying in the background
            self.close()
            raise WebDriverException("Timed out waiting for connection to start")

    def close(self):
        self._closing = True
        # Close the socket first so ``run_forever`` returns; only then join the
        # thread. Joining first would block for the full ``response_wait_timeout``
        # because the thread does not exit until the connection is closed.
        if self._ws is not None:
            try:
                self._ws.close()
            except Exception as e:
                logger.debug(f"Error while closing websocket connection: {e}")
        if self._ws_thread is not None:
            self._ws_thread.join(timeout=self.response_wait_timeout)
        self._started.clear()
        self._ws = None
        self._close_event_receiver()

    @property
    def event_receiver(self):
        return self._event_receiver

    def attach_event_receiver(self, factory):
        """Return the receiver of every event, creating it with ``factory`` if none is attached yet.

        Every event is handed to ``receiver.receive(method, params)`` alongside the callbacks registered
        here. ``receive`` runs on the socket's reader thread, so it must return quickly. The receiver is
        closed with ``receiver.close()`` when the connection closes.
        """
        with self._event_receiver_lock:
            if self._event_receiver is None:
                self._event_receiver = factory()
            # Checked after assigning so a close racing the attach still closes it.
            if self._closing:
                self._event_receiver.close()
            return self._event_receiver

    def _close_event_receiver(self):
        with self._event_receiver_lock:
            if self._event_receiver is not None:
                self._event_receiver.close()

    def add_command_guard(self, guard):
        """Call ``guard`` before every command is sent; whatever it raises stops the command."""
        self._command_guards.append(guard)

    def _round_trip(self, payload):
        """Assign an id, envelope and send the frame, and return the correlated raw reply.

        Shared by ``execute`` (coroutine path) and ``send_cmd`` (direct path). Raises on
        timeout; the caller decides what to do with a reply that carries ``error``.
        """
        for guard in list(self._command_guards):
            guard()
        with self._id_lock:
            self._id += 1
            current_id = self._id

        payload["id"] = current_id
        if self.session_id:
            payload["sessionId"] = self.session_id
        data = json.dumps(payload, cls=_BiDiEncoder)

        event = threading.Event()
        with self._events_lock:
            self._events[current_id] = event
        try:
            logger.debug(f"-> {data}"[: self._max_log_message_size])
            self._ws.send(data)

            if not event.wait(timeout=self.response_wait_timeout):
                raise WebDriverException(f"Timed out waiting for response to BiDi command {current_id}")
            with self._events_lock:
                response = self._messages.pop(current_id, None)
            if response is None:
                raise WebDriverException(
                    f"WebSocket connection closed while waiting for response to BiDi command {current_id}"
                )
            return response
        finally:
            with self._events_lock:
                self._events.pop(current_id, None)
                self._messages.pop(current_id, None)

    def send_cmd(self, method, params):
        """Send one command and return its raw reply (``result`` or ``error`` left intact).

        The dumb-send counterpart to ``execute``: no coroutine, no error raising. The
        caller parses the reply into its declared type and raises on ``error`` itself.
        """
        return self._round_trip({"method": method, "params": params})

    def execute(self, command):
        response = self._round_trip(self._serialize_command(command))

        if "error" in response:
            error = response["error"]
            if "message" in response:
                error_msg = f"{error}: {response['message']}"
                raise WebDriverException(error_msg)
            else:
                raise WebDriverException(error)
        else:
            result = response["result"]
            return self._deserialize_result(result, command)

    def add_callback(self, event, callback):
        event_name = event.event_class
        if event_name not in self.callbacks:
            self.callbacks[event_name] = []

        def _callback(params):
            callback(event.from_json(params))

        self.callbacks[event_name].append(_callback)
        return id(_callback)

    on = add_callback

    def remove_callback(self, event, callback_id):
        event_name = event.event_class
        if event_name in self.callbacks:
            for callback in self.callbacks[event_name]:
                if id(callback) == callback_id:
                    self.callbacks[event_name].remove(callback)
                    return

    def _serialize_command(self, command):
        return next(command)

    def _deserialize_result(self, result, command):
        try:
            _ = command.send(result)
            raise WebDriverException("The command's generator function did not exit when expected!")
        except StopIteration as exit:
            return exit.value

    def _start_ws(self):
        def on_open(ws):
            self._started.set()

        def on_message(ws, message):
            self._process_message(message)

        def on_error(ws, error):
            logger.debug(f"error: {error}")
            ws.close()

        def run_socket():
            try:
                if self.url.startswith("wss://"):
                    ws.run_forever(sslopt={"cert_reqs": CERT_NONE}, suppress_origin=True)
                else:
                    ws.run_forever(suppress_origin=True)
            finally:
                self._closing = True
                self._release_pending()
                self._close_event_receiver()

        ws = WebSocketApp(self.url, on_open=on_open, on_message=on_message, on_error=on_error)
        self._ws = ws
        self._ws_thread = Thread(target=run_socket, daemon=True)
        self._ws_thread.start()

    def _process_message(self, message):
        message = json.loads(message)
        logger.debug(f"<- {message}"[: self._max_log_message_size])

        if "id" in message:
            msg_id = message["id"]
            # Replies to commands that already timed out are dropped so they don't accumulate
            with self._events_lock:
                event = self._events.get(msg_id)
                if event is not None:
                    self._messages[msg_id] = message
                    event.set()

        if "method" in message:
            params = message["params"]
            for callback in self.callbacks.get(message["method"], []):
                Thread(target=_handle_event, args=(callback, params), daemon=True).start()
            if self._event_receiver is not None:
                self._event_receiver.receive(message["method"], params)

    def _release_pending(self):
        # Once the socket is gone no reply can arrive, so wake waiters instead of letting them run out the timeout
        with self._events_lock:
            for event in self._events.values():
                event.set()
