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

from selenium.webdriver.support.color import Color


def test_color_can_be_subclassed():
    class MyColor(Color):
        pass

    assert isinstance(MyColor.from_string("rgb(1, 2, 3)"), MyColor)


def test_rgb_to_rgb():
    rgb = "rgb(1, 2, 3)"
    assert Color.from_string(rgb).rgb == rgb


def test_rgb_to_rgba():
    rgb = "rgb(1, 2, 3)"
    assert Color.from_string(rgb).rgba == "rgba(1, 2, 3, 1)"


def test_rgb_pct_to_rgba():
    rgb = "rgb(10%, 20%, 30%)"
    assert Color.from_string(rgb).rgba == "rgba(25, 51, 76, 1)"


def test_rgb_allows_whitespace():
    rgb = "rgb(\t1,   2    , 3)"
    assert Color.from_string(rgb).rgb == "rgb(1, 2, 3)"


def test_rgba_to_rgba():
    rgba = "rgba(1, 2, 3, 0.5)"
    assert Color.from_string(rgba).rgba == rgba


def test_rgba_pct_to_rgba():
    rgba = "rgba(10%, 20%, 30%, 0.5)"
    assert Color.from_string(rgba).rgba == "rgba(25, 51, 76, 0.5)"


def test_hex_to_hex():
    hex_ = "#ff00a0"
    assert Color.from_string(hex_).hex == hex_


def test_hex_to_rgb():
    hex_ = "#01Ff03"
    rgb = "rgb(1, 255, 3)"
    assert Color.from_string(hex_).rgb == rgb


def test_hex_to_rgba():
    hex_ = "#01Ff03"
    rgba = "rgba(1, 255, 3, 1)"
    assert Color.from_string(hex_).rgba == rgba

    hex_ = "#00ff33"
    rgba = "rgba(0, 255, 51, 1)"
    assert Color.from_string(hex_).rgba == rgba


def test_rgb_to_hex():
    assert Color.from_string("rgb(1, 255, 3)").hex == "#01ff03"


def test_hex3_to_rgba():
    assert Color.from_string("#0f3").rgba == "rgba(0, 255, 51, 1)"


def test_hsl_to_rgba():
    hsl = "hsl(120, 100%, 25%)"
    rgba = "rgba(0, 128, 0, 1)"
    assert Color.from_string(hsl).rgba == rgba

    hsl = "hsl(100, 0%, 50%)"
    rgba = "rgba(128, 128, 128, 1)"
    assert Color.from_string(hsl).rgba == rgba


def test_hsla_to_rgba():
    hsla = "hsla(120, 100%, 25%, 1)"
    rgba = "rgba(0, 128, 0, 1)"
    assert Color.from_string(hsla).rgba == rgba

    hsla = "hsla(100, 0%, 50%, 0.5)"
    rgba = "rgba(128, 128, 128, 0.5)"
    assert Color.from_string(hsla).rgba == rgba


def test_named_color():
    assert Color.from_string("green").rgba == "rgba(0, 128, 0, 1)"
    assert Color.from_string("gray").rgba == "rgba(128, 128, 128, 1)"
    assert Color.from_string("aqua").hex == "#00ffff"
    assert Color.from_string("transparent").rgba == "rgba(0, 0, 0, 0)"
    assert Color.from_string("rebeccapurple").rgba == "rgba(102, 51, 153, 1)"


def test_equals():
    assert Color.from_string("#f00") == Color.from_string("rgb(255, 0, 0)")
    assert Color.from_string("rgba(30, 30, 30, 0.2)") != Color.from_string("rgba(30, 30, 30, 1)")


def test_hash():
    hash1 = hash(Color.from_string("#f00"))
    hash2 = hash(Color.from_string("rgb(255, 0, 0)"))
    assert hash1 == hash2


def test_string_representations():
    hex_ = "#01Ff03"
    assert str(Color.from_string(hex_)) == "Color: rgba(1, 255, 3, 1)"
    assert repr(Color.from_string(hex_)) == "Color(red=1, green=255, blue=3, alpha=1)"


def test_hex_rejects_trailing_characters():
    with pytest.raises(ValueError):
        Color.from_string("#12345")


def test_8_digit_hex_to_rgba():
    assert Color.from_string("#ff000080").rgba == "rgba(255, 0, 0, 0.5)"


def test_4_digit_hex_to_rgba():
    assert Color.from_string("#f008").rgba == "rgba(255, 0, 0, 0.533)"


def test_hex_alpha_rounds_ties_like_browsers():
    assert Color.from_string("#ff00004c").rgba == "rgba(255, 0, 0, 0.298)"
    assert Color.from_string("#ff00004d").rgba == "rgba(255, 0, 0, 0.3)"


@pytest.mark.parametrize(
    ("css", "expected"),
    [
        ("oklch(0.623 0.214 259.815)", "rgba(43, 127, 255, 1)"),
        ("oklch(62.3% 0.214 259.815deg)", "rgba(43, 127, 255, 1)"),
        ("oklab(0.627955 0.224863 0.125846)", "rgba(255, 0, 0, 1)"),
        ("oklch(0.623 0.214 259.815 / 0.5)", "rgba(43, 127, 255, 0.5)"),
        ("oklab(0.627955 0.224863 0.125846 / 25%)", "rgba(255, 0, 0, 0.25)"),
        ("oklch(1 0 none)", "rgba(255, 255, 255, 1)"),
    ],
)
def test_oklab_and_oklch_to_rgba(css, expected):
    assert Color.from_string(css).rgba == expected


