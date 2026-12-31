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

"""Integration tests for the DOM-mutation quiescence oracle.

The quiescence preload (registered on ``browsing_context.navigate()``) exposes
``window.__quiescence.awaitDomSettled()``, which resolves once the DOM has
stopped *meaningfully* mutating for a settle window. These tests drive mutations
via ``execute_script`` and assert the oracle's classification of structural vs
bookkeeping vs periodic-noise churn.

``requirePendingQuiet`` is disabled in most tests so the DOM behaviour is
isolated from the timer/network ledger (a driving ``setInterval`` is itself a
pending blocker); composition with pending work is covered separately.
"""

import warnings

import pytest

from selenium.webdriver.common.by import By
from selenium.webdriver.remote.command import Command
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


def _await_dom_settled(driver, root=None, settle_ms=200, timeout_ms=5000, require_pending_quiet=False):
    """Resolve the in-page ``awaitDomSettled`` promise via execute_async_script."""
    return driver.execute_async_script(
        "const done = arguments[arguments.length - 1];"
        "window.__quiescence.awaitDomSettled({"
        "  root: arguments[0], settleMs: arguments[1],"
        "  timeoutMs: arguments[2], requirePendingQuiet: arguments[3]"
        "}).then(done);",
        root,
        settle_ms,
        timeout_ms,
        require_pending_quiet,
    )


def test_idle_dom_is_settled(driver, pages):
    _navigate(driver, pages, "blank.html")

    result = _await_dom_settled(driver, settle_ms=150, timeout_ms=3000)

    assert result["settled"] is True
    assert result["activeRegions"] == []


def test_burst_then_settles(driver, pages):
    _navigate(driver, pages, "blank.html")

    # Six structural appends spread over ~900ms, then silence.
    driver.execute_script(
        "let n = 0;"
        "(function burst() {"
        "  if (n++ < 6) {"
        "    document.body.appendChild(document.createElement('div'));"
        "    setTimeout(burst, 150);"
        "  }"
        "}());"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=8000)

    assert result["settled"] is True
    # The append burst must have been awaited before declaring settled.
    assert result["elapsedMs"] >= 700


def test_bookkeeping_attributes_are_ignored(driver, pages):
    _navigate(driver, pages, "blank.html")

    # data-* churn is not layout/content meaningful, so the DOM is "settled".
    driver.execute_script(
        "window.__q_i = setInterval(  () => document.body.setAttribute('data-x', String(performance.now())), 50);"
    )
    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=3000)
    driver.execute_script("clearInterval(window.__q_i);")

    assert result["settled"] is True


def test_periodic_text_is_classified_noise_and_settles(driver, pages):
    _navigate(driver, pages, "blank.html")

    # A clock updating the same text node on a regular cadence is periodic noise:
    # after a few cycles it stops counting against quiescence.
    driver.execute_script(
        "document.body.innerHTML = '<span id=\"clk\">0</span>';"
        "window.__q_clock = setInterval("
        "  () => { document.getElementById('clk').textContent = String(Date.now()); }, 100);"
    )
    result = _await_dom_settled(driver, settle_ms=250, timeout_ms=6000)
    driver.execute_script("clearInterval(window.__q_clock);")

    assert result["settled"] is True


def test_structural_change_repromotes_noise_region(driver, pages):
    _navigate(driver, pages, "blank.html")

    # `#r` swaps its single text child on a steady cadence: net-zero childList
    # churn that is classified as noise (drops out of the active regions). When
    # the *same* fingerprint then makes a net node addition it must be
    # re-promoted to an active (meaningful) region.
    driver.execute_script(
        "document.body.innerHTML = '<div id=\"r\">x</div>';"
        "window.__q_n = 0;"
        "window.__q_m = setInterval(() => {"
        "  window.__q_n++;"
        "  document.getElementById('r').textContent = 'v' + window.__q_n;"
        "}, 60);"
    )

    # Wait until the net-zero swap region is classified as periodic noise.
    WebDriverWait(driver, 5).until(lambda d: not d.execute_script("return window.__quiescence.getActiveRegions();"))

    # A structural add on the same region must re-promote it.
    driver.execute_script("document.getElementById('r').appendChild(document.createElement('p'));")
    regions = WebDriverWait(driver, 3).until(
        lambda d: (
            [
                r
                for r in d.execute_script("return window.__quiescence.getActiveRegions();")
                if "div#r" in r["key"] and "child" in r["key"]
            ]
            or False
        )
    )
    driver.execute_script("clearInterval(window.__q_m);")

    assert regions


