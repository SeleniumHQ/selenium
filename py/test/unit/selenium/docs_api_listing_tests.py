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

"""API documentation includes modules generated while building Selenium."""

from pathlib import Path

from generate_api_module_listing import generate_listing


def test_api_listing_includes_generated_bidi_modules(tmp_path: Path) -> None:
    listing = tmp_path / "api.rst"
    generate_listing(listing)
    content = listing.read_text(encoding="utf-8")

    assert ":toctree: selenium_webdriver_common_bidi" in content
    assert "   selenium.webdriver.common.bidi.network\n" in content
    assert ":toctree: selenium_webdriver_common__bidi" in content
    assert "   selenium.webdriver.common._bidi.network\n" in content
    assert "selenium.webdriver.common.devtools." not in content
