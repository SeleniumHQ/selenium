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

"""A network handler's exception is raised from the next classic command, not only from ``driver.network``."""

import pytest

from selenium.webdriver.remote.command import Command
from selenium.webdriver.remote.errorhandler import ErrorHandler
from selenium.webdriver.remote.webdriver import WebDriver


class RecordingExecutor:
    def __init__(self):
        self.commands = []

    def execute(self, command, params):
        self.commands.append(command)
        return {"value": None}


class PendingErrors:
    """The surface of ``driver.network`` that ``execute`` relies on."""

    def __init__(self, *errors):
        self.errors = list(errors)

    def _raise_pending_handler_error(self):
        if self.errors:
            raise self.errors.pop(0)


def make_driver(network):
    driver = WebDriver.__new__(WebDriver)
    driver.command_executor = RecordingExecutor()
    driver.error_handler = ErrorHandler()
    driver.session_id = "session-1"
    driver._network = network
    return driver


def test_a_pending_handler_error_is_raised_instead_of_sending_the_next_command():
    driver = make_driver(PendingErrors(RuntimeError("handler broke")))

    with pytest.raises(RuntimeError, match="handler broke"):
        driver.execute(Command.GET_TITLE)
    driver.execute(Command.GET_TITLE)

    assert driver.command_executor.commands == [Command.GET_TITLE]


def test_quit_still_ends_the_session_with_a_handler_error_pending():
    driver = make_driver(PendingErrors(RuntimeError("handler broke")))

    driver.execute(Command.QUIT)

    assert driver.command_executor.commands == [Command.QUIT]


def test_commands_are_sent_as_usual_before_driver_network_is_used():
    driver = make_driver(None)

    driver.execute(Command.GET_TITLE)

    assert driver.command_executor.commands == [Command.GET_TITLE]


def test_driver_network_provides_what_execute_relies_on():
    from selenium.webdriver.common.network import Network

    assert callable(Network._raise_pending_handler_error)
