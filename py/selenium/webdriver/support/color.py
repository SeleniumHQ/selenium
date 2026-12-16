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

from __future__ import annotations

import math
from collections.abc import Callable, Sequence
from re import Match
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from typing import SupportsFloat, SupportsIndex, SupportsInt

    ParseableFloat = SupportsFloat | SupportsIndex | str | bytes | bytearray
    ParseableInt = SupportsInt | SupportsIndex | str | bytes


RGB_PATTERN = r"^\s*rgb\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\)\s*$"
RGB_PCT_PATTERN = (
    r"^\s*rgb\(\s*(\d{1,3}|\d{1,2}\.\d+)%\s*,\s*(\d{1,3}|\d{1,2}\.\d+)%\s*,\s*(\d{1,3}|\d{1,2}\.\d+)%\s*\)\s*$"
)
RGBA_PATTERN = r"^\s*rgba\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(0|1|0\.\d+)\s*\)\s*$"
RGBA_PCT_PATTERN = (
    r"^\s*rgba\(\s*(\d{1,3}|\d{1,2}\.\d+)%\s*,\s*(\d{1,3}|\d{1,2}\.\d+)%\s*,"
    + r"\s*(\d{1,3}|\d{1,2}\.\d+)%\s*,\s*(0|1|0\.\d+)\s*\)\s*$"
)
HEX_PATTERN = r"^\s*#([A-Fa-f0-9]{2})([A-Fa-f0-9]{2})([A-Fa-f0-9]{2})\s*$"
HEX3_PATTERN = r"^\s*#([A-Fa-f0-9])([A-Fa-f0-9])([A-Fa-f0-9])\s*$"
HEX8_PATTERN = r"^\s*#([A-Fa-f0-9]{2})([A-Fa-f0-9]{2})([A-Fa-f0-9]{2})([A-Fa-f0-9]{2})\s*$"
HEX4_PATTERN = r"^\s*#([A-Fa-f0-9])([A-Fa-f0-9])([A-Fa-f0-9])([A-Fa-f0-9])\s*$"
HSL_PATTERN = r"^\s*hsl\(\s*(\d{1,3})\s*,\s*(\d{1,3})%\s*,\s*(\d{1,3})%\s*\)\s*$"
HSLA_PATTERN = r"^\s*hsla\(\s*(\d{1,3})\s*,\s*(\d{1,3})%\s*,\s*(\d{1,3})%\s*,\s*(0|1|0\.\d+)\s*\)\s*$"

# CSS Color 4 functions, in the space-separated syntax browsers return from computed style, for example
# "oklch(0.623 0.214 259.815)", "lab(54.29 80.81 69.89 / 0.5)" or "color(display-p3 1 0 0)". Hue may be an angle;
# the other components may be percentages. Function names, units and "none" are ASCII case-insensitive.
_CSS_WS = r"[ \t\n\r\f]"
_CSS_NUMBER = r"[+-]?(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)(?:e[+-]?[0-9]+)?"
_CSS_NUMBER_OR_PERCENT = rf"({_CSS_NUMBER}%?|none)"
_CSS_HUE = rf"({_CSS_NUMBER}(?:deg|grad|rad|turn)?|none)"
_CSS_ALPHA_AND_CLOSE = rf"(?:{_CSS_WS}*/{_CSS_WS}*{_CSS_NUMBER_OR_PERCENT})?{_CSS_WS}*\){_CSS_WS}*$"
OKLAB_PATTERN = (
    rf"(?ai)^{_CSS_WS}*oklab\({_CSS_WS}*{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+"
    + _CSS_NUMBER_OR_PERCENT
    + _CSS_ALPHA_AND_CLOSE
)
OKLCH_PATTERN = (
    rf"(?ai)^{_CSS_WS}*oklch\({_CSS_WS}*{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+"
    + _CSS_HUE
    + _CSS_ALPHA_AND_CLOSE
)
LAB_PATTERN = (
    rf"(?ai)^{_CSS_WS}*lab\({_CSS_WS}*{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+"
    + _CSS_NUMBER_OR_PERCENT
    + _CSS_ALPHA_AND_CLOSE
)
LCH_PATTERN = (
    rf"(?ai)^{_CSS_WS}*lch\({_CSS_WS}*{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+"
    + _CSS_HUE
    + _CSS_ALPHA_AND_CLOSE
)
COLOR_FUNCTION_PATTERN = (
    rf"(?ai)^{_CSS_WS}*color\({_CSS_WS}*(srgb-linear|srgb|display-p3){_CSS_WS}+{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+"
    + rf"{_CSS_NUMBER_OR_PERCENT}{_CSS_WS}+{_CSS_NUMBER_OR_PERCENT}"
    + _CSS_ALPHA_AND_CLOSE
)