def test_finite_css_animation_blocks_then_settles(driver, pages):
    _navigate(driver, pages, "blank.html")

    # CSS animations never fire MutationObserver, so the ledger alone is blind to
    # them. A finite running animation must count as activity until it finishes.
    driver.execute_script(
        "const s = document.createElement('style');"
        "s.textContent = '@keyframes qmove{from{transform:translateX(0)}to{transform:translateX(100px)}}"
        " #qbox{width:10px;height:10px;background:red;animation:qmove 1200ms linear}';"
        "document.head.appendChild(s);"
        "const d = document.createElement('div'); d.id = 'qbox'; document.body.appendChild(d);"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=5000)

    assert result["settled"] is True
    # Must have waited out the running animation, not settled on the idle ledger.
    assert result["elapsedMs"] >= 800


def test_infinite_css_animation_is_noise_and_settles(driver, pages):
    _navigate(driver, pages, "blank.html")

    # An infinite-iteration animation (spinner) is periodic noise: it must not
    # block quiescence forever.
    driver.execute_script(
        "const s = document.createElement('style');"
        "s.textContent = '@keyframes qspin{to{transform:rotate(360deg)}}"
        " #qsp{width:10px;height:10px;background:red;animation:qspin 1s linear infinite}';"
        "document.head.appendChild(s);"
        "const d = document.createElement('div'); d.id = 'qsp'; document.body.appendChild(d);"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=3000)

    assert result["settled"] is True
    assert result["elapsedMs"] < 1500  # not blocked by the infinite spinner


def test_timeout_reports_active_regions(driver, pages):
    _navigate(driver, pages, "blank.html")

    driver.execute_script(
        "window.__q_c = setInterval(  () => document.body.appendChild(document.createElement('div')), 80);"
    )
    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=1500)
    driver.execute_script("clearInterval(window.__q_c);")

    assert result["settled"] is False
    assert len(result["activeRegions"]) >= 1


# ---------------------------------------------------------------------------
# Region scoping, cooperative annotation, policy, and composition
# ---------------------------------------------------------------------------


def test_root_scoping_ignores_unrelated_churn(driver, pages):
    _navigate(driver, pages, "blank.html")

    # A footer region churns forever; a scoped wait on #main must still settle.
    driver.execute_script(
        'document.body.innerHTML = \'<div id="main">ok</div><div id="foot"></div>\';'
        "window.__q_f = setInterval("
        "  () => document.getElementById('foot').appendChild(document.createElement('span')), 80);"
    )

    result = _await_dom_settled(driver, root="#main", settle_ms=250, timeout_ms=3000)
    driver.execute_script("clearInterval(window.__q_f);")

    assert result["settled"] is True


def test_mark_dom_inert_is_durable(driver, pages):
    _navigate(driver, pages, "blank.html")

    # A cooperatively inert region keeps structurally mutating; the annotation
    # must be durable across ticks (the settle window spans several).
    driver.execute_script(
        "document.body.innerHTML = '<div id=\"live\"></div>';"
        "window.__q_l = setInterval("
        "  () => document.getElementById('live').appendChild(document.createElement('span')), 80);"
        "window.__quiescence.markDomInert('#live');"
    )

    result = _await_dom_settled(driver, settle_ms=300, timeout_ms=3000)
    driver.execute_script("clearInterval(window.__q_l);")

    assert result["settled"] is True


def test_set_dom_policy_can_disable_css_animation_activity(driver, pages):
    _navigate(driver, pages, "blank.html")

    driver.execute_script(
        "const s = document.createElement('style');"
        "s.textContent = '@keyframes qm2{from{transform:translateX(0)}to{transform:translateX(50px)}}"
        " #qb2{width:10px;height:10px;background:blue;animation:qm2 1500ms linear}';"
        "document.head.appendChild(s);"
        "const d = document.createElement('div'); d.id = 'qb2'; document.body.appendChild(d);"
        "window.__quiescence.setDomPolicy({treatCssAnimationsAsActivity: false});"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=4000)

    assert result["settled"] is True
    assert result["elapsedMs"] < 800  # animation no longer counted as activity


