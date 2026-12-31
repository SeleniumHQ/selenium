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

"""Integration tests for the native element-actionability layer.

Complements the DOM-mutation quiescence oracle (``dom_quiescence_tests.py``)
with an element-level layer: is *this element* visible, enabled, editable,
in view, unobstructed, and not moving. Built natively in
``window.__quiescence`` rather than vendoring a third-party library (see
``.local/plans/acquiescence-gap-analysis.md``).
"""

import contextlib

import pytest

from selenium.webdriver.common.by import By
from selenium.webdriver.support.ui import WebDriverWait


# Navigation installs the preload only for sessions that opted in.
pytestmark = pytest.mark.interaction_readiness


def _navigate(driver, pages, name):
    """Navigate to a served page via BiDi, which registers the preload (opted in by ``pytestmark``)."""
    driver.browsing_context.navigate(
        context=driver.current_window_handle,
        url=pages.url(name),
        wait="complete",
    )


def _element_state(driver, element):
    return driver.execute_script("return window.__quiescence.elementState(arguments[0]);", element)


# ---------------------------------------------------------------------------
# Slice A: element state inspector
# ---------------------------------------------------------------------------


def test_display_none_element_is_not_visible(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="display:none">x</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_visibility_hidden_element_is_not_visible(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="visibility:hidden">x</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_zero_size_element_is_not_visible(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="width:0;height:0;overflow:hidden">x</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_opacity_zero_element_is_not_visible(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="opacity:0">x</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_ordinary_element_is_visible_enabled(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">go</button>';")

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is True
    assert state["enabled"] is True


def test_disabled_button_is_not_enabled(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\" disabled>go</button>';")

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["enabled"] is False


def test_button_in_disabled_fieldset_is_not_enabled(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<fieldset disabled><button id=\"t\">go</button></fieldset>';")

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["enabled"] is False


def test_readonly_input_is_not_editable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<input id="t" readonly value="x">\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["editable"] is False


def test_plain_input_is_editable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<input id=\"t\">';")

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["editable"] is True


def test_contenteditable_div_is_editable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" contenteditable="true">x</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["editable"] is True


def test_aria_readonly_div_is_not_editable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        'document.body.innerHTML = \'<div id="t" contenteditable="true" aria-readonly="true">x</div>\';'
    )

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["editable"] is False


def test_indeterminate_checkbox_is_reported(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        'document.body.innerHTML = \'<input id="t" type="checkbox">\';'
        "document.getElementById('t').indeterminate = true;"
    )

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["indeterminate"] is True
    assert state["checked"] is False


def test_checked_checkbox_is_reported(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<input id="t" type="checkbox" checked>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["checked"] is True


def test_element_scrolled_out_of_ancestor_is_not_in_viewport(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="scroller" style="width:100px;height:100px;overflow:auto;position:relative">'
        '<div id="t" style="position:relative;top:500px;width:20px;height:20px">x</div></div>\';'
    )

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["inViewport"] is False
    assert state["visibleRect"] is None


def test_element_in_view_reports_visible_rect(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="width:20px;height:20px">x</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["inViewport"] is True
    assert state["visibleRect"]["width"] > 0
    assert state["visibleRect"]["height"] > 0


# ---------------------------------------------------------------------------
# Slice B: `stable` (rect-motion) detection
# ---------------------------------------------------------------------------


def _is_stable(driver, element):
    return driver.execute_async_script(
        "const done = arguments[arguments.length - 1];window.__quiescence.isStable(arguments[0]).then(done);",
        element,
    )


def test_stationary_element_is_stable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="width:20px;height:20px">x</div>\';')

    assert _is_stable(driver, driver.find_element(By.ID, "t")) is True


def test_transitioning_element_is_not_stable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="width:20px;height:20px;transition:transform 1200ms linear">x</div>\';'
        "document.getElementById('t').getBoundingClientRect();"
        "document.getElementById('t').style.transform = 'translateX(300px)';"
    )

    assert _is_stable(driver, driver.find_element(By.ID, "t")) is False


def test_element_becomes_stable_after_transition_ends(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="width:20px;height:20px;transition:transform 200ms linear">x</div>\';'
        "document.getElementById('t').getBoundingClientRect();"
        "document.getElementById('t').style.transform = 'translateX(60px)';"
    )

    WebDriverWait(driver, 3).until(lambda d: _is_stable(d, d.find_element(By.ID, "t")) or False)


# ---------------------------------------------------------------------------
# Slice C: interaction point + obstruction (hit-testing)
# ---------------------------------------------------------------------------


def _interaction_point(driver, element):
    return driver.execute_script("return window.__quiescence.interactionPoint(arguments[0]);", element)


def test_unobstructed_element_reports_point_with_no_reason(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">go</button>';")

    result = _interaction_point(driver, driver.find_element(By.ID, "t"))

    assert result["reason"] is None
    assert result["obstructedBy"] is None
    assert result["point"]["x"] > 0
    assert result["point"]["y"] > 0


def test_element_under_overlay_is_obstructed(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="position:absolute;top:50px;left:50px;width:100px;height:30px">target</div>'
        '<div id="overlay" style="position:absolute;top:50px;left:50px;width:100px;'
        "height:30px;z-index:5\">covering</div>';"
    )

    result = _interaction_point(driver, driver.find_element(By.ID, "t"))

    assert result["reason"] == "obstructed"
    assert result["obstructedBy"] == "div#overlay"


def test_offscreen_element_reports_notinview(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="position:fixed;top:-9999px;left:-9999px;width:20px;height:20px">x</div>\';'
    )

    result = _interaction_point(driver, driver.find_element(By.ID, "t"))

    assert result["reason"] == "notinview"
    assert result["point"] is None


def test_shadow_element_obstructed_by_light_dom_overlay(driver, pages):
    _navigate(driver, pages, "blank.html")
    inner = driver.execute_script(
        "const host = document.createElement('div');"
        "host.style.cssText = 'position:absolute;top:100px;left:100px;width:50px;height:50px';"
        "document.body.appendChild(host);"
        "const sr = host.attachShadow({mode: 'open'});"
        "const inner = document.createElement('div');"
        "inner.style.cssText = 'width:50px;height:50px;background:green';"
        "sr.appendChild(inner);"
        "const overlay = document.createElement('div'); overlay.id = 'overlay';"
        "overlay.style.cssText = "
        "'position:absolute;top:100px;left:100px;width:50px;height:50px;z-index:5';"
        "document.body.appendChild(overlay);"
        "return inner;"
    )

    result = _interaction_point(driver, inner)

    assert result["reason"] == "obstructed"
    assert result["obstructedBy"] == "div#overlay"


def test_open_shadow_element_reports_no_false_obstruction(driver, pages):
    _navigate(driver, pages, "blank.html")
    inner = driver.execute_script(
        "const host = document.createElement('div');"
        "host.style.cssText = 'position:absolute;top:200px;left:100px;width:50px;height:50px';"
        "document.body.appendChild(host);"
        "const sr = host.attachShadow({mode: 'open'});"
        "const inner = document.createElement('div');"
        "inner.style.cssText = 'width:50px;height:50px;background:green';"
        "sr.appendChild(inner);"
        "return inner;"
    )

    result = _interaction_point(driver, inner)

    assert result["reason"] is None
    assert result["obstructedBy"] is None


# ---------------------------------------------------------------------------
# Slice D: waitForInteractionReady(el, opts)
# ---------------------------------------------------------------------------


def _wait_for_interaction_ready(
    driver, element, interaction="click", timeout_ms=3000, auto_scroll=True, require_stable=True
):
    return driver.execute_async_script(
        "const done = arguments[arguments.length - 1];"
        "window.__quiescence.waitForInteractionReady(arguments[0], {"
        "  interaction: arguments[1], timeoutMs: arguments[2], autoScroll: arguments[3],"
        "  requireStable: arguments[4]"
        "}).then(done);",
        element,
        interaction,
        timeout_ms,
        auto_scroll,
        require_stable,
    )


def test_ready_element_resolves_immediately(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">go</button>';")

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=1000)

    assert result["ready"] is True
    assert result["interactionPoint"]["x"] > 0


def test_scrolled_off_element_becomes_ready_after_autoscroll(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="scroller" style="width:100px;height:100px;overflow:auto;position:relative">'
        '<div id="t" style="position:relative;top:500px;width:20px;height:20px">x</div></div>\';'
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=3000)

    assert result["ready"] is True


def test_element_displaced_after_autoscroll_is_scrolled_back_into_view(driver, pages):
    """Scrolling into view once is not enough if the page moves it again.

    A layout that restores its own scroll position (sticky headers, virtual
    lists, scroll-jacking widgets) puts the element back out of view after the
    first scroll, and a one-shot scroll then waits out the whole budget on an
    element it could have reached.
    """
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.style.height = '3000px';"
        "const d = document.createElement('button');"
        "d.id = 't'; d.textContent = 'go';"
        "d.style.cssText = 'position:absolute;top:2500px;left:20px';"
        "document.body.appendChild(d);"
        "let bounced = false;"
        "window.addEventListener('scroll', () => {"
        "  if (!bounced) { bounced = true; window.scrollTo(0, 0); }"
        "});"
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=3000)

    assert result["ready"] is True


