# 18341. Bindings record sessions into Playwright-format traces

- Status: Proposed
- Discussion: https://github.com/SeleniumHQ/selenium/pull/18341

## Context

When a test fails, users need to see what the browser did: the commands their test ran, what the
page looked like after each one, and what the page logged or requested. Selenium has no built-in
way to capture this, so users write their own screenshot and logging hooks.

Other tools ship a recorded "trace" for this. Playwright's trace archive (`trace.zip`, with NDJSON
streams and image resources) is the de facto format, and there are viewers for it outside
Playwright, such as the Vibium record player and the WebdriverIO trace viewer. Producing that
format gives Selenium users existing viewers for free.

A previous proposal (#15311) recorded the desktop with FFmpeg from Selenium Manager. The TLC
declined it in favour of recording built on WebDriver BiDi. Earlier versions of this record then
placed a BiDi recorder in Selenium Manager, as a local proxy between the binding and the driver.
Review showed that a proxy only sees wire messages, which do not say what the test called: the
same step looks different depending on whether a binding implements it over classic or BiDi, and
bindings move commands to BiDi on their own schedules. Only the binding knows which API call is
running, its arguments and the test code that made it.

Every binding has some form of command listener, but none is enough to build a trace on:

| Binding    | Current behavior |
|------------|------------------|
| Java       | `WebDriverListener` sees every call with its arguments and result, but only on a driver the user wraps with `EventFiringDecorator` (in `selenium-support`) |
| Python     | `AbstractEventListener` with a fixed set of events (navigation, find, click, change value, script, close, quit), on a wrapped driver |
| Ruby       | `listener:` driver option with the same fixed set of events |
| .NET       | `EventFiringWebDriver` (support package) with a similar fixed set of events |
| JavaScript | No command listener |

## Decision

1. **Recording lives in each binding.** One opt-in option on the browser options takes the trace
   path. It is local-only: it is never sent to the driver or the remote end. It works the same for
   locally started drivers and remote sessions (Selenium Grid, cloud providers), because the
   binding records its own session. The option name follows each binding's idiom and does not
   mention BiDi (see 17670).
2. **Steps come from the public API.** Each call to the Selenium API is one step, named after
   the binding's API, with its arguments, its result or error, its start and end times, and the
   location of the test code that made it. Calls that only read state (title, URL, attributes and
   similar) are left out to keep the trace focused; element lookups are kept. When a public call
   uses other public calls internally (for example a `Select` helper that clicks), only the
   outermost call is a step. How the protocol implements a call does not change its step.
3. **Page data comes from the binding's own BiDi connection.** After steps that can change what is
   rendered, the binding takes a screenshot of the browsing context the step acted on
   (`browsingContext.captureScreenshot`). Console messages and network responses come from
   `log.entryAdded` and `network.responseCompleted`, through a subscription that belongs to the
   recorder, so the test's own subscriptions and unsubscriptions do not affect it. Recording adds
   only these commands to the session: no extra command is sent before or after each step. When
   the session has no BiDi, the binding uses the classic screenshot endpoint, records no console
   or network data, and logs a warning.
4. **Redaction uses fixed rules only.** Authorization and cookie headers, cookie values, URL user
   info and capability values named like secrets are hidden. The binding does not guess which
   typed text is secret: detecting password fields misses secrets typed into other fields and
   fields a "show password" control has switched to text. Typed text, page content and
   screenshots are recorded as they are, and the option's documentation must say so.
5. **One trace format.** Each binding writes a Playwright trace archive (`trace.trace`,
   `trace.network`, `resources/`) using **schema version 8**: Playwright upgrades older schemas when
   it loads them, and v8 is the newest version the Vibium record player accepts. The appendix lists
   the events and fields bindings write. A conformance test shared by all bindings runs the same
   scenario and checks the archive against that list, so the bindings cannot drift apart.
6. **Lifecycle.** The trace is written when the session quits, before `quit` returns. A trace that
   cannot be written is logged as a warning; quitting still succeeds.

## Considered options

- **A recording proxy in Selenium Manager** (earlier versions of this record). Written once in
  Rust, but rejected: steps worked out from wire messages change with each binding's protocol
  choices; the proxy owns the session's BiDi connection, so it must reproduce the remote end's
  subscription behavior and keep up with the spec; and it sends its own commands into the session,
  which can target a different browsing context than the test's command.
- **Bindings collect the data and Selenium Manager writes the archive.** Rejected: the data the
  bindings would hand over is almost the trace itself, so the shared contract would be just as
  large, and recording would depend on the Selenium Manager binary being available. Writing the
  archive is a small part of the work.
- **Build on the existing listener APIs.** Rejected: they need the user to wrap the driver, and
  outside Java they cover only a few commands. Bindings need an internal hook that the recording
  option enables.
- **Detect password fields and hide what is typed into them.** Rejected for the reasons in
  decision 4. Playwright declined it for the same reasons (microsoft/playwright#19992). An
  explicit way to mark sent keys as sensitive, which would also cover debug logs, is a separate
  decision.
- **Emit the newest Playwright schema (v9/v10).** Rejected: the Vibium player rejects schemas newer
  than v8, while Playwright still reads v8.
- **A Selenium-specific trace format.** Rejected: it would need its own viewer.

## Consequences

- Users get traces with one option and no extra process or dependency, for local and remote
  sessions, and can keep using BiDi in their tests while recording. The archive opens in the
  Playwright trace viewer, the Vibium record player and the WebdriverIO trace viewer.
- Each binding needs an internal hook around its public API, which is most of the work. Java is
  implemented first; the other bindings follow, one change each.
- The format is written five times. The shared conformance test keeps the bindings consistent,
  and moving to a newer schema means changing every binding.
- Screenshots after steps add latency, and the trace is kept in memory until the session ends.
- Users must treat traces as sensitive unless they avoid typing secrets in recorded sessions.
- Selenium Manager does not change.
- Follow-ups: a decision on marking sent keys as sensitive; DOM snapshots and video (screencast)
  when browsers support them over BiDi.

## Appendix: trace contents

Events in `trace.trace` (one JSON object per line):

| Event               | When                     | Content |
|---------------------|--------------------------|---------|
| `context-options`   | Once, first line         | Schema version 8, browser name, platform, binding language, start time |
| `before`            | A step starts            | Call id, start time, API name, arguments, caller location |
| `after`             | A step ends              | Call id, end time, result or error |
| `screencast-frame`  | After a visual step      | Resource name of the PNG, width, height, time, call id |
| `console`           | A console message        | Level, text, source location, time |

`trace.network` holds one `resource-snapshot` per network response, in HAR form (request and
response headers after redaction, status, timings). Screenshots are stored in `resources/`.