class Color:
    """Color conversion support class.

    Example:
    ::

        from selenium.webdriver.support.color import Color

        print(Color.from_string("#00ff33").rgba)
        print(Color.from_string("rgb(1, 255, 3)").hex)
        print(Color.from_string("blue").rgba)
    """

    @classmethod
    def from_string(cls, str_: str) -> Color:
        import re

        class Matcher:
            match_obj: Match[str] | None

            def __init__(self) -> None:
                self.match_obj = None

            def match(self, pattern: str, str_: str) -> Match[str] | None:
                self.match_obj = re.match(pattern, str_)
                return self.match_obj

            @property
            def groups(self) -> Sequence[str]:
                return () if not self.match_obj else self.match_obj.groups()

        m = Matcher()

        if m.match(RGB_PATTERN, str_):
            return cls(*m.groups)
        if m.match(RGB_PCT_PATTERN, str_):
            rgb = tuple(float(each) / 100 * 255 for each in m.groups)
            return cls(*rgb)
        if m.match(RGBA_PATTERN, str_):
            return cls(*m.groups)
        if m.match(RGBA_PCT_PATTERN, str_):
            rgba = tuple([float(each) / 100 * 255 for each in m.groups[:3]] + [m.groups[3]])
            return cls(*rgba)
        if m.match(HEX_PATTERN, str_):
            rgb = tuple(int(each, 16) for each in m.groups)
            return cls(*rgb)
        if m.match(HEX3_PATTERN, str_):
            rgb = tuple(int(each * 2, 16) for each in m.groups)
            return cls(*rgb)
        if m.match(HEX8_PATTERN, str_):
            r, g, b, a = (int(each, 16) for each in m.groups)
            return cls(r, g, b, _alpha_from_byte(a))
        if m.match(HEX4_PATTERN, str_):
            r, g, b, a = (int(each * 2, 16) for each in m.groups)
            return cls(r, g, b, _alpha_from_byte(a))
        if m.match(OKLAB_PATTERN, str_):
            return cls._from_oklab(*m.groups)
        if m.match(OKLCH_PATTERN, str_):
            return cls._from_oklch(*m.groups)
        if m.match(LAB_PATTERN, str_):
            return cls._from_lab(*m.groups)
        if m.match(LCH_PATTERN, str_):
            return cls._from_lch(*m.groups)
        if m.match(COLOR_FUNCTION_PATTERN, str_):
            return cls._from_color_function(*m.groups)
        if m.match(HSL_PATTERN, str_) or m.match(HSLA_PATTERN, str_):
            return cls._from_hsl(*m.groups)
        if str_.upper() in Colors:
            return Colors[str_.upper()]
        raise ValueError(f"Could not convert {str_} into color")

    @classmethod
    def _from_oklab(cls, lightness: str, a: str, b: str, alpha: str | None = None) -> Color:
        return cls._from_oklab_values(_css_number(lightness), _css_number(a, 0.4), _css_number(b, 0.4), alpha)

    @classmethod
    def _from_oklch(cls, lightness: str, chroma: str, hue: str, alpha: str | None = None) -> Color:
        # CSS Color 4 clamps negative chroma to zero at parse time.
        c = max(_css_number(chroma, 0.4), 0.0)
        h = math.radians(_css_hue(hue))
        return cls._from_oklab_values(_css_number(lightness), c * math.cos(h), c * math.sin(h), alpha)

    @classmethod
    def _from_oklab_values(cls, lightness: float, a: float, b: float, alpha: str | None) -> Color:
        # CSS Color 4 clamps Oklab lightness to [0, 1] at parse time.
        return cls._from_converted(_oklab_to_srgb, (min(max(lightness, 0.0), 1.0), a, b), alpha)

    @classmethod
    def _from_lab(cls, lightness: str, a: str, b: str, alpha: str | None = None) -> Color:
        return cls._from_lab_values(_css_number(lightness, 100.0), _css_number(a, 125.0), _css_number(b, 125.0), alpha)

    @classmethod
    def _from_lch(cls, lightness: str, chroma: str, hue: str, alpha: str | None = None) -> Color:
        # CSS Color 4 clamps negative chroma to zero at parse time.
        c = max(_css_number(chroma, 150.0), 0.0)
        h = math.radians(_css_hue(hue))
        return cls._from_lab_values(_css_number(lightness, 100.0), c * math.cos(h), c * math.sin(h), alpha)

    @classmethod
    def _from_lab_values(cls, lightness: float, a: float, b: float, alpha: str | None) -> Color:
        # CSS Color 4 clamps CIE Lab lightness to [0, 100] at parse time, and colours at those endpoints
        # display as black and white whatever their other components.
        lightness = min(max(lightness, 0.0), 100.0)
        if lightness in (0.0, 100.0):
            a = b = 0.0
        return cls._from_converted(_lab_to_srgb, (lightness, a, b), alpha)

    @classmethod
    def _from_color_function(cls, space: str, c1: str, c2: str, c3: str, alpha: str | None = None) -> Color:
        values = (_css_number(c1), _css_number(c2), _css_number(c3))
        return cls._from_converted(_PREDEFINED_SPACE_TO_SRGB[space.lower()], values, alpha)

    @classmethod
    def _from_converted(
        cls,
        to_srgb: Callable[[float, float, float], tuple[float, float, float]],
        values: tuple[float, float, float],
        alpha: str | None,
    ) -> Color:
        """Build a colour from the sRGB values that to_srgb returns, clipping them to the sRGB gamut."""
        try:
            srgb = to_srgb(*values)
        except OverflowError as e:
            raise ValueError(f"Could not convert {values} into color") from e
        if not all(math.isfinite(v) for v in srgb):
            raise ValueError(f"Could not convert {values} into color")
        red, green, blue = (round(min(max(v, 0.0), 1.0) * 255) for v in srgb)
        opacity = 1.0 if alpha is None else min(max(_css_number(alpha), 0.0), 1.0)
        return cls(red, green, blue, opacity)

    @classmethod
    def _from_hsl(cls, h: ParseableFloat, s: ParseableFloat, light: ParseableFloat, a: ParseableFloat = 1) -> Color:
        h = float(h) / 360
        s = float(s) / 100
        _l = float(light) / 100

        if s == 0:
            r = _l
            g = r
            b = r
        else:
            luminocity2 = _l * (1 + s) if _l < 0.5 else _l + s - _l * s
            luminocity1 = 2 * _l - luminocity2

            def hue_to_rgb(lum1: float, lum2: float, hue: float) -> float:
                if hue < 0.0:
                    hue += 1
                if hue > 1.0:
                    hue -= 1

                if hue < 1.0 / 6.0:
                    return lum1 + (lum2 - lum1) * 6.0 * hue
                if hue < 1.0 / 2.0:
                    return lum2
                if hue < 2.0 / 3.0:
                    return lum1 + (lum2 - lum1) * ((2.0 / 3.0) - hue) * 6.0
                return lum1

            r = hue_to_rgb(luminocity1, luminocity2, h + 1.0 / 3.0)
            g = hue_to_rgb(luminocity1, luminocity2, h)
            b = hue_to_rgb(luminocity1, luminocity2, h - 1.0 / 3.0)

        return cls(round(r * 255), round(g * 255), round(b * 255), a)

    def __init__(self, red: ParseableInt, green: ParseableInt, blue: ParseableInt, alpha: ParseableFloat = 1) -> None:
        self.red = int(red)
        self.green = int(green)
        self.blue = int(blue)
        self.alpha = "1" if float(alpha) == 1 else str(float(alpha) or 0)

    @property
    def rgb(self) -> str:
        return f"rgb({self.red}, {self.green}, {self.blue})"

    @property
    def rgba(self) -> str:
        return f"rgba({self.red}, {self.green}, {self.blue}, {self.alpha})"

    @property
    def hex(self) -> str:
        return f"#{self.red:02x}{self.green:02x}{self.blue:02x}"

    def __eq__(self, other: object) -> bool:
        if isinstance(other, Color):
            return self.rgba == other.rgba
        return NotImplemented

    def __ne__(self, other: Any) -> bool:
        result = self.__eq__(other)
        if result is NotImplemented:
            return result
        return not result

    def __hash__(self) -> int:
        return hash((self.red, self.green, self.blue, self.alpha))

    def __repr__(self) -> str:
        return f"Color(red={self.red}, green={self.green}, blue={self.blue}, alpha={self.alpha})"

    def __str__(self) -> str:
        return f"Color: {self.rgba}"