def test_obstructed_element_times_out_with_reason(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="position:absolute;top:50px;left:50px;width:100px;height:30px">target</div>'
        '<div id="overlay" style="position:absolute;top:50px;left:50px;width:100px;'
        "height:30px;z-index:5\">covering</div>';"
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=800)

    assert result["ready"] is False
    assert "obstructed" in result["reason"]


def test_disabled_element_never_becomes_ready(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\" disabled>go</button>';")

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=500)

    assert result["ready"] is False
    assert "enabled" in result["reason"]


# ---------------------------------------------------------------------------
# Slice E: driver.wait_until_actionable()
# ---------------------------------------------------------------------------


def test_wait_until_actionable_returns_ready_for_ordinary_button(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">go</button>';")

    result = driver.wait_until_actionable(driver.find_element(By.ID, "t"), timeout=2)

    assert result["ready"] is True


def test_wait_until_actionable_waits_for_element_reveal(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        'document.body.innerHTML = \'<button id="t" style="display:none">go</button>\';'
        # Long enough to outlast the round-trip overhead of wait_until_actionable's
        # own setup commands (preload check, script-timeout read/adjust) before its
        # async script even starts polling.
        "setTimeout(() => { document.getElementById('t').style.display = 'inline-block'; }, 1500);"
    )
    button = driver.find_element(By.ID, "t")

    result = driver.wait_until_actionable(button, timeout=5)

    assert result["ready"] is True
    assert result["elapsedMs"] >= 800


