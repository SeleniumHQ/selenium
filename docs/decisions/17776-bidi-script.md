# 17776. The script and logging async/event API is defined on `driver.script`

- Status: Proposed
- Discussion: https://github.com/SeleniumHQ/selenium/pull/17776

## Context

`driver.script` is the high-level API for two things: running scripts, and subscribing to the
script- and log-domain events a page emits — console messages, uncaught JavaScript errors, and DOM
mutations. The bindings diverge across all of it: which capabilities exist, what each is named, what
a handler returns, and what event data reaches the user. This record fixes the whole surface and its
behavior so the bindings converge.

## Decision

The API covers two things, both on one accessor, `driver.script`: **running scripts** (decisions
1–2) and **subscribing to page events** — console messages, uncaught errors, DOM mutations, and any
event a page-side script defines (decisions 3–7); decision 8 scopes each by window handle, and
decision 9 can isolate a script in a sandbox. The accessor is protocol-neutral — nothing
below returns a BiDi type — and hosts the console and error events itself, not a separate `log`. Each
decision states what every binding must provide; a binding may choose the call shapes that fit its
language.

Every script this API takes, for `execute`, `pin`, and `add_event_handler`, must be a **JavaScript
function expression**, such as `"(a, b) => a + b"`: its arguments are the function's parameters and
its result is the return value. `execute_script`, which takes a function body, is unchanged.

**Running scripts**

1. **`execute(script, *args)` must run a script and return its result, and there must not be an
   `execute_async`.** `script` is a function expression or a handle from `pin`. `execute` must wait
   for a returned promise, so one method covers both sync and async; a binding may return the result
   synchronously or asynchronously, as its language does.
   **Arguments, results, and errors must be those of the WebDriver specification's Execute Script**:
   an element passed in reaches the script as its DOM node, a DOM node returned comes back as an
   element, and a script that throws raises the same error. Where a driver's `execute_script`
   departs from the specification, `execute` must follow the specification.
   **`execute` must accept an optional `body` flag that takes a source string as a function body
   instead**, so an `execute_script` string moves to `execute` unchanged. `pin` and
   `add_event_handler` must not accept it.
   **Bindings must stop waiting for the result of `execute` once they have waited longer than the
   session's script timeout**, and must then raise the same script timeout error as
   `execute_script`. The binding must take the value from the session's capabilities and the
   timeouts API.

```ruby
driver.script.execute("() => document.title")
driver.script.execute("return document.title", body: true)  # an execute_script string, unchanged
```
```java
driver.script().execute("() => document.title");
driver.script().execute("return document.title", ScriptOptions.body());
```

2. **`pin(source)` must register a script the browser keeps on every future page**, run before the
   page's own scripts on each navigation and in every new browsing context for the rest of the
   session. It must return a handle that `execute` takes to invoke the pinned script without
   resending the source, and that `unpin` takes to discard it.
   - **A pinned function that declares parameters is a callable; one that declares none runs
     itself.** A callable must be kept on each page without being called, and
     `execute(handle, *args)` must invoke it. A self-running function must be called once on each
     load, and `execute(handle)` must call it again and return its result. Rest and defaulted
     parameters do not count. `run_on_load: false` must keep a function that declares none from
     being called on load.
   - **`pin` must not run on the already-loaded page**, because a pinned script runs before the
     page's own scripts, and that moment has passed. `execute(handle)` on a page the pinned script
     has not reached, such as one loaded before `pin` or a tab outside its window handle (decision
     8), must raise.
   - **`pin` must raise when the source does not compile**, such as a function body that uses
     `return`, since the browser would not report it until a later page load.

```ruby
displayed = driver.script.pin("(el) => el.offsetParent !== null")  # the atom rides on every future page
driver.get("https://example.com")
driver.script.execute(displayed, driver.find_element(id: "menu")) # invoked by handle; atom not resent
driver.script.unpin(displayed)

driver.script.pin("() => { window.__seleniumStart = performance.now() }")  # self-running on each load
links = driver.script.pin("() => document.links.length", run_on_load: false)  # runs only when called
```
```java
PinnedScript displayed = driver.script().pin("(el) => el.offsetParent !== null");
driver.get("https://example.com");
driver.script().execute(displayed, driver.findElement(By.id("menu")));
driver.script().unpin(displayed);

PinnedScript links = driver.script().pin("() => document.links.length", ScriptOptions.runOnLoad(false));
```