def test_await_quiet_with_dom_waits_for_animation(driver, pages):
    _navigate(driver, pages, "blank.html")

    # awaitQuiet({dom: true}) composes pending-work quiescence with DOM settle:
    # pending work is idle, but a running animation must still hold it busy.
    driver.execute_script(
        "const s = document.createElement('style');"
        "s.textContent = '@keyframes qm3{from{transform:translateX(0)}to{transform:translateX(50px)}}"
        " #qb3{width:10px;height:10px;background:green;animation:qm3 1000ms linear}';"
        "document.head.appendChild(s);"
        "const d = document.createElement('div'); d.id = 'qb3'; document.body.appendChild(d);"
    )

    result = driver.execute_async_script(
        "const cb = arguments[arguments.length - 1];"
        "window.__quiescence.awaitQuiet({dom: true, settleMs: 100, timeoutMs: 5000}).then(cb);"
    )

    assert result["quiet"] is True
    assert result["elapsedMs"] >= 700


# ---------------------------------------------------------------------------
# Cross-boundary coverage: shadow DOM and frames
# ---------------------------------------------------------------------------


def test_open_shadow_root_mutation_blocks(driver, pages):
    _navigate(driver, pages, "blank.html")

    # MutationObserver does not pierce shadow roots; the atom must hook
    # attachShadow to observe open roots, so churn inside one counts as activity.
    driver.execute_script(
        "const host = document.createElement('div'); host.id = 'host';"
        "document.body.appendChild(host);"
        "const sr = host.attachShadow({mode: 'open'});"
        "window.__q_sh = setInterval(() => sr.appendChild(document.createElement('span')), 80);"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=1500)
    driver.execute_script("clearInterval(window.__q_sh);")

    assert result["settled"] is False


def test_closed_shadow_root_is_reported_unobservable(driver, pages):
    _navigate(driver, pages, "blank.html")

    # A closed shadow root cannot be observed; it must be reported rather than
    # silently treated as settled.
    driver.execute_script(
        "const host = document.createElement('div'); document.body.appendChild(host);"
        "host.attachShadow({mode: 'closed'});"
    )

    result = _await_dom_settled(driver, settle_ms=150, timeout_ms=2000)

    assert any(u.get("reason") == "closed-shadow" for u in result["unobservable"])


def test_child_frame_churn_does_not_block_parent(driver, pages):
    _navigate(driver, pages, "blank.html")

    # A child frame is a separate browsing context with its own oracle; churn
    # inside it must not hold the parent document busy.
    driver.execute_script(
        "const f = document.createElement('iframe'); f.id = 'f';"
        "document.body.appendChild(f);"
        "const doc = f.contentDocument;"
        "window.__q_if = setInterval(() => doc.body.appendChild(doc.createElement('span')), 80);"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=3000)
    driver.execute_script("clearInterval(window.__q_if);")

    assert result["settled"] is True


# ---------------------------------------------------------------------------
# High-level Python API: driver.wait_for_dom_settled()
# ---------------------------------------------------------------------------


def test_frozen_page_clock_does_not_stall_settling(driver, pages):
    _navigate(driver, pages, "blank.html")

    # Fake-timer libraries replace window.Date after the preload has run; the
    # oracle's own clock must not follow it, or no settle window ever elapses.
    driver.execute_script("const RealDate = Date;window.Date = class extends RealDate { static now() { return 0; } };")

    result = _await_dom_settled(driver, settle_ms=50, timeout_ms=2000)
    assert result["settled"] is True


def test_wait_for_dom_settled_returns_settled(driver, pages):
    _navigate(driver, pages, "blank.html")

    result = driver.wait_for_dom_settled(timeout=3, settle_time=0.15)

    assert result["settled"] is True


def test_wait_for_dom_settled_with_css_root(driver, pages):
    _navigate(driver, pages, "blank.html")

    driver.execute_script(
        'document.body.innerHTML = \'<div id="main">ok</div><div id="foot"></div>\';'
        "window.__q_f = setInterval("
        "  () => document.getElementById('foot').appendChild(document.createElement('span')), 80);"
    )

    result = driver.wait_for_dom_settled(root="#main", timeout=3, settle_time=0.25, require_pending_quiet=False)
    driver.execute_script("clearInterval(window.__q_f);")

    assert result["settled"] is True