def test_wait_until_actionable_reports_obstruction_reason(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="position:absolute;top:50px;left:50px;width:100px;height:30px">target</div>'
        '<div id="overlay" style="position:absolute;top:50px;left:50px;width:100px;'
        "height:30px;z-index:5\">covering</div>';"
    )

    result = driver.wait_until_actionable(driver.find_element(By.ID, "t"), timeout=1)

    assert result["ready"] is False
    assert "obstructed" in result["reason"]


def test_wait_until_actionable_scrolls_element_into_view(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="scroller" style="width:100px;height:100px;overflow:auto;position:relative">'
        '<div id="t" style="position:relative;top:500px;width:20px;height:20px">x</div></div>\';'
    )

    result = driver.wait_until_actionable(driver.find_element(By.ID, "t"), timeout=3)

    assert result["ready"] is True


def test_wait_until_actionable_disabled_element_times_out(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\" disabled>go</button>';")

    result = driver.wait_until_actionable(driver.find_element(By.ID, "t"), timeout=0.5)

    assert result["ready"] is False


# ---------------------------------------------------------------------------
# Coverage parity with acquiescence: aria-disabled, fieldset/legend exception,
# and interaction types that don't require "enabled" (drop/screenshot).
# ---------------------------------------------------------------------------


def test_aria_disabled_element_is_not_enabled(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" role="button" aria-disabled="true">go</div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["enabled"] is False


def test_legend_child_of_disabled_fieldset_stays_enabled(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        'document.body.innerHTML = \'<fieldset disabled><legend><input id="t" type="checkbox"></legend></fieldset>\';'
    )

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["enabled"] is True


def test_drop_interaction_does_not_require_enabled(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\" disabled>go</button>';")

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), interaction="drop", timeout_ms=800)

    assert result["ready"] is True


