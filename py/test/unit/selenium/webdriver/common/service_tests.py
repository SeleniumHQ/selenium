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


def test_start_process_windows_startupinfo_flags(monkeypatch) -> None:
    captured: dict[str, Any] = {}

    class _FakePopen:
        pid = 12345

        def __init__(self, *args, **kwargs) -> None:
            captured.update(kwargs)

    if sys.platform != "win32":

        class _FakeStartupInfo:
            dwFlags = 0
            wShowWindow = 0

        monkeypatch.setattr(sys, "platform", "win32")
        monkeypatch.setattr(subprocess, "STARTUPINFO", _FakeStartupInfo, raising=False)
        monkeypatch.setattr(subprocess, "STARTF_USESHOWWINDOW", 0x1, raising=False)
        monkeypatch.setattr(subprocess, "SW_HIDE", 0, raising=False)
        monkeypatch.setattr(subprocess, "CREATE_NEW_CONSOLE", 0x10, raising=False)

    monkeypatch.setattr(subprocess, "Popen", _FakePopen)

    service = _CleanlyExitingService(executable_path="driver")
    service._start_process("driver")

    start_info = captured["startupinfo"]
    assert start_info is not None
    assert start_info.dwFlags == subprocess.STARTF_USESHOWWINDOW
    assert start_info.wShowWindow == subprocess.SW_HIDE