def test_wait_for_dom_settled_with_webelement_root(driver, pages):
    _navigate(driver, pages, "blank.html")

    driver.execute_script(
        'document.body.innerHTML = \'<div id="main">ok</div><div id="foot"></div>\';'
        "window.__q_f = setInterval("
        "  () => document.getElementById('foot').appendChild(document.createElement('span')), 80);"
    )
    main = driver.find_element(By.ID, "main")

    result = driver.wait_for_dom_settled(root=main, timeout=3, settle_time=0.25, require_pending_quiet=False)
    driver.execute_script("clearInterval(window.__q_f);")

    assert result["settled"] is True


def test_wait_for_dom_settled_timeout_reports_active_regions(driver, pages):
    _navigate(driver, pages, "blank.html")

    driver.execute_script(
        "window.__q_c = setInterval(  () => document.body.appendChild(document.createElement('div')), 80);"
    )

    result = driver.wait_for_dom_settled(timeout=1.5, settle_time=0.2, require_pending_quiet=False)
    driver.execute_script("clearInterval(window.__q_c);")

    assert result["settled"] is False
    assert len(result["activeRegions"]) >= 1


# ---------------------------------------------------------------------------
# Install provenance. A preload script runs before any page script, so the
# ledger sees everything the document did. Injection into an already-loaded
# document does not, and a "quiet" report from it is only evidence about the
# future -- the record has to say so rather than read as a clean bill of
# health (ADR 17886 decision 9).
# ---------------------------------------------------------------------------


def test_preloaded_oracle_does_not_report_late_install(driver, pages):
    _navigate(driver, pages, "blank.html")

    result = driver.wait_for_dom_settled(timeout=2, settle_time=0.1)

    assert not [u for u in result["unobservable"] if u["reason"] == "late-install"]


def test_injected_oracle_reports_its_missing_history(driver, pages):
    driver.wait_for_dom_settled(timeout=1, settle_time=0.1)  # ensure the preload is registered
    script_id = driver._quiescence_script_id
    assert script_id is not None, "preload registration is a precondition of this test"
    driver.script._script._remove_preload_script(script_id)
    driver._quiescence_script_id = None
    try:
        _navigate(driver, pages, "blank.html")

        result = driver.wait_for_dom_settled(timeout=2, settle_time=0.1)

        assert [u for u in result["unobservable"] if u["reason"] == "late-install"]
    finally:
        driver._quiescence_preload_attempted = False
        driver._ensure_quiescence_preload()


# ---------------------------------------------------------------------------
# Shadow trees, noise reclassification and unresolved scopes
# ---------------------------------------------------------------------------


def test_wait_scoped_to_a_shadow_host_sees_its_shadow_tree(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "const host = document.createElement('div'); host.id = 'host'; document.body.appendChild(host);"
        "const root = host.attachShadow({mode: 'open'}); let n = 0;"
        "window.__q_s = setInterval(() => {"
        "  const d = document.createElement('div');"
        "  for (let i = 0; i < (n++ % 3) + 1; i++) d.appendChild(document.createElement('span'));"
        "  root.appendChild(d);"
        "}, 40);"
    )

    result = _await_dom_settled(driver, root="#host", settle_ms=200, timeout_ms=1000)
    driver.execute_script("clearInterval(window.__q_s);")

    assert result["settled"] is False


def test_wait_scoped_to_a_shadow_root_sees_changes_deep_inside_it(driver, pages):
    _navigate(driver, pages, "blank.html")

    # The scope is the ShadowRoot itself, and the churn is below its children.
    result = driver.execute_async_script(
        "const done = arguments[arguments.length - 1];"
        "const host = document.createElement('div'); document.body.appendChild(host);"
        "const root = host.attachShadow({mode: 'open'});"
        "const inner = document.createElement('div'); root.appendChild(inner); let n = 0;"
        "const h = setInterval(() => {"
        "  const d = document.createElement('div');"
        "  for (let i = 0; i < (n++ % 3) + 1; i++) d.appendChild(document.createElement('span'));"
        "  inner.appendChild(d);"
        "}, 40);"
        "window.__quiescence.awaitDomSettled({root, settleMs: 200, timeoutMs: 1000, requirePendingQuiet: false})"
        "  .then((r) => { clearInterval(h); done(r); });"
    )

    assert result["settled"] is False