# ---------------------------------------------------------------------------
# Additional coverage parity with acquiescence: edge cases for behavior we
# already implement but had not exercised.
# ---------------------------------------------------------------------------


def test_ancestor_opacity_zero_hides_descendant(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div style="opacity:0"><span id="t">x</span></div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_ancestor_display_none_hides_descendant(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div style="display:none"><span id="t">x</span></div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_descendant_visibility_visible_overrides_ancestor_hidden(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div style="visibility:hidden"><span id="t" style="visibility:visible">x</span></div>\';'
    )

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is True


def test_details_closed_hides_non_summary_children(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<details><summary>s</summary><p id=\"t\">hidden</p></details>';")

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False


def test_details_open_shows_children(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = '<details open><summary>s</summary><p id=\"t\">shown</p></details>';"
    )

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is True


def test_unchecked_checkbox_reports_false(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<input id="t" type="checkbox">\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["checked"] is False


def test_checked_radio_is_reported(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<input id="t" type="radio" name="g" checked>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["checked"] is True


def test_pointer_events_none_overlay_does_not_obstruct(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="position:absolute;top:50px;left:50px;width:100px;height:30px">target</div>'
        '<div id="overlay" style="position:absolute;top:50px;left:50px;width:100px;'
        "height:30px;z-index:5;pointer-events:none\">covering</div>';"
    )

    result = _interaction_point(driver, driver.find_element(By.ID, "t"))

    assert result["reason"] is None
    assert result["obstructedBy"] is None


def test_element_far_down_page_reports_notinview(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<button id="t" style="position:absolute;top:10000px;width:100px;height:40px">go</button>\';'
    )

    result = _interaction_point(driver, driver.find_element(By.ID, "t"))

    assert result["reason"] == "notinview"


def test_element_far_down_page_becomes_ready_after_window_scroll(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.style.height = '12000px';"
        "document.body.innerHTML = "
        '\'<button id="t" style="position:absolute;top:10000px;width:100px;height:40px">go</button>\';'
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=3000)

    assert result["ready"] is True


def test_nested_shadow_dom_hit_test_pierces_two_levels(driver, pages):
    _navigate(driver, pages, "blank.html")
    inner = driver.execute_script(
        "const outerHost = document.createElement('div');"
        "outerHost.style.cssText = 'position:absolute;top:150px;left:150px;width:80px;height:80px';"
        "document.body.appendChild(outerHost);"
        "const outerShadow = outerHost.attachShadow({mode: 'open'});"
        "const innerHost = document.createElement('div');"
        "innerHost.style.cssText = 'width:80px;height:80px';"
        "outerShadow.appendChild(innerHost);"
        "const innerShadow = innerHost.attachShadow({mode: 'open'});"
        "const target = document.createElement('div');"
        "target.style.cssText = 'width:80px;height:80px;background:green';"
        "innerShadow.appendChild(target);"
        "return target;"
    )

    result = _interaction_point(driver, inner)

    assert result["reason"] is None
    assert result["obstructedBy"] is None


def test_obstruction_removed_later_becomes_ready(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="t" style="position:absolute;top:50px;left:50px;width:100px;height:30px">target</div>'
        '<div id="overlay" style="position:absolute;top:50px;left:50px;width:100px;'
        "height:30px;z-index:5\">covering</div>';"
        "setTimeout(() => document.getElementById('overlay').remove(), 300);"
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=3000)

    assert result["ready"] is True


def test_element_becomes_ready_after_being_enabled_later(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = '<button id=\"t\" disabled>go</button>';"
        "setTimeout(() => { document.getElementById('t').disabled = false; }, 300);"
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=3000)

    assert result["ready"] is True


def test_click_interaction_does_not_require_editable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<input id="t" readonly value="x">\';')

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), interaction="click", timeout_ms=800)

    assert result["ready"] is True


# ---------------------------------------------------------------------------
# Motion: the stability check must terminate. Sub-pixel drift is not motion,
# and a provably endless animation is a question with no answer -- a wait that
# cannot halt turns a passing test into a timeout, which is a worse failure
# than acting a frame early.
# ---------------------------------------------------------------------------


def _add_element(driver, css_text, extra=""):
    driver.execute_script(
        "const d = document.createElement('div');"
        "d.id = 't'; d.textContent = 'x'; d.style.cssText = arguments[0];"
        "document.body.appendChild(d);" + extra,
        css_text,
    )


def test_perpetually_moving_element_is_actionable(driver, pages):
    """A wait that provably cannot halt must not be waited on.

    An animation with infinite iterations moves the element forever, so
    requiring a stationary rect turns every interaction into a timeout.
    """
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "const s = document.createElement('style');"
        "s.textContent = '@keyframes drift { from { transform: translateX(0px) }"
        " to { transform: translateX(200px) } }';"
        "document.head.appendChild(s);"
    )
    _add_element(driver, "width:40px;height:20px;animation: drift 900ms linear infinite")

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=1500)

    assert result["ready"] is True
    assert result["perpetualMotion"] is not None