**Subscribing to events**

3. **Console messages and JavaScript errors must be separate handlers**, even though one `log` event
   feeds both: a console subscriber must receive console output, not the page's uncaught errors.
   **DOM-mutation handlers must let the user select which changes to observe**: attribute,
   child-list, character-data, or any combination. With none named, all must be observed.

```ruby
driver.script.add_console_message_handler { |m| log(m.text) }
driver.script.add_javascript_error_handler { |e| log(e.stacktrace) }
driver.script.add_dom_mutation_handler(types: [:attributes]) { |m| log(m.attribute_name) }
```
```java
driver.script().addConsoleMessageHandler(m -> log(m.getText()));
driver.script().addJavaScriptErrorHandler(e -> log(e.getStacktrace()));
driver.script().addDomMutationHandler(m -> log(m.getAttributeName()), MutationType.ATTRIBUTES);
```

4. **`add_event_handler(script)` must subscribe to events a page-side script defines.** The script
   is called with an `emit` callback. Each value it emits must reach the handler converted the same
   way as an `execute` result (a DOM node becomes an element), not as a shaped payload, together
   with the window handle it was emitted in, so a handler watching every tab can tell them apart.
   There must not be an event name: the returned registration identifies the subscription. This is
   the general mechanism the DOM-mutation handler is a specialization of, exposed for events no
   binding pre-defines. The handler must run the script now and re-arm it on every future load, in
   every window, including ones opened later, unless a window handle narrows it to one (decision 8),
   as network handlers do ([18279](18279-network-handler-behavior.md)). An option must confine it to
   the documents already loaded. `remove_event_handler` must detach the subscription and stop future
   loads.

```ruby
h = driver.script.add_event_handler(
      "(emit) => new PerformanceObserver(l => emit(l.getEntries())).observe({type: 'paint'})") do |entries, window_handle|
  log(window_handle, entries)
end
driver.script.remove_event_handler(h)
```
```java
Registration h = driver.script().addEventHandler(
    "(emit) => new PerformanceObserver(l => emit(l.getEntries())).observe({type: 'paint'})",
    (entries, windowHandle) -> log(windowHandle, entries));
driver.script().removeEventHandler(h);
```

5. **Registering must return an object, not a bare id.** `pin` and each `add_*` handler must return
   an object, so a registration can carry more than an identifier. The object is passed back to its
   remover (`unpin`, `remove_*_handler`) to detach it.

```ruby
handler = driver.script.add_console_message_handler { |m| log(m.text) }
driver.script.remove_console_message_handler(handler)
```
```java
Registration handler = driver.script().addConsoleMessageHandler(m -> log(m.getText()));
driver.script().removeConsoleMessageHandler(handler);
```

6. **Each event the API defines must carry a shaped payload, not the raw protocol entry, and every
   payload must name the window handle it came from.** An event raised in an iframe must report the
   handle of the top-level window that contains it, since iframes have no window handle. A console
   message must carry level, text, type, and arguments. A JavaScript error must carry its message
   and stack trace. A DOM mutation must carry the target element, the mutation kind, and the fields
   for that kind: an attribute name with its old and new value, the old and new character data, or
   the added and removed elements. A field the mutation has no counterpart for, such as the old
   value of a newly added attribute, must be absent, not a sentinel. A console message must not
   carry a stack trace.

```ruby
driver.script.add_console_message_handler { |m| log(m.level, m.text, m.window_handle) }
driver.script.add_javascript_error_handler { |e| log(e.message, e.stacktrace) }
```
```java
driver.script().addConsoleMessageHandler(m -> log(m.getLevel(), m.getText(), m.getWindowHandle()));
driver.script().addJavaScriptErrorHandler(e -> log(e.getMessage(), e.getStacktrace()));
```

7. **An uncaught exception in a handler must be logged, not raised**: a passive monitor must not
   fail the session or stall the page.

**Scoping**