def test_oklch_clamps_negative_chroma():
    assert Color.from_string("oklch(0.5 -0.1 30)") == Color.from_string("oklch(0.5 0 30)")


@pytest.mark.parametrize(
    ("css", "clamped"),
    [
        ("oklab(1.2 0.1 0.1)", "oklab(1 0.1 0.1)"),
        ("oklab(-0.2 0.1 0.1)", "oklab(0 0.1 0.1)"),
        ("oklch(120% 0.1 30)", "oklch(100% 0.1 30)"),
    ],
)
def test_oklab_and_oklch_clamp_lightness(css, clamped):
    assert Color.from_string(css) == Color.from_string(clamped)


@pytest.mark.parametrize(
    "css",
    [
        "OKLCH(+0.623 0.214 259.815DEG)",
        "oklch(0.623 0.214 0.72171turn)",
        "oklch(0.623 0.214 288.68333grad)",
        "oklch(0.623 0.214 4.53466rad)",
        "oklch(0.623 0.214 259.815 / NONE)",
    ],
)
def test_oklch_accepts_css_spellings(css):
    assert Color.from_string(css).rgb == "rgb(43, 127, 255)"


@pytest.mark.parametrize(
    "css",
    [
        "oklch(0.5 0.1 50%)",
        "oklab(0.5deg 0.1 0.1)",
        "oklch(0.5 0.1deg 30)",
        "oklab(0.5 1e200 0)",
        "oklab(0.5 1e400 0)",
        "oklab(0.5 0. 0)",
        "oklab(0.5 \u0661 0)",
        "oklab(0.5\x0b0.1 0)",
    ],
)
def test_oklab_and_oklch_reject_invalid_values(css):
    with pytest.raises(ValueError):
        Color.from_string(css)


@pytest.mark.parametrize("hue", ["360", "720deg", "1e16turn", "1e308turn", "400grad", "-360deg"])
def test_oklch_reduces_hue_to_one_revolution(hue):
    assert Color.from_string(f"oklch(0.7 0.1 {hue})") == Color.from_string("oklch(0.7 0.1 0)")


@pytest.mark.parametrize(
    ("css", "expected"),
    [
        ("lab(54.2917 80.8125 69.8851)", "rgba(255, 0, 0, 1)"),
        ("lch(54.2917 106.839 40.8526)", "rgba(255, 0, 0, 1)"),
        ("lab(100% 0 0)", "rgba(255, 255, 255, 1)"),
        ("lch(54.2917 106.839 0.11348turn / 50%)", "rgba(255, 0, 0, 0.5)"),
        ("color(srgb 0.4 0 0.4)", "rgba(102, 0, 102, 1)"),
        ("color(srgb 40% 0% 40% / 0.5)", "rgba(102, 0, 102, 0.5)"),
        ("color(srgb-linear 1 1 1)", "rgba(255, 255, 255, 1)"),
        ("color(display-p3 1 1 1)", "rgba(255, 255, 255, 1)"),
        ("color(display-p3 1 0 0)", "rgba(255, 0, 0, 1)"),
        ("COLOR(Display-P3 0 1 none)", "rgba(0, 255, 0, 1)"),
    ],
)
def test_lab_lch_and_color_function_to_rgba(css, expected):
    assert Color.from_string(css).rgba == expected


@pytest.mark.parametrize(
    ("css", "clamped"),
    [
        ("lab(120 10 10)", "lab(100 10 10)"),
        ("lab(-5 10 10)", "lab(0 10 10)"),
        ("lch(50 -10 30)", "lch(50 0 30)"),
        ("lch(50 30 720)", "lch(50 30 0)"),
    ],
)
def test_lab_and_lch_clamp_like_css(css, clamped):
    assert Color.from_string(css) == Color.from_string(clamped)


@pytest.mark.parametrize(
    "css",
    [
        "lab(50 20deg 0)",
        "lch(50 20 30%)",
        "color(rec2020 1 0 0)",
        "color(srgb 1 0 0deg)",
        "color(srgb 1 0)",
        "lab(50 1e300 0)",
        "color(display-p3 1e300 0 0)",
    ],
)
def test_lab_lch_and_color_function_reject_invalid_values(css):
    with pytest.raises(ValueError):
        Color.from_string(css)


@pytest.mark.parametrize(
    ("css", "expected"),
    [
        ("lab(0 100 100)", "rgba(0, 0, 0, 1)"),
        ("lab(-10% -80 60 / 0.5)", "rgba(0, 0, 0, 0.5)"),
        ("lab(100 -50 50)", "rgba(255, 255, 255, 1)"),
        ("lch(0 80 30)", "rgba(0, 0, 0, 1)"),
        ("lch(120% 80 30)", "rgba(255, 255, 255, 1)"),
    ],
)
def test_lab_and_lch_lightness_endpoints_are_black_and_white(css, expected):
    assert Color.from_string(css).rgba == expected
