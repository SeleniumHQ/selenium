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

import subprocess
import sys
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


def test_popen_kw_accepts_creationflags_without_mutating_caller_dict(monkeypatch) -> None:
    launches: list[dict[str, Any]] = []

    class _FakePopen:
        pid = 12345

        def __init__(
            self,
            args,
            *,
            env=None,
            close_fds=True,
            stdout=None,
            stderr=None,
            stdin=None,
            creationflags=0,
            startupinfo=None,
            **kwargs,
        ) -> None:
            launches.append({"creationflags": creationflags, "close_fds": close_fds, "extra": kwargs})

    monkeypatch.setattr(subprocess, "Popen", _FakePopen)

    flag = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
    caller_kw = {"creationflags": flag, "close_fds": False}
    service = _CleanlyExitingService(executable_path="driver", popen_kw=caller_kw)
    service._start_process("driver")
    service._start_process("driver")

    assert service.creation_flags == flag
    assert launches == [
        {"creationflags": flag, "close_fds": False, "extra": {}},
        {"creationflags": flag, "close_fds": False, "extra": {}},
    ]
    assert caller_kw == {"creationflags": flag, "close_fds": False}


def test_popen_kw_creation_flags_backwards_compatible_without_mutating_caller_dict(monkeypatch) -> None:
    captured: dict[str, Any] = {}

    class _FakePopen:
        pid = 12345

        def __init__(
            self,
            args,
            *,
            env=None,
            close_fds=True,
            stdout=None,
            stderr=None,
            stdin=None,
            creationflags=0,
            startupinfo=None,
            **kwargs,
        ) -> None:
            captured["creationflags"] = creationflags
            captured["extra"] = kwargs

    monkeypatch.setattr(subprocess, "Popen", _FakePopen)

    flag = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
    caller_kw = {"creation_flags": flag}
    service = _CleanlyExitingService(executable_path="driver", popen_kw=caller_kw)
    service._start_process("driver")

    assert service.creation_flags == flag
    assert captured["creationflags"] == flag
    assert captured["extra"] == {}
    assert caller_kw == {"creation_flags": flag}


@pytest.mark.parametrize(
    "caller_kw",
    [
        {"creationflags": 1, "creation_flags": 2},
        {"creationflags": 1, "creation_flags": None},
        {"creationflags": None, "creation_flags": 2},
        {"creationflags": None, "creation_flags": None},
    ],
)
def test_popen_kw_rejects_both_creationflags_and_creation_flags(caller_kw: dict[str, Any]) -> None:
    expected = dict(caller_kw)
    with pytest.raises(ValueError, match="Cannot specify both 'creationflags' and 'creation_flags'"):
        _CleanlyExitingService(executable_path="driver", popen_kw=caller_kw)

    assert caller_kw == expected