8. **A window handle must narrow an operation to one tab; without it each takes its natural scope.**
   Given a **window handle**, a handler must watch just that tab, `execute` must run in it, and a
   pinned script must arm only that tab's future loads. Without one, `pin` and the handlers must
   apply to every tab, present and future, since a pinned atom belongs on every page and a
   subscription on every context, while `execute`, which returns a single result, must run in the
   driver's current browsing context: the top-level document, or the frame the driver has switched
   into. The handle is a named argument, distinct from a script's positional args so a binding never
   mistakes it for one, and it survives navigation so a scope the user holds stays valid.

```ruby
driver.script.pin("(el) => el.offsetParent !== null")                      # every tab, present and future
driver.script.pin("(el) => el.offsetParent !== null", window_handle: tab)  # only this tab's future loads
driver.script.add_console_message_handler(window_handle: tab) { |m| log(m.text) }  # just this tab
```
```java
driver.script().pin("(el) => el.offsetParent !== null");                    // every tab
driver.script().pin("(el) => el.offsetParent !== null",
    ScriptOptions.windowHandle(otherTab));                                         // only that tab
```

**Sandbox**

9. **`execute`, `pin`, and `add_event_handler` must accept an optional sandbox, an isolated world.**
   A sandbox shares the page's DOM but keeps its own globals, so an injected script neither reads
   the page's own scripts nor collides with their names. Naming one creates it on first use; it has
   no separate lifecycle and goes away with its context, so the user passes only its name, and there
   must not be a sandbox object to create or close. `add_event_handler`, which leaves a script and
   an `emit` callback on the page for the session, is the case that most wants it. Scripts a binding
   injects on its own behalf must run in a sandbox when possible, so they do not collide with the
   page's scripts or the user's.

```ruby
driver.script.execute("() => window.__probe ??= performance.now()", sandbox: "selenium")
driver.script.add_event_handler(paint_script, sandbox: "selenium") { |e| log(e) }
```
```java
driver.script().pin(paintScript, ScriptOptions.sandbox("selenium"));
```

## Considered options

- **Script source as a function body, as `execute_script` takes it.**
  - It is the form every Selenium user already writes. But `pin` and `add_event_handler` need a function value, something to keep and call or to hand `emit` to, so a body would have to be wrapped differently for each method. A function expression fits all three and is what the protocol runs. The function form is also the safer default: a body sent as a function is a syntax error, while a function sent as a body silently returns `null`.
- **Detecting a body sent as a function and retrying it as a body.**
  - It would let `execute` take either form with no flag. But the browser evaluates the source before finding it is not callable, so a body without `return` has already run once before the retry runs it again.
- **Deciding pinned-callable versus self-running by parsing the source, or by whether the function returns a function.**
  - Parsing needs a JavaScript parser in every binding, and they would drift. Returning a function makes every callable a function returning a function (`"() => (el) => …"`) and misclassifies a self-running script whose result happens to be a function. The function's `length`, read in the browser, needs neither.
- **The parameter count as the only signal, with no `run_on_load` option.**
  - It is one rule with no flag. But a function that declares no parameters and is meant only to be called, such as one that reads the page, would run on every load, where reading the DOM fails because the document has not been parsed.
- **Having `pin` also run on the already-loaded page.**
  - It would make `pin` then `execute(handle)` work on the current page. But a pinned script promises to run before the page's own scripts, and running it late would quietly break that promise for self-running scripts.
- **Sending the pinned source when `execute(handle)` reaches a page without it.**
  - It would also make `pin` then `execute(handle)` work on the current page. But every binding would have to keep every pinned source to resend it, and a pin narrowed to one tab would still run in any other.
- **Converting results as a driver's `execute_script` does.**
  - It would keep that driver's results unchanged. But Chrome and Firefox disagree with each other, so either choice changes results on the other. The specification is the one reference every binding can match.
- **Reporting every added and removed node, not only elements.**
  - Nothing would be lost. But text and comment nodes have no WebDriver reference, so they could only be reported as descriptions that no other API accepts.
- **A separate `log` accessor for the console and error events.**
  - These come from the BiDi `log` domain, so a `log` accessor mirrors the protocol and reads naturally to someone thinking in spec terms. But it splits console and error away from the DOM-mutation event and the scripts they are used alongside, spreading one workflow over two objects; and `log` already means browser logs in Selenium (`manage().logs()`, log levels), so `driver.log` would be read as that. Keeping everything on `script` avoids both.
