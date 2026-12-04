# 18443. The navigation async/event API

- Status: Proposed
- Discussion: [#18443](https://github.com/SeleniumHQ/selenium/pull/18443)

## Context

In WebDriver Classic, the remote end is sent a Page Load Strategy that it applies to all navigation commands.
It also must check for a navigation after a click and apply it there as well.
Alternately, a script or a click inside an action chain that causes a navigation is not required to wait for it, and remote ends differ on whether they do.

In BiDi, the remote-end will not track a page load strategy at all.
Navigation commands can include what to wait for from the remote end,
but managing additional waits for clicks and other commands is now a local-end responsibility.

A typical navigation proceeds along these four events:
1. `navigationStarted`
2. `navigationCommitted`
3. `domContentLoaded` (corresponds to Document readiness state "interactive")
4. `load` (corresponds to Document readiness state "complete")

* A navigation fails if it does not commit and emits `navigationFailed`.
* A navigation aborts if it commits but stops loading before `load` and emits `navigationAborted`.
* A navigation that only changes the fragment emits `fragmentNavigated` without any other event.
* A history update (`pushState`, `replaceState`) is not a navigation. It emits `historyUpdated` and none of the four events.
* A `back` or `forward` to a page restored from the browser's back/forward cache emits no `navigationCommitted`, `domContentLoaded`, or `load`. A remote end can still emit `navigationStarted` for it.

Every event named above is emitted for a window and for any frame inside it, whatever caused it: a
navigation command, a click, a script, or a redirect. They are notifications: the remote end does
not wait for a reply, so a client cannot delay or change a navigation from one.

Each carries the URL, a timestamp, the browsing context it happened in, and the user context. All
but `historyUpdated` also carry the navigation's id, which is the same on every event of one
navigation. The browsing context is the window handle when the window's own document navigated, and
a different id when a frame did.

## Decisions

1. **Handlers can be added, removed, and cleared.** Handlers are reached through the navigation
   object (`driver.navigate`). Each family, "started", "finished", and "error", has an add, a
   remove, and a clear: `addStartedHandler`, `removeStartedHandler`, and
   `clearStartedHandlers`, with the equivalents for finished and error. `add` returns a handle
   object; `remove` takes that handle and unregisters exactly that handler; `clear` removes every
   handler in the family. The list of families is complete.
   - **Started** subscribes to `navigationStarted`.
   - **Finished** takes an optional `pageLoadStrategy` value and defaults to the value set in session capabilities,
     then subscribes to the event that matches it: `load` for `normal`, `domContentLoaded` for `eager`,
     and `navigationCommitted` for `none`.
   - **Error** subscribes to `navigationFailed` and `navigationAborted`.

```ruby
handle = navigate.add_started_handler { |nav| log(nav.url) }
navigate.remove_started_handler(handle)
navigate.clear_started_handlers

navigate.add_finished_handler(page_load_strategy: :eager) { |nav| log(nav.url) }
```

```java
var handle = navigate.addStartedHandler(nav -> log(nav.getUrl()));
navigate.removeStartedHandler(handle);
navigate.clearStartedHandlers();

navigate.addFinishedHandler(PageLoadStrategy.EAGER, nav -> log(nav.getUrl()));
```

2. **A handler is a callable that receives the navigation.** The value carries every field of the
   event payload. A field the event leaves out is absent on the value, not an empty string.
   Return values within the callable are ignored.

3. **An uncaught exception is logged, and does not affect the navigation.** All other handlers are
   still called and the session is unaffected.

4. **Handlers apply to every navigation in the session by default and can be scoped.** A handler
   registered without a scope applies to every window in every user context, including ones opened
   after it was registered. To narrow it, the user passes either a window handle or a user context,
   never both.

```ruby
navigate.add_finished_handler(window_handle: other_tab) { |nav| log(nav.url) }
navigate.add_finished_handler(user_context: isolated) { |nav| log(nav.url) }
```

```java
navigate.addFinishedHandler(otherTab, nav -> log(nav.getUrl()));
navigate.addFinishedHandler(isolated, nav -> log(nav.getUrl()));
```

## Considered options

- **Registration surface (decision 1).**
  - One handler family with the stage on its value. Rejected: the list is short and fixed, named
    handlers need no branching, and they match the request, response, and authentication handlers
    of [18279](18279-network-handler-behavior.md).
  - A family for each protocol event. Rejected: seven families, and the events are not the same on
    every remote end, so users would see the differences.
  - Methods directly on the driver. Rejected: the navigation object is where navigation already
    lives.
  - Call finished at every strategy. Rejected: a handler named finished would be called up to
    three times for one navigation.
  - Always call finished at `load`. Rejected: it ignores the strategy the user configured, and a
    session on `eager` would be told later than its own navigation commands return.
  - Take the protocol's names for the strategy (`interactive`, `complete`). Rejected: users already
    know the capability's names, and two vocabularies for one setting invite mistakes.
  - Separate handlers for a failed and an abandoned navigation. Rejected: remote ends do not all
    report the difference, so one of the two would not be called everywhere.
  - Name the error handler failed. Rejected: the protocol uses that word for one of the two cases.
  - Add, remove, and clear follow [18279](18279-network-handler-behavior.md) decision 1, which
    records the alternatives.
- **The navigation value (decision 2).**
  - Carry only the URL and the window. Rejected: a handler could not tell a frame from the page,
    or tie a finished or an error to the started it belongs to.
  - Return values follow [18279](18279-network-handler-behavior.md) decision 8.
- **Failure (decision 3).**
  - Surface an uncaught exception to the user, as network handlers do
    ([18279](18279-network-handler-behavior.md) decision 7). Rejected: a network handler blocks, so
    there is a request to fail and a caller to reach. A navigation handler has neither.
- **Context scoping (decision 4).**
  - The default scope and how to narrow it follow [18279](18279-network-handler-behavior.md)
    decision 11, which records the alternatives.
  - Leave out navigations inside frames. Rejected: a navigation that happens only in a frame, such
    as an embedded form, could not be observed, and narrowing to a frame already belongs in the
    callable.

## Consequences

- A test can react to a navigation it did not start with a navigation command, without polling.
- A page that redirects by script while it is loading calls the error handler for the navigation
  it abandoned, then started and finished for the new one.
- A finished handler added for `eager` or `none` can be called before an error handler for the
  same navigation.
- A page with frames calls a handler for the page and again for each frame that loads a document.
  A user who wants only the page compares the browsing context with the window handle.
- A change of fragment and a history update call none of the handlers.
- A `back` or `forward` to a page restored from the browser's back/forward cache calls no finished
  handler.
