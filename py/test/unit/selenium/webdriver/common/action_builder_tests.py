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

from selenium.webdriver.common.actions import interaction
from selenium.webdriver.common.actions.action_builder import ActionBuilder
from selenium.webdriver.common.actions.key_input import KeyInput
from selenium.webdriver.common.actions.pointer_input import PointerInput
from selenium.webdriver.common.actions.wheel_input import WheelInput

NO_DRIVER = None


@pytest.mark.parametrize(
    ("name", "kind"),
    [("mouse", PointerInput), ("key", KeyInput), ("wheel", WheelInput)],
)
def test_get_device_with_finds_a_default_device_by_name(name, kind):
    action_builder = ActionBuilder(NO_DRIVER)

    device = action_builder.get_device_with(name)

    assert isinstance(device, kind)
    assert device.name == name


def test_get_device_with_finds_a_device_passed_to_the_constructor():
    mouse = PointerInput(interaction.POINTER_MOUSE, "test mouse")

    action_builder = ActionBuilder(NO_DRIVER, mouse=mouse)

    assert action_builder.get_device_with("test mouse") is mouse


@pytest.mark.parametrize(
    ("add_input", "args"),
    [
        ("add_key_input", ("keyboard2",)),
        ("add_pointer_input", (interaction.POINTER_TOUCH, "finger")),
        ("add_wheel_input", ("wheel2",)),
    ],
)
def test_get_device_with_finds_an_added_device(add_input, args):
    action_builder = ActionBuilder(NO_DRIVER)

    new_input = getattr(action_builder, add_input)(*args)

    assert action_builder.get_device_with(new_input.name) is new_input


def test_get_device_with_returns_none_when_no_device_has_that_name():
    action_builder = ActionBuilder(NO_DRIVER)

    assert action_builder.get_device_with("no such device") is None