- **A separate `preload` command alongside `pin`.**
  - It looks like two behaviors — `pin` a script to call by handle, versus `preload` one that runs on every page — so two names seem to fit, and today's bindings lean that way (Java and JavaScript `pin` auto-runs, Python `pin` is a handle). But it is one mechanism: `pin` keeps a script on every page, and whether it runs on its own or waits to be called is a property of the script, not the command — a pinned script that declares parameters is exactly run-on-demand, invoked through `execute`. A second command would split one concept across two names for no behavior the first cannot express.
- **A single merged console/error handler.**
  - One subscription maps directly to the `log.entryAdded` event that carries both, so it is the least to implement. But a user almost always wants console output or uncaught errors, not both interleaved, and a merged handler makes every subscriber re-filter by type; splitting moves that demultiplex into the binding, done once instead of by every user.
- **Returning a bare id from `add`.**
  - It is what every binding returns now, and an integer is the least it can hand back. But once code holds an id, anything more we later want — removing through the handle, exposing what it observes, disabling it — needs a new call or parameter, where an object absorbs it behind the same return. The cost is one type per registration the binding already has internally.
- **Observing attribute mutations only.**
  - It is what most bindings ship, and attribute changes are the common case. But `MutationObserver` reports child-list and character-data natively, so attributes-only discards capability the browser already provides, and Python already exposes the full set. Selecting types per handler keeps the common case a one-liner without capping the rest.
- **Exposing the raw protocol entry as the payload.**
  - A direct passthrough — no shaping code, and it tracks the spec automatically. But the raw entry differs field by field across the `log` and `script` domains and leaves the consumer to resolve the origin and the fields these events are read for; a shaped payload gives the same fields in every binding and extracts them once.
- **A separate script timeout setting for `execute`.**
  - BiDi defines no script timeout, so a new one could be designed fresh for this API. But users already have one answer to "how long before a script gives up", and a second setting would need reconciling with it, more so if `execute` ever supersedes `execute_script`. Giving `execute` no timeout at all was not an option either: a promise that never settles would hang the test with nothing to report.
- **Targeting `execute` (and event origins) by realm.**
  - The protocol runs scripts against realms, so a `realm` argument mirrors it and can name a worker directly. But a realm id is a BiDi type, which this record's boundary keeps off the surface, and it is not durable: the remote end tears realms down on navigation, so a stored realm goes stale while a pinned script — the very thing you would run in it — survives. A window handle survives navigation and is something the user already holds, so it is the durable target. Workers, which have no handle, are left to a separate record rather than forced through the same argument, which also spares the payload an asymmetric "worker events carry only a realm" case.

## Consequences

- `add_event_handler` is new surface every binding adds; the DOM-mutation handler becomes its first
  built-in specialization (a pinned observer plus payload shaping) rather than a separate mechanism,
  and custom async events no longer force a drop to the low-level module.
- `execute` overlaps the existing `execute_script`. Selenium 5 documentation and examples use
  `driver.script.execute` for new code, and `execute_script` remains supported. Users carrying an
  existing `execute_script` string across pass `body`; new examples use the function form.
- A binding whose `execute` returns protocol values today changes what it returns, through the
  deprecation policy since the current return types are public. For the types where a driver
  departs from the specification, `execute` and that driver's `execute_script` can return different
  values.
- When the binding stops waiting for `execute`, the script keeps running in the browser; the client
  has no way to stop it.
- Scoping adds a window-handle parameter to handlers, `execute`, and `pin`, where most bindings expose
  only the current context today. A binding that exposes a realm id on this surface walks it back
  under the deprecation policy.
- Sandbox is additive: bindings pass an optional sandbox name to `execute`, `pin`, and
  `add_event_handler`.
- Bindings wrap each pinned source in a small preload that reads its `length` and either stores or
  calls it, and need a per-page key to keep stored callables under (in the sandbox where one is
  used). `execute(handle)` looks the function up under that key and raises when it is missing, so a
  binding keeps the handle, not the source.
- Preload removal is future-only: `unpin` (and detaching a handler) stops the script from arming
  later loads but does not undo what already ran — an observer injected into the current page keeps
  running until navigation. A handler that must stop cleanly on the live page has to build teardown
  into the injected script; the record does not promise retroactive removal.
