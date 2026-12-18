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

import json
import logging
from unittest import mock

import pytest

from selenium import webdriver
from selenium.webdriver.remote.remote_connection import RemoteConnection


@pytest.fixture(
    params=[
        (webdriver.Chrome, webdriver.ChromeOptions, webdriver.ChromeService),
        (webdriver.Edge, webdriver.EdgeOptions, webdriver.EdgeService),
        (webdriver.Firefox, webdriver.FirefoxOptions, webdriver.FirefoxService),
    ]
)
def browser(request):
    return request.param


def intercept_session_requests(monkeypatch):
    requests = []

    def request(_connection, method, url, body=None):
        if method == "POST" and url.endswith("/session"):
            requests.append(json.loads(body)["capabilities"]["alwaysMatch"])
            return {"value": {"sessionId": "test-session", "capabilities": {}}}
        return {"value": None}

    monkeypatch.setattr(RemoteConnection, "_request", request)
    return requests


@pytest.mark.parametrize("explicit_binary", [False, True])
def test_manager_browser_path_only_applies_to_new_session(browser, monkeypatch, tmp_path, caplog, explicit_binary):
    driver_type, options_type, service_type = browser
    options = options_type()
    options.add_argument("--headless")
    driver_path = tmp_path / "driver"
    driver_path.touch()
    explicit_path = tmp_path / "custom-browser"
    if explicit_binary:
        explicit_path.touch()
        options.binary_location = str(explicit_path)

    manager_args = []

    def resolve_paths(_manager, args):
        manager_args.append(args)
        version = args[args.index("--browser-version") + 1]
        browser_path = explicit_path if explicit_binary else tmp_path / f"browser-{version}"
        browser_path.touch()
        return {"driver_path": str(driver_path), "browser_path": str(browser_path)}

    monkeypatch.setattr(service_type, "env_path", lambda _service: None)
    monkeypatch.setattr(service_type, "start", lambda _service: None)
    monkeypatch.setattr(service_type, "stop", lambda _service: None)
    monkeypatch.setattr("selenium.webdriver.common.driver_finder.SeleniumManager.binary_paths", resolve_paths)
    requests = intercept_session_requests(monkeypatch)
    caplog.set_level(logging.DEBUG)

    for version in ("157", "156"):
        options.browser_version = version
        previous_capabilities = options.to_capabilities().copy()
        with driver_type(service=service_type(), options=options):
            assert options.browser_version == version
            assert options.binary_location == (str(explicit_path) if explicit_binary else "")
            assert options.capabilities == previous_capabilities

        expected = ["--browser", options.capabilities["browserName"], "--browser-version", version]
        if explicit_binary:
            expected += ["--browser-path", str(explicit_path)]
        assert manager_args[-1] == expected
        resolved_path = explicit_path if explicit_binary else tmp_path / f"browser-{version}"
        assert "browserVersion" not in requests[-1]
        assert requests[-1][options.KEY]["binary"] == str(resolved_path)
        assert requests[-1][options.KEY]["args"] == ["--headless"]
        assert any(
            entry.levelno == logging.DEBUG and f"browserVersion {version}" in entry.getMessage()
            for entry in caplog.records
        )

    assert len(manager_args) == len(requests) == 2


def test_explicit_driver_preserves_requested_session_capabilities(browser, monkeypatch, tmp_path):
    driver_type, options_type, service_type = browser
    options = options_type()
    options.browser_version = "157"
    options.binary_location = str(tmp_path / "browser")
    driver_path = tmp_path / "driver"
    driver_path.touch()
    monkeypatch.setattr(service_type, "env_path", lambda _service: None)
    monkeypatch.setattr(service_type, "start", lambda _service: None)
    monkeypatch.setattr(service_type, "stop", lambda _service: None)
    manager = mock.Mock(side_effect=AssertionError("Selenium Manager should not be called"))
    monkeypatch.setattr("selenium.webdriver.common.driver_finder.SeleniumManager.binary_paths", manager)
    requests = intercept_session_requests(monkeypatch)

    with driver_type(service=service_type(executable_path=str(driver_path)), options=options):
        assert options.browser_version == "157"

    assert requests[0]["browserVersion"] == "157"
    assert requests[0][options.KEY]["binary"] == options.binary_location
    manager.assert_not_called()