def test_inert_host_discounts_its_shadow_tree(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "const host = document.createElement('div'); host.setAttribute('data-wd-inert', '');"
        "document.body.appendChild(host);"
        "const root = host.attachShadow({mode: 'open'});"
        "window.__q_s = setInterval(() => root.appendChild(document.createElement('div')), 40);"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=3000)
    driver.execute_script("clearInterval(window.__q_s);")

    assert result["settled"] is True


def test_noise_region_counts_again_when_its_cadence_breaks(driver, pages):
    _navigate(driver, pages, "blank.html")
    # A regular clock is classified as noise; once its rhythm breaks, a later
    # update is real content again and must reset the settle window.
    driver.execute_async_script(
        "const done = arguments[arguments.length - 1];"
        "document.body.innerHTML = '<p id=\"p\">x</p>'; const p = document.getElementById('p'); let i = 0;"
        "const h = setInterval(() => { p.textContent = 'tick ' + i++;"
        "  if (i > 10) { clearInterval(h); done(); } }, 40);"
    )
    driver.execute_script("setTimeout(() => { document.getElementById('p').textContent = 'late'; }, 300);")

    result = _await_dom_settled(driver, settle_ms=400, timeout_ms=3000)

    assert result["settled"] is True
    assert result["elapsedMs"] >= 650


def test_replacing_an_element_on_a_cadence_is_not_noise(driver, pages):
    _navigate(driver, pages, "blank.html")
    # Swapping one element for another keeps the child count but is a
    # re-render, not a ticking value.
    driver.execute_script(
        "document.body.innerHTML = '<div id=\"box\"><section></section></div>';"
        "window.__q_r = setInterval(() => document.getElementById('box')"
        "  .replaceChildren(document.createElement('section')), 40);"
    )

    result = _await_dom_settled(driver, settle_ms=200, timeout_ms=1500)
    driver.execute_script("clearInterval(window.__q_r);")

    assert result["settled"] is False


def test_unresolved_root_is_reported_not_widened(driver, pages):
    _navigate(driver, pages, "blank.html")

    result = _await_dom_settled(driver, root="#does-not-exist", settle_ms=50, timeout_ms=500)

    assert result["settled"] is False
    assert any(u["reason"] == "root-not-found" for u in result["unobservable"])


def test_root_rendered_later_is_waited_for(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "setTimeout(() => { const d = document.createElement('div'); d.id = 'late';"
        "  document.body.appendChild(d); }, 300);"
    )

    result = _await_dom_settled(driver, root="#late", settle_ms=100, timeout_ms=3000)

    assert result["settled"] is True
    assert result["elapsedMs"] >= 350


# ---------------------------------------------------------------------------
# The Python wrappers: script timeout and preload registration
# ---------------------------------------------------------------------------


def test_wait_longer_than_the_script_timeout_returns_its_result(driver, pages):
    _navigate(driver, pages, "blank.html")
    driver.execute_script(
        "document.body.innerHTML = '<div id=\"c\"></div>';"
        "window.__q_c = setInterval(() => document.getElementById('c')"
        "  .appendChild(document.createElement('span')), 50);"
    )
    # Raw commands rather than driver.timeouts: the Timeouts class is a separate
    # Bazel library that this test target does not depend on.
    original = driver.execute(Command.GET_TIMEOUTS)["value"]["script"]
    driver.execute(Command.SET_TIMEOUTS, {"script": 1000})
    try:
        # The in-page wait outlives the 1 s script timeout; the browser must not
        # abort it, so the diagnostic result comes back instead of an error.
        result = driver.wait_for_dom_settled(timeout=3, require_pending_quiet=False)

        assert result["settled"] is False
        assert driver.execute(Command.GET_TIMEOUTS)["value"]["script"] == 1000
    finally:
        driver.execute_script("clearInterval(window.__q_c);")
        driver.execute(Command.SET_TIMEOUTS, {"script": original})


def test_preload_registration_raises_no_deprecation_warning(driver, pages):
    driver.wait_for_dom_settled(timeout=1, settle_time=0.1)  # ensure the preload is registered
    script_id = driver._quiescence_script_id
    assert script_id is not None, "preload registration is a precondition of this test"
    driver.script._script._remove_preload_script(script_id)
    driver._quiescence_script_id = None
    driver._quiescence_preload_attempted = False
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")

        _navigate(driver, pages, "blank.html")

    assert driver._quiescence_script_id is not None
    assert not [w for w in caught if issubclass(w.category, DeprecationWarning)]