def test_sub_pixel_drift_does_not_prevent_actionability(driver, pages):
    """Motion below a pixel is not motion anyone can mis-click on."""
    _navigate(driver, pages, "blank.html")
    _add_element(
        driver,
        "width:40px;height:20px;position:absolute;top:20px;left:20px",
        "let x = 0;"
        "(function step() { x += 0.1; d.style.transform = 'translateX(' + x + 'px)';"
        "  requestAnimationFrame(step); })();",
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=1500)

    assert result["ready"] is True
    assert result["perpetualMotion"] is None


def test_require_stable_false_skips_the_motion_check(driver, pages):
    _navigate(driver, pages, "blank.html")
    _add_element(
        driver,
        "width:40px;height:20px;position:absolute;top:20px;left:20px;transition:transform 5000ms linear",
        "d.getBoundingClientRect(); d.style.transform = 'translateX(400px)';",
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=1000, require_stable=False)

    assert result["ready"] is True


def test_finite_motion_still_delays_actionability(driver, pages):
    """Guard on the tolerance: real movement must still block."""
    _navigate(driver, pages, "blank.html")
    _add_element(
        driver,
        "width:40px;height:20px;position:absolute;top:20px;left:20px;transition:transform 600ms linear",
        "d.getBoundingClientRect(); d.style.transform = 'translateX(300px)';",
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=3000)

    assert result["ready"] is True
    assert result["elapsedMs"] >= 300


# ---------------------------------------------------------------------------
# ADR 17886 decision 12: the interaction path consults actionability only.
# Settledness is a separate signal, reachable on request but never on the
# path an interaction takes -- otherwise every click on an application that
# long-polls or animates continuously pays the settle timeout.
# ---------------------------------------------------------------------------


def _never_settles(driver):
    """Start a long-poll chain: one request is always in flight."""
    driver.execute_script("(function loop() { window.fetch('/slow?ms=200').then(loop); })();")