def _alpha_from_byte(value: int) -> float:
    """Convert an 8-bit alpha to the shortest decimal that maps back to it, as browsers do.

    Integer arithmetic keeps the CSS round-half-up exact (0x4c gives 0.298, not 0.3).
    """
    two_digits = (value * 200 + 255) // 510
    if (two_digits * 510 + 100) // 200 == value:
        return two_digits / 100
    return ((value * 2000 + 255) // 510) / 1000


def _css_number(value: str, percent_reference: float = 1.0) -> float:
    """Parse a CSS number, percentage or "none"; a percentage is relative to percent_reference."""
    value = value.lower()
    if value == "none":
        return 0.0
    number = float(value[:-1]) / 100 * percent_reference if value.endswith("%") else float(value)
    if not math.isfinite(number):
        raise ValueError(f"Could not convert {value} into a finite number")
    return number


# Each unit's size of one revolution and its size in degrees.
# "grad" is listed before "rad" so that "100grad" is not read as "100g" radians.
_ANGLE_UNITS = {"deg": (360.0, 1.0), "grad": (400.0, 0.9), "rad": (2 * math.pi, 180 / math.pi), "turn": (1.0, 360.0)}


def _css_hue(value: str) -> float:
    """Parse a CSS hue (a number of degrees, an angle or "none") and return degrees in [0, 360).

    The hue is reduced to one revolution in its own unit first, so very large angles keep their direction.
    """
    value = value.lower()
    for unit, (revolution, degrees) in _ANGLE_UNITS.items():
        if value.endswith(unit):
            return _css_number(value[: -len(unit)]) % revolution * degrees
    return _css_number(value) % 360.0


def _oklab_to_linear_srgb(lightness: float, a: float, b: float) -> tuple[float, float, float]:
    """Convert Oklab to linear sRGB, using the matrices from the CSS Color 4 specification."""
    long_ = (lightness + 0.3963377774 * a + 0.2158037573 * b) ** 3
    medium = (lightness - 0.1055613458 * a - 0.0638541728 * b) ** 3
    short = (lightness - 0.0894841775 * a - 1.2914855480 * b) ** 3
    return (
        4.0767416621 * long_ - 3.3077115913 * medium + 0.2309699292 * short,
        -1.2684380046 * long_ + 2.6097574011 * medium - 0.3413193965 * short,
        -0.0041960863 * long_ - 0.7034186147 * medium + 1.7076147010 * short,
    )


def _linear_to_srgb(value: float) -> float:
    """Apply the sRGB transfer function to a linear-light value."""
    sign = -1.0 if value < 0 else 1.0
    value = abs(value)
    return sign * (12.92 * value if value <= 0.0031308 else 1.055 * value ** (1 / 2.4) - 0.055)


def _srgb_to_linear(value: float) -> float:
    """Undo the sRGB transfer function, which display-p3 shares."""
    sign = -1.0 if value < 0 else 1.0
    value = abs(value)
    return sign * (value / 12.92 if value <= 0.04045 else ((value + 0.055) / 1.055) ** 2.4)


Vector = tuple[float, float, float]
Matrix = tuple[Vector, Vector, Vector]

# Conversion matrices from the CSS Color 4 specification's sample code.
_XYZ_D65_TO_LINEAR_SRGB: Matrix = (
    (3.2409699419045226, -1.537383177570094, -0.4986107602930034),
    (-0.9692436362808796, 1.8759675015077202, 0.04155505740717559),
    (0.05563007969699366, -0.20397695888897652, 1.0569715142428786),
)
_XYZ_D50_TO_XYZ_D65: Matrix = (
    (0.955473421488075, -0.02309845494876471, 0.06325924320057072),
    (-0.0283697093338637, 1.0099953980813041, 0.021041441191917323),
    (0.012314014864481998, -0.020507649298898964, 1.330365926242124),
)
_LINEAR_P3_TO_XYZ_D65: Matrix = (
    (0.4865709486482162, 0.26566769316909306, 0.1982172852343625),
    (0.2289745640697488, 0.6917385218365064, 0.079286914093745),
    (0.0, 0.04511338185890264, 1.043944368900976),
)
_D50_WHITE: Vector = (0.3457 / 0.3585, 1.0, (1.0 - 0.3457 - 0.3585) / 0.3585)


def _multiply(matrix: Matrix, vector: Vector) -> Vector:
    row1, row2, row3 = matrix
    return (
        row1[0] * vector[0] + row1[1] * vector[1] + row1[2] * vector[2],
        row2[0] * vector[0] + row2[1] * vector[1] + row2[2] * vector[2],
        row3[0] * vector[0] + row3[1] * vector[1] + row3[2] * vector[2],
    )


def _encode_srgb(linear: Vector) -> Vector:
    return _linear_to_srgb(linear[0]), _linear_to_srgb(linear[1]), _linear_to_srgb(linear[2])


def _oklab_to_srgb(lightness: float, a: float, b: float) -> Vector:
    return _encode_srgb(_oklab_to_linear_srgb(lightness, a, b))


def _lab_to_srgb(lightness: float, a: float, b: float) -> Vector:
    """Convert CIE Lab (D50 white) to sRGB, following the CSS Color 4 sample code."""
    kappa = 24389 / 27
    epsilon = 216 / 24389
    fy = (lightness + 16) / 116
    fx = a / 500 + fy
    fz = fy - b / 200
    x = fx**3 if fx**3 > epsilon else (116 * fx - 16) / kappa
    y = fy**3 if lightness > kappa * epsilon else lightness / kappa
    z = fz**3 if fz**3 > epsilon else (116 * fz - 16) / kappa
    xyz_d50 = (x * _D50_WHITE[0], y * _D50_WHITE[1], z * _D50_WHITE[2])
    return _encode_srgb(_multiply(_XYZ_D65_TO_LINEAR_SRGB, _multiply(_XYZ_D50_TO_XYZ_D65, xyz_d50)))


def _srgb_to_srgb(red: float, green: float, blue: float) -> Vector:
    return red, green, blue


def _linear_srgb_to_srgb(red: float, green: float, blue: float) -> Vector:
    return _encode_srgb((red, green, blue))


def _display_p3_to_srgb(red: float, green: float, blue: float) -> Vector:
    linear_p3 = (_srgb_to_linear(red), _srgb_to_linear(green), _srgb_to_linear(blue))
    return _encode_srgb(_multiply(_XYZ_D65_TO_LINEAR_SRGB, _multiply(_LINEAR_P3_TO_XYZ_D65, linear_p3)))


_PREDEFINED_SPACE_TO_SRGB: dict[str, Callable[[float, float, float], Vector]] = {
    "srgb": _srgb_to_srgb,
    "srgb-linear": _linear_srgb_to_srgb,
    "display-p3": _display_p3_to_srgb,
}


# Basic, extended and transparent colour keywords as defined by the W3C HTML4 spec
# See http://www.w3.org/TR/css3-color/#html4
Colors = {
    "TRANSPARENT": Color(0, 0, 0, 0),
    "ALICEBLUE": Color(240, 248, 255),
    "ANTIQUEWHITE": Color(250, 235, 215),
    "AQUA": Color(0, 255, 255),
    "AQUAMARINE": Color(127, 255, 212),
    "AZURE": Color(240, 255, 255),
    "BEIGE": Color(245, 245, 220),
    "BISQUE": Color(255, 228, 196),
    "BLACK": Color(0, 0, 0),
    "BLANCHEDALMOND": Color(255, 235, 205),
    "BLUE": Color(0, 0, 255),
    "BLUEVIOLET": Color(138, 43, 226),
    "BROWN": Color(165, 42, 42),
    "BURLYWOOD": Color(222, 184, 135),
    "CADETBLUE": Color(95, 158, 160),
    "CHARTREUSE": Color(127, 255, 0),
    "CHOCOLATE": Color(210, 105, 30),
    "CORAL": Color(255, 127, 80),
    "CORNFLOWERBLUE": Color(100, 149, 237),
    "CORNSILK": Color(255, 248, 220),
    "CRIMSON": Color(220, 20, 60),
    "CYAN": Color(0, 255, 255),
    "DARKBLUE": Color(0, 0, 139),
    "DARKCYAN": Color(0, 139, 139),
    "DARKGOLDENROD": Color(184, 134, 11),
    "DARKGRAY": Color(169, 169, 169),
    "DARKGREEN": Color(0, 100, 0),
    "DARKGREY": Color(169, 169, 169),
    "DARKKHAKI": Color(189, 183, 107),
    "DARKMAGENTA": Color(139, 0, 139),
    "DARKOLIVEGREEN": Color(85, 107, 47),
    "DARKORANGE": Color(255, 140, 0),
    "DARKORCHID": Color(153, 50, 204),
    "DARKRED": Color(139, 0, 0),
    "DARKSALMON": Color(233, 150, 122),
    "DARKSEAGREEN": Color(143, 188, 143),
    "DARKSLATEBLUE": Color(72, 61, 139),
    "DARKSLATEGRAY": Color(47, 79, 79),
    "DARKSLATEGREY": Color(47, 79, 79),
    "DARKTURQUOISE": Color(0, 206, 209),
    "DARKVIOLET": Color(148, 0, 211),
    "DEEPPINK": Color(255, 20, 147),
    "DEEPSKYBLUE": Color(0, 191, 255),
    "DIMGRAY": Color(105, 105, 105),
    "DIMGREY": Color(105, 105, 105),
    "DODGERBLUE": Color(30, 144, 255),
    "FIREBRICK": Color(178, 34, 34),
    "FLORALWHITE": Color(255, 250, 240),
    "FORESTGREEN": Color(34, 139, 34),
    "FUCHSIA": Color(255, 0, 255),
    "GAINSBORO": Color(220, 220, 220),
    "GHOSTWHITE": Color(248, 248, 255),
    "GOLD": Color(255, 215, 0),
    "GOLDENROD": Color(218, 165, 32),
    "GRAY": Color(128, 128, 128),
    "GREY": Color(128, 128, 128),
    "GREEN": Color(0, 128, 0),
    "GREENYELLOW": Color(173, 255, 47),
    "HONEYDEW": Color(240, 255, 240),
    "HOTPINK": Color(255, 105, 180),
    "INDIANRED": Color(205, 92, 92),
    "INDIGO": Color(75, 0, 130),
    "IVORY": Color(255, 255, 240),
    "KHAKI": Color(240, 230, 140),
    "LAVENDER": Color(230, 230, 250),
    "LAVENDERBLUSH": Color(255, 240, 245),
    "LAWNGREEN": Color(124, 252, 0),
    "LEMONCHIFFON": Color(255, 250, 205),
    "LIGHTBLUE": Color(173, 216, 230),
    "LIGHTCORAL": Color(240, 128, 128),
    "LIGHTCYAN": Color(224, 255, 255),
    "LIGHTGOLDENRODYELLOW": Color(250, 250, 210),
    "LIGHTGRAY": Color(211, 211, 211),
    "LIGHTGREEN": Color(144, 238, 144),
    "LIGHTGREY": Color(211, 211, 211),
    "LIGHTPINK": Color(255, 182, 193),
    "LIGHTSALMON": Color(255, 160, 122),
    "LIGHTSEAGREEN": Color(32, 178, 170),
    "LIGHTSKYBLUE": Color(135, 206, 250),
    "LIGHTSLATEGRAY": Color(119, 136, 153),
    "LIGHTSLATEGREY": Color(119, 136, 153),
    "LIGHTSTEELBLUE": Color(176, 196, 222),
    "LIGHTYELLOW": Color(255, 255, 224),
    "LIME": Color(0, 255, 0),
    "LIMEGREEN": Color(50, 205, 50),
    "LINEN": Color(250, 240, 230),
    "MAGENTA": Color(255, 0, 255),
    "MAROON": Color(128, 0, 0),
    "MEDIUMAQUAMARINE": Color(102, 205, 170),
    "MEDIUMBLUE": Color(0, 0, 205),
    "MEDIUMORCHID": Color(186, 85, 211),
    "MEDIUMPURPLE": Color(147, 112, 219),
    "MEDIUMSEAGREEN": Color(60, 179, 113),
    "MEDIUMSLATEBLUE": Color(123, 104, 238),
    "MEDIUMSPRINGGREEN": Color(0, 250, 154),
    "MEDIUMTURQUOISE": Color(72, 209, 204),
    "MEDIUMVIOLETRED": Color(199, 21, 133),
    "MIDNIGHTBLUE": Color(25, 25, 112),
    "MINTCREAM": Color(245, 255, 250),
    "MISTYROSE": Color(255, 228, 225),
    "MOCCASIN": Color(255, 228, 181),
    "NAVAJOWHITE": Color(255, 222, 173),
    "NAVY": Color(0, 0, 128),
    "OLDLACE": Color(253, 245, 230),
    "OLIVE": Color(128, 128, 0),
    "OLIVEDRAB": Color(107, 142, 35),
    "ORANGE": Color(255, 165, 0),
    "ORANGERED": Color(255, 69, 0),
    "ORCHID": Color(218, 112, 214),
    "PALEGOLDENROD": Color(238, 232, 170),
    "PALEGREEN": Color(152, 251, 152),
    "PALETURQUOISE": Color(175, 238, 238),
    "PALEVIOLETRED": Color(219, 112, 147),
    "PAPAYAWHIP": Color(255, 239, 213),
    "PEACHPUFF": Color(255, 218, 185),
    "PERU": Color(205, 133, 63),
    "PINK": Color(255, 192, 203),
    "PLUM": Color(221, 160, 221),
    "POWDERBLUE": Color(176, 224, 230),
    "PURPLE": Color(128, 0, 128),
    "REBECCAPURPLE": Color(102, 51, 153),
    "RED": Color(255, 0, 0),
    "ROSYBROWN": Color(188, 143, 143),
    "ROYALBLUE": Color(65, 105, 225),
    "SADDLEBROWN": Color(139, 69, 19),
    "SALMON": Color(250, 128, 114),
    "SANDYBROWN": Color(244, 164, 96),
    "SEAGREEN": Color(46, 139, 87),
    "SEASHELL": Color(255, 245, 238),
    "SIENNA": Color(160, 82, 45),
    "SILVER": Color(192, 192, 192),
    "SKYBLUE": Color(135, 206, 235),
    "SLATEBLUE": Color(106, 90, 205),
    "SLATEGRAY": Color(112, 128, 144),
    "SLATEGREY": Color(112, 128, 144),
    "SNOW": Color(255, 250, 250),
    "SPRINGGREEN": Color(0, 255, 127),
    "STEELBLUE": Color(70, 130, 180),
    "TAN": Color(210, 180, 140),
    "TEAL": Color(0, 128, 128),
    "THISTLE": Color(216, 191, 216),
    "TOMATO": Color(255, 99, 71),
    "TURQUOISE": Color(64, 224, 208),
    "VIOLET": Color(238, 130, 238),
    "WHEAT": Color(245, 222, 179),
    "WHITE": Color(255, 255, 255),
    "WHITESMOKE": Color(245, 245, 245),
    "YELLOW": Color(255, 255, 0),
    "YELLOWGREEN": Color(154, 205, 50),
}
