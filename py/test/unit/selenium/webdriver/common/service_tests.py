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

import os
import subprocess
import sys
from contextlib import suppress
from typing import Any

import pytest

from selenium.common.exceptions import WebDriverException
from selenium.webdriver.common import utils
from selenium.webdriver.common.service import Service


class _UnreachableService(Service):
    """A driver process that launches successfully but never serves /status."""

    def command_line_args(self):
        return ["-c", "import time; time.sleep(30)"]


class _CleanlyExitingService(Service):
    """A driver process that exits with status 0 before serving /status."""

    def command_line_args(self):
        return ["-c", "pass"]


def test_start_terminates_process_when_never_connectable(monkeypatch):
    monkeypatch.setattr(Service, "is_connectable", lambda self: False)

    service = _UnreachableService(executable_path=sys.executable, port=utils.free_port())
    service._start_timeout = 0.5

    try:
        with pytest.raises(WebDriverException, match="Can not connect to the Service"):
            service.start()

        assert service.process.poll() is not None
    finally:
        service.stop()


def test_start_raises_when_process_exits_cleanly_before_connecting(monkeypatch):
    monkeypatch.setattr(Service, "is_connectable", lambda self: False)

    service = _CleanlyExitingService(executable_path=sys.executable, port=utils.free_port())

    try:
        with pytest.raises(WebDriverException, match="Status code was: 0"):
            service.start()
    finally:
        service.stop()


def test_empty_env_mapping_is_preserved() -> None:
    service = _CleanlyExitingService(executable_path="driver", env={})

    assert service.env == {}


@pytest.mark.skipif(sys.platform != "win32", reason="Windows-specific STARTUPINFO behavior")
def test_start_process_windows_startupinfo_flags(monkeypatch) -> None:
    captured: dict[str, Any] = {}

    class _FakePopen:
        pid = 12345

        def __init__(self, *args, **kwargs) -> None:
            captured.update(kwargs)

    monkeypatch.setattr(subprocess, "Popen", _FakePopen)

    service = _CleanlyExitingService(executable_path="driver")
    service._start_process("driver")

    start_info = captured["startupinfo"]
    assert isinstance(start_info, subprocess.STARTUPINFO)
    assert start_info.dwFlags == subprocess.STARTF_USESHOWWINDOW
    assert start_info.wShowWindow == subprocess.SW_HIDE


def test_stop_before_start_does_not_raise() -> None:
    service = _CleanlyExitingService(executable_path="driver")

    assert service.process is None
    service.stop()


def test_stop_does_not_close_external_log_output_fd(tmp_path) -> None:
    fd = os.open(str(tmp_path / "external.log"), os.O_CREAT | os.O_RDWR)
    try:
        service = _CleanlyExitingService(executable_path="driver", log_output=fd)

        service.stop()
        service.stop()

        # File descriptor must still be open for the caller.
        os.fstat(fd)
    finally:
        # Prevent cleanup errors from masking a test error.
        with suppress(OSError):
            os.close(fd)


def test_stop_closes_owned_log_output_path_and_is_idempotent(tmp_path) -> None:
    log_path = tmp_path / "owned.log"
    service = _CleanlyExitingService(executable_path="driver", log_output=str(log_path))

    assert service.log_output is not None
    assert not isinstance(service.log_output, int)
    assert not service.log_output.closed

    service.stop()
    assert service.log_output.closed

    # Calling stop() a second time should remain a safe no-op.
    service.stop()


@pytest.fixture
def popen_calls(monkeypatch):
    calls: list[dict[str, Any]] = []

    class _FakePopen:
        pid = 12345

        def __init__(self, args, **kwargs) -> None:
            calls.append(kwargs)

    monkeypatch.setattr(subprocess, "Popen", _FakePopen)
    return calls


@pytest.mark.parametrize(
    "popen_kw",
    [
        {"creationflags": 0x08000000},
        {"creation_flags": 0x08000000},
        {"creationflags": 0x08000000, "creation_flags": 1},
    ],
)
def test_popen_kw_creation_flags_reach_popen(popen_calls, popen_kw) -> None:
    service = _CleanlyExitingService(executable_path="driver", popen_kw=popen_kw)
    service._start_process("driver")

    assert popen_calls[0]["creationflags"] == 0x08000000
    assert "creation_flags" not in popen_calls[0]


def test_popen_kw_is_not_mutated_across_launches(popen_calls) -> None:
    caller_kw = {"creation_flags": 0x08000000, "close_fds": False}
    service = _CleanlyExitingService(executable_path="driver", popen_kw=caller_kw)
    service._start_process("driver")
    service._start_process("driver")

    assert caller_kw == {"creation_flags": 0x08000000, "close_fds": False}
    assert [c["close_fds"] for c in popen_calls] == [False, False]