def test_wait_until_actionable_does_not_wait_for_a_page_that_never_settles(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">go</button>';")
    _never_settles(driver)

    result = driver.wait_until_actionable(driver.find_element(By.ID, "t"), timeout=5)

    assert result["ready"] is True
    assert result["elapsedMs"] < 2000


def test_wait_until_actionable_settled_opt_in_reports_a_page_that_never_settles(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">go</button>';")
    _never_settles(driver)

    result = driver.wait_until_actionable(driver.find_element(By.ID, "t"), timeout=2, settled=True)

    assert result["ready"] is False
    assert "settle" in result["reason"]


# ---------------------------------------------------------------------------
# Elements that generate no box, or a box with no area. There is no point to
# click on either, so failing fast beats waiting out the budget -- but an
# element *inside* a box-less wrapper is ordinary and must stay reachable.
# ---------------------------------------------------------------------------


def test_zero_area_element_is_not_visible(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="width:0;height:0"></div>\';')

    state = _element_state(driver, driver.find_element(By.ID, "t"))

    assert state["visible"] is False
    assert state["inViewport"] is False


def test_zero_area_element_is_not_actionable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="width:0;height:0"></div>\';')

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=500)

    assert result["ready"] is False
    assert "not visible" in result["reason"]


def test_display_contents_element_is_not_actionable(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<div id="t" style="display:contents"><span>x</span></div>\';')

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=500)

    assert result["ready"] is False
    assert "not visible" in result["reason"]


def test_element_inside_a_display_contents_wrapper_is_actionable(driver, pages):
    """A wrapper that generates no box cannot clip: overflow does not apply."""
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = "
        '\'<div id="wrap" style="display:contents;overflow:hidden"><button id="t">go</button></div>\';'
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=1000)

    assert result["ready"] is True


# ---------------------------------------------------------------------------
# Frame boundaries. A user sees the top-level page, so "in view" and
# "unobstructed" are only true if they hold in every ancestor document, not
# just the element's own. Where an ancestor cannot be read (cross-origin) the
# check is reported unobservable rather than silently passed.
# ---------------------------------------------------------------------------

FRAME_AT_100 = "position:absolute;top:100px;left:100px;width:300px;height:150px;border:5px solid black"
BUTTON_AT_20 = (
    '<button id="t" style="position:absolute;top:20px;left:20px;width:60px;height:30px;'
    'margin:0;padding:0;border:0">go</button>'
)


def _other_origin(url):
    for here, there in (("//localhost:", "//127.0.0.1:"), ("//127.0.0.1:", "//localhost:")):
        if here in url:
            return url.replace(here, there)
    pytest.skip("test server host has no alternate origin to frame from")


@pytest.fixture
def framed(driver, pages):
    """Builds parent page + iframe, switches into the frame, returns the frame's #t."""

    def build(
        frame_style=FRAME_AT_100,
        frame_body=BUTTON_AT_20,
        parent_extra="",
        cross_origin=False,
        nested=False,
        wrap="{}",
    ):
        _navigate(driver, pages, "blank.html")
        src = pages.url("blank.html")
        if cross_origin:
            src = _other_origin(src)
        driver.execute_script(
            "document.body.style.margin = '0';document.body.innerHTML = arguments[0];",
            wrap.format(f'<iframe id="f" src="{src}" style="{frame_style}"></iframe>') + parent_extra,
        )
        _enter_frame(driver, "f")
        if nested:
            driver.execute_script(
                "document.body.style.margin = '0';document.body.innerHTML = arguments[0];",
                # A frame whose URL already appears twice among its ancestors is
                # never loaded (nested-navigation recursion guard), so vary it.
                f'<iframe id="f2" src="{src}?depth=2" style="{FRAME_AT_100}"></iframe>',
            )
            _enter_frame(driver, "f2")
        driver.execute_script("document.body.style.margin = '0'; document.body.innerHTML = arguments[0];", frame_body)
        return driver.find_element(By.ID, "t")

    yield build
    # A failed test has already had its driver quit by conftest, leaving no
    # frame selection to restore.
    with contextlib.suppress(Exception):
        driver.switch_to.default_content()


