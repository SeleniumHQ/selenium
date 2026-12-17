# 18341. Bindings record sessions into Playwright-format traces

- Status: Proposed
- Discussion: https://github.com/SeleniumHQ/selenium/pull/18341

## Context

When a test fails, users need to see what the browser did: the commands their test ran, what the
page looked like after each one, and what the page logged or requested. Selenium has no built-in
way to capture this, so users write their own screenshot and logging hooks.

Other tools ship a recorded "trace" for this. Playwright's trace archive (`trace.zip`, with NDJSON
streams and image resources) is the de facto format, and there are viewers for it outside
Playwright, such as the Vibium record player and the
[WebdriverIO trace player](https://webdriver.io/docs/devtools/trace-player), which opens the
sample traces published in the [Playwright docs](https://playwright.dev/docs/trace-viewer).
Producing that format gives Selenium users existing viewers for free.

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

1. **Recording lives in each binding.** One opt-in option on the browser options enables trace
   recording and takes the trace path; in Java it is `enableTraceRecording(path)`, and other
   bindings use the same name in their own idiom. The option does not mention BiDi
   ([17670](17670-bidi-implementation-boundaries.md),
   [#17670](https://github.com/SeleniumHQ/selenium/pull/17670)).
   - The path is local-only: it is never sent to the driver or the remote end. Recording works the
     same for locally started drivers and remote sessions (Selenium Grid, cloud providers),
     because the binding records its own session.
   - Enabling recording also asks for BiDi (`webSocketUrl: true`), so the session the user gets
     has a BiDi connection even if the test does not use it.
   - When the path is an existing directory, each session writes `<session id>.zip` inside it, so
     sessions started in parallel from the same options do not clash. When the path names a file,
     sessions that share it overwrite each other's trace, and the option's documentation says so.
2. **Steps come from the public API.** Each call to the Selenium API is one step, named after
   the binding's API, with its arguments, its result or error, its start and end times, and the
   location of the test code that made it. This includes calls that only read state, such as
   getting an element's text or attribute: they are often the call right before a failed
   assertion. When a public call uses other public calls internally (for example a `Select`
   helper that clicks), only the outermost call is a step. How the protocol implements a call does
   not change its step.
3. **Page data comes from the binding's own BiDi connection.** After each step, the binding takes
   a screenshot of the browsing context the step acted on (`browsingContext.captureScreenshot`),
   unless every command the step sent is in the list of commands that do not change the page
   (see the appendix). The list names WebDriver commands, so all bindings draw the same line.
   Console messages and network responses come from `log.entryAdded` and
   `network.responseCompleted`, through a subscription that belongs to the recorder, so the
   test's own subscriptions and unsubscriptions do not affect it. Recording adds only these
   commands to the session: no extra command is sent before or after each step. When the session
   has no BiDi, the binding uses the classic screenshot endpoint, records no console or network
   data, and logs a warning.
4. **Redaction uses fixed rules only.** Authorization and cookie headers, cookie values, URL user
   info and capability values named like secrets are hidden. The binding does not guess which
   typed text is secret: detecting password fields misses secrets typed into other fields and
   fields a "show password" control has switched to text. Typed text, page content and
   screenshots are recorded as they are, and the option's documentation must say so.
5. **One trace format, which Selenium does not own.** Each binding writes a Playwright trace
   archive (`trace.trace`, `trace.network`, `resources/`) using **schema version 8**: Playwright
   upgrades older schemas when it loads them, and v8 is the newest version the Vibium record
   player accepts. Selenium does not define a schema of its own. What users can rely on is that
   the archive opens in viewers that read this format; the events and fields inside it are an
   implementation detail, not a supported API. The appendix lists what bindings write. A
   conformance test shared by all bindings runs the same scenario and checks the archive against
   that list, so the bindings cannot drift apart. Moving to a newer schema is an internal change
   made in every binding.
6. **Lifecycle.** The binding writes the trace to disk as the session runs, into a working
   directory next to the trace path: each screenshot as soon as it is taken, and each event as a
   line appended to the NDJSON files. When the session quits, the binding packs that directory
   into the archive and deletes it, before `quit` returns. Where the language allows it, the
   binding also packs the archive when the process exits without calling `quit`. If the process is
   killed, the working directory keeps everything recorded so far. A trace that cannot be written
   is logged as a warning; quitting still succeeds.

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
- **Leave out calls that only read state.** Rejected: those calls help explain a failed
  assertion, and "reads" is hard to define the same way in every binding. Skipping the screenshot
  after them, by a fixed list of WebDriver commands, keeps the trace small without losing them.
- **Keep the trace in memory and write it when the session quits.** Rejected: the trace is lost
  when `quit` is never called or the process crashes, which is when users need it most, and
  memory grows with the length of the session.
- **Per-test traces** (an API to start and stop recording on a running session, and keeping only
  the traces of failed tests, as Playwright's `tracing.start`/`stop` and `retain-on-failure` do).
  Left out of this decision on purpose: many suites reuse one driver for many tests, so this is
  useful, but it needs an API on the driver and test-runner integration. It is a follow-up.
- **Emit the newest Playwright schema (v9/v10).** Rejected: the Vibium player rejects schemas newer
  than v8, while Playwright still reads v8.
- **A Selenium-specific trace format.** Rejected: it would need its own viewer.

## Consequences

- Users get traces with one option and no extra process or dependency, for local and remote
  sessions, and can keep using BiDi in their tests while recording. The archive opens in the
  Playwright trace viewer, the Vibium record player and the WebdriverIO trace player.
- Recording turns on BiDi for the session.
- Each binding needs an internal hook around its public API, which is most of the work. Java is
  implemented first ([#18481](https://github.com/SeleniumHQ/selenium/pull/18481)); the other
  bindings follow, one change each.
- The format is written five times. The shared conformance test keeps the bindings consistent,
  and moving to a newer schema means changing every binding.
- Screenshots after steps add latency. Memory use does not grow with the session, because the
  trace is written to disk as it is recorded.
- A trace survives a test that never calls `quit`. If the process is killed, the trace is left as
  an unpacked working directory, which the user has to zip before opening it in a viewer.
- Sessions that share a trace file path overwrite each other's trace; a directory path avoids it.
- Users must treat traces as sensitive unless they avoid typing secrets in recorded sessions.
- Selenium Manager does not change.
- Follow-ups: per-test traces; a decision on marking sent keys as sensitive; DOM snapshots and
  video (screencast) when browsers support them over BiDi.

## Appendix: trace contents

Events in `trace.trace` (one JSON object per line):

| Event               | When                     | Content |
|---------------------|--------------------------|---------|
| `context-options`   | Once, first line         | Schema version 8, browser name, platform, binding language, start time |
| `before`            | A step starts            | Call id, start time, API name, arguments, caller location |
| `after`             | A step ends              | Call id, end time, result or error |
| `screencast-frame`  | After a step that can change the page | Resource name of the PNG, width, height, time, call id |
| `console`           | A console message        | Level, text, source location, time |

`trace.network` holds one `resource-snapshot` per network response, in HAR form (request and
response headers after redaction, status, timings). Screenshots are stored in `resources/`.

Commands that do not change the page, so a step that sends only these gets no screenshot
(WebDriver classic names; bindings map their BiDi equivalents to the same entries):

- Session and window state: Get Timeouts, Get Current URL, Get Title, Get Window Handle,
  Get Window Handles, Get Window Rect, Get Page Source, Get All Cookies, Get Named Cookie,
  Get Alert Text, Take Screenshot, Take Element Screenshot, Print Page.
- Element lookup: Find Element, Find Elements, Find Element From Element, Find Elements From
  Element, Find Element From Shadow Root, Find Elements From Shadow Root, Get Active Element,
  Get Element Shadow Root.
- Element state: Is Element Selected, Get Element Attribute, Get Element Property, Get Element CSS
  Value, Get Element Text, Get Element Tag Name, Get Element Rect, Is Element Enabled,
  Get Computed Role, Get Computed Label, and Is Element Displayed.
- Ending the session: Delete Session and Close Window, since there is no page left to capture.
