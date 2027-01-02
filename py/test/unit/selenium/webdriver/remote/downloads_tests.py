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

import base64
import io
import zipfile

import pytest

from selenium.common.exceptions import WebDriverException
from selenium.webdriver.chrome.options import Options as ChromeOptions
from selenium.webdriver.remote.command import Command
from selenium.webdriver.remote.webdriver import WebDriver


@pytest.fixture
def execute(mocker):
    return mocker.patch("selenium.webdriver.remote.webdriver.WebDriver.execute")


@pytest.fixture
def driver(mocker, execute):
    mocker.patch("selenium.webdriver.remote.webdriver.WebDriver.start_session")
    return WebDriver(options=ChromeOptions())


@pytest.fixture(params=[{}, {"se:downloadsEnabled": False}], ids=["missing", "false"])
def driver_without_downloads(request, driver):
    driver.caps = request.param
    return driver


@pytest.fixture
def driver_with_downloads(driver):
    driver.caps = {"se:downloadsEnabled": True}
    return driver


def test_get_downloadable_files_raises_when_downloads_not_enabled(driver_without_downloads, execute):
    with pytest.raises(WebDriverException, match="You must enable downloads"):
        driver_without_downloads.get_downloadable_files()

    execute.assert_not_called()


def test_download_file_raises_when_downloads_not_enabled(driver_without_downloads, execute, tmp_path):
    target_directory = tmp_path / "downloads"

    with pytest.raises(WebDriverException, match="You must enable downloads"):
        driver_without_downloads.download_file("file.txt", str(target_directory))

    execute.assert_not_called()
    assert not target_directory.exists()


def test_delete_downloadable_files_raises_when_downloads_not_enabled(driver_without_downloads, execute):
    with pytest.raises(WebDriverException, match="You must enable downloads"):
        driver_without_downloads.delete_downloadable_files()

    execute.assert_not_called()


def test_get_downloadable_files_when_downloads_enabled(driver_with_downloads, execute):
    execute.return_value = {"value": {"names": ["file.txt"]}}

    assert driver_with_downloads.get_downloadable_files() == ["file.txt"]
    execute.assert_called_once_with(Command.GET_DOWNLOADABLE_FILES)


def test_download_file_when_downloads_enabled(driver_with_downloads, execute, tmp_path):
    archive = io.BytesIO()
    with zipfile.ZipFile(archive, "w") as zip_ref:
        zip_ref.writestr("file.txt", "content")
    execute.return_value = {"value": {"contents": base64.b64encode(archive.getvalue()).decode()}}
    target_directory = tmp_path / "downloads"

    driver_with_downloads.download_file("file.txt", str(target_directory))

    execute.assert_called_once_with(Command.DOWNLOAD_FILE, {"name": "file.txt"})
    assert (target_directory / "file.txt").read_text() == "content"


def test_delete_downloadable_files_when_downloads_enabled(driver_with_downloads, execute):
    driver_with_downloads.delete_downloadable_files()

    execute.assert_called_once_with(Command.DELETE_DOWNLOADABLE_FILES)