def _enter_frame(driver, frame_id):
    driver.switch_to.frame(driver.find_element(By.ID, frame_id))
    WebDriverWait(driver, 5).until(
        lambda d: d.execute_script(
            "return location.href !== 'about:blank' && document.readyState === 'complete' && !!window.__quiescence;"
        )
    )


def _parent_rect_of_frame(driver, frame_id="f"):
    driver.switch_to.default_content()
    return driver.execute_script(
        "const r = document.getElementById(arguments[0]).getBoundingClientRect();"
        "return {top: r.top, bottom: r.bottom, viewport: innerHeight};",
        frame_id,
    )


def test_element_in_frame_with_nothing_over_it_is_not_obstructed(framed, driver):
    """Guard: an unobscured element in a frame is not obstructed.

    The hit test must translate into the parent's coordinates, or the parent's
    own body is mistaken for an obstruction.
    """
    result = _interaction_point(driver, framed())

    assert result["reason"] is None
    assert result["obstructedBy"] is None


def test_element_in_frame_under_parent_overlay_is_obstructed(framed, driver):
    overlay = '<div id="overlay" style="position:fixed;top:0;left:0;right:0;bottom:0;z-index:10"></div>'

    result = _interaction_point(driver, framed(parent_extra=overlay))

    assert result["reason"] == "obstructed"
    assert result["obstructedBy"] == "div#overlay"


def test_frame_border_is_counted_when_hit_testing_in_the_parent(framed, driver):
    """The frame's border offsets the point hit-tested in the parent.

    Button centre lands at parent (155, 140) only if the 5px frame border is
    added; a 4px strip at x=153..157 is hit there and missed at x=150.
    """
    strip = '<div id="strip" style="position:absolute;top:120px;left:153px;width:4px;height:40px;z-index:10"></div>'

    result = _interaction_point(driver, framed(parent_extra=strip))

    assert result["obstructedBy"] == "div#strip"


def test_element_in_nested_frame_under_top_level_overlay_is_obstructed(framed, driver):
    overlay = '<div id="overlay" style="position:fixed;top:0;left:0;right:0;bottom:0;z-index:10"></div>'

    result = _interaction_point(driver, framed(parent_extra=overlay, nested=True))

    assert result["obstructedBy"] == "div#overlay"


def test_element_in_frame_under_parent_overlay_is_not_ready(framed, driver):
    overlay = '<div id="overlay" style="position:fixed;top:0;left:0;right:0;bottom:0;z-index:10"></div>'

    result = _wait_for_interaction_ready(driver, framed(parent_extra=overlay), timeout_ms=500)

    assert result["ready"] is False
    assert result["reason"] == "obstructed by div#overlay"


def test_element_in_frame_scrolled_out_of_parent_view_is_not_in_viewport(framed, driver):
    low_frame = "position:absolute;top:3000px;left:0;width:300px;height:150px"

    state = _element_state(driver, framed(frame_style=low_frame, parent_extra='<div style="height:4000px"></div>'))

    assert state["inViewport"] is False


def test_element_in_frame_clipped_by_parent_overflow_is_not_in_viewport(framed, driver):
    clipped_frame = "position:absolute;top:200px;left:0;width:300px;height:150px"
    clipper = '<div style="position:relative;height:50px;overflow:hidden">{}</div>'

    state = _element_state(driver, framed(frame_style=clipped_frame, wrap=clipper))

    assert state["inViewport"] is False


