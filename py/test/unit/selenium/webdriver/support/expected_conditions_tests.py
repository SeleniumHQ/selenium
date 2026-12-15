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

from selenium.webdriver.support import expected_conditions as EC

URL = "https://example.com/path?q=1"


class FakeDriver:
    """The URL conditions only read current_url, so no browser is needed."""

    def __init__(self, current_url):
        self.current_url = current_url


@pytest.mark.parametrize(
    ("fragment", "expected"),
    [
        ("example.com", True),
        ("/path", True),
        ("?q=1", True),
        (URL, True),
        ("EXAMPLE.COM", False),
        ("other.org", False),
    ],
)
def test_url_contains(fragment, expected):
    assert EC.url_contains(fragment)(FakeDriver(URL)) is expected


@pytest.mark.parametrize(
    ("pattern", "expected"),
    [
        (r"^https://example\.com", True),
        (r"/path\?q=\d$", True),
        # searches anywhere in the URL, not only from the start
        (r"example", True),
        (r"^/path", False),
        (r"^http://", False),
        (r"q=\d{2}", False),
    ],
)
def test_url_matches(pattern, expected):
    assert EC.url_matches(pattern)(FakeDriver(URL)) is expected


@pytest.mark.parametrize(
    ("url", "expected"),
    [
        (URL, True),
        ("https://example.com/path", False),
        ("https://example.com/path?q=1/", False),
        ("https://EXAMPLE.com/path?q=1", False),
        ("", False),
    ],
)
def test_url_to_be(url, expected):
    assert EC.url_to_be(url)(FakeDriver(URL)) is expected


@pytest.mark.parametrize(
    ("url", "expected"),
    [
        (URL, False),
        ("https://example.com/path", True),
        ("https://example.com/path?q=1/", True),
        ("", True),
    ],
)
def test_url_changes(url, expected):
    assert EC.url_changes(url)(FakeDriver(URL)) is expected


def test_url_changes_follows_the_driver_as_it_navigates():
    driver = FakeDriver(URL)
    changed = EC.url_changes(URL)

    assert changed(driver) is False

    driver.current_url = "https://example.com/other"

    assert changed(driver) is True


def test_url_to_be_follows_the_driver_as_it_navigates():
    driver = FakeDriver("https://example.com/start")
    arrived = EC.url_to_be("https://example.com/done")

    assert arrived(driver) is False

    driver.current_url = "https://example.com/done"

    assert arrived(driver) is True