def test_element_in_frame_out_of_parent_view_is_scrolled_into_view(framed, driver):
    """A frame scrolled out of the parent's view is scrolled back into it.

    Before frame-aware clipping this resolved ready without scrolling at all,
    because the element was in its own frame's viewport.
    """
    low_frame = "position:absolute;top:3000px;left:0;width:300px;height:150px"
    element = framed(frame_style=low_frame, parent_extra='<div style="height:4000px"></div>')

    result = _wait_for_interaction_ready(driver, element, timeout_ms=3000)
    frame = _parent_rect_of_frame(driver)

    assert result["ready"] is True
    assert frame["top"] < frame["viewport"]


def test_element_in_same_origin_frame_reports_nothing_unobservable(framed, driver):
    result = _interaction_point(driver, framed())

    assert result["unobservable"] == []


def test_element_in_cross_origin_frame_reports_ancestors_unobservable(framed, driver):
    result = _interaction_point(driver, framed(cross_origin=True))

    assert result["reason"] is None
    assert result["unobservable"] == ["cross-origin-ancestor"]


def test_cross_origin_frame_readiness_says_ancestors_were_not_checked(framed, driver):
    result = _wait_for_interaction_ready(driver, framed(cross_origin=True), timeout_ms=1000)

    assert result["ready"] is True
    assert result["unobservable"] == ["cross-origin-ancestor"]


# ---------------------------------------------------------------------------
# Editability by input type, hit-target ownership, clipping, late changes
# ---------------------------------------------------------------------------


def test_checkbox_is_not_ready_to_type(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script('document.body.innerHTML = \'<input id="c" type="checkbox"><input id="e" type="email">\';')

    checkbox = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "c"), interaction="type", timeout_ms=500)
    email = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "e"), interaction="type", timeout_ms=2000)

    assert checkbox["ready"] is False
    assert email["ready"] is True


def test_target_with_pointer_events_none_is_obstructed_by_its_ancestor(driver, pages):
    _navigate(driver, pages, "blank.html")
    # Hit testing skips the button, so a click at its centre lands on the
    # wrapper instead.
    driver.execute_script(
        'document.body.innerHTML = \'<div id="wrap" style="padding:20px">'
        '<button id="t" style="pointer-events:none">x</button></div>\';'
    )

    result = _interaction_point(driver, driver.find_element(By.ID, "t"))

    assert result["reason"] == "obstructed"
    assert result["obstructedBy"] == "div#wrap"


def test_overflow_clip_hides_a_clipped_away_control(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        'document.body.innerHTML = \'<div style="width:100px;height:100px;overflow:clip;position:relative">'
        '<button id="t" style="position:absolute;left:300px;top:0">x</button></div>\';'
    )

    result = _wait_for_interaction_ready(driver, driver.find_element(By.ID, "t"), timeout_ms=500)

    assert result["ready"] is False


def test_state_is_checked_again_after_the_stability_frames(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script("document.body.innerHTML = '<button id=\"t\">x</button>';")

    # The button is disabled during the frames that sample stability; the
    # earlier "enabled" reading must not be reported as ready.
    result = driver.execute_async_script(
        "const done = arguments[arguments.length - 1]; const b = arguments[0];"
        "const pending = window.__quiescence.waitForInteractionReady(b, {timeoutMs: 600});"
        "requestAnimationFrame(() => { b.disabled = true; });"
        "pending.then(done);",
        driver.find_element(By.ID, "t"),
    )

    assert result["ready"] is False


def test_closed_shadow_target_is_unobservable_not_obstructed_by_its_host(driver, pages):
    _navigate(driver, pages, "blank.html")

    # Script cannot hit-test inside a closed root, so the check is reported as
    # not made rather than blaming the target's own host.
    result = driver.execute_script(
        "const host = document.createElement('div'); document.body.appendChild(host);"
        "const sr = host.attachShadow({mode: 'closed'});"
        "const b = document.createElement('button'); b.textContent = 'inside'; sr.appendChild(b);"
        "return window.__quiescence.interactionPoint(b);"
    )

    assert result["obstructedBy"] is None
    assert "closed-shadow" in result["unobservable"]
