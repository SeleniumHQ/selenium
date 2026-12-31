// Licensed to the Software Freedom Conservancy (SFC) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The SFC licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

/**
 * quiescence.ts
 *
 * Prototype of a proposed WebDriver BiDi `quiescence` module, implemented as a
 * preload script. Maintains a live pending-work ledger for the document and
 * exposes:
 *
 *   window.__quiescence.getBlockers()          -> Blocker[]
 *   window.__quiescence.isQuiet()              -> boolean
 *   window.__quiescence.awaitQuiet(opts)       -> Promise<{quiet, blockers, elapsedMs}>
 *   window.__quiescence.setPolicy(partial)     -> Policy   (remote-end annotations)
 *   window.__quiescence.markInert(handle)      -> boolean  (in-page cooperative annotation)
 *   window.__quiescence.onStateChanged(cb)     -> unsubscribe fn
 *
 * Blocker classes tracked in v0: timeout, interval, raf, fetch, fetch-body
 * (a started body read: json/text/arrayBuffer/blob/bytes/formData), xhr,
 * websocket, resource (outstanding subresource loads: images, media, frames,
 * objects, dynamically inserted scripts and stylesheets).
 * Observed-inertness is implemented for intervals and rAF loops: a periodic
 * task that completes N consecutive invocations with no DOM mutation, no
 * network dispatch, and no Web Storage write is reclassified as provisionally
 * inert; any later effectful invocation re-promotes it to a blocker.
 *
 * Known limitations (documented, not hidden — this is a spec prototype):
 *  - Effects performed *asynchronously* by a periodic callback (e.g. an
 *    interval that awaits then fetches) are attributed to the fetch blocker,
 *    not back to the interval's inertness score. A real implementation would
 *    use task attribution inside the browser.
 *  - A fetch body consumed as a stream (`res.body.getReader()`, `for await`,
 *    `pipeTo`) is not tracked: the fetch entry clears at headers and only
 *    the settle window covers the rest of the download.
 *  - Workers, MessageChannel, SSE, WebTransport, IndexedDB, and canvas-only
 *    rAF effects are not tracked in v0.
 *  - Promise reactions are not tracked (undecidable from script level without
 *    async-context hooks); microtasks drain within the settle window anyway.
 *  - Motion: an element driven by an infinite-iteration animation is reported
 *    actionable rather than waited on, because that wait provably cannot
 *    halt; the result carries `perpetualMotion` naming the animated node, and
 *    the interaction may land while the element is moving. Motion under
 *    0.5px (`stableEpsilonPx`) does not count as movement at all.
 *  - Resource tracking: loading="lazy" images are never tracked (they fetch
 *    on viewport proximity with no observable start edge); scripts and
 *    stylesheets already in flight at DOMContentLoaded, and cross-origin
 *    frames already loading at that point, are missed (no introspectable
 *    completion state, so tracking them could produce a never-settling
 *    entry); media settles at first renderable data or `suspend`, not full
 *    buffering.
 *  - Frames: viewport clipping and obstruction are checked in every ancestor
 *    document up to the first cross-origin one, which script cannot read.
 *    Past that point an overlay or a scrolled-away frame goes undetected, and
 *    the result lists `cross-origin-ancestor` in `unobservable` to say so.
 *    Frame offsets are border + padding; a transformed (scaled or rotated)
 *    frame is mapped by its bounding box only.
 *
 * Must run before any page script (BiDi script.addPreloadScript, or CDP
 * Page.addScriptToEvaluateOnNewDocument).
 */
export default function installQuiescence(global: any = globalThis): void {
  if (global.__quiescence) return; // idempotent

  // ---- Untracked native references (our own internals must not self-block) --
  const native = {
    setTimeout: global.setTimeout.bind(global),
    clearTimeout: global.clearTimeout.bind(global),
    setInterval: global.setInterval.bind(global),
    clearInterval: global.clearInterval.bind(global),
    requestAnimationFrame: global.requestAnimationFrame
      ? global.requestAnimationFrame.bind(global) : null,
    cancelAnimationFrame: global.cancelAnimationFrame
      ? global.cancelAnimationFrame.bind(global) : null,
    fetch: global.fetch ? global.fetch.bind(global) : null,
    WebSocket: global.WebSocket || null,
    // Bound now, not looked up per call: fake-timer libraries replace
    // window.Date, and a frozen clock would stop every settle window and
    // timeout check here from ever elapsing.
    now: Date.now.bind(Date),
  };

  // ---- Policy (remote-end annotation surface; mirrors quiescence.setPolicy) --
  const policy = {
    // Timers scheduled this far out are assumed to be session-keepalive style
    // work and do not block quiescence.
    inertTimeoutMinDelayMs: 10000,
    // Intervals at or above this period are inert by declaration.
    inertIntervalMinPeriodMs: 15000,
    // Consecutive effect-free invocations before a periodic task is
    // provisionally inert (observed inertness).
    quietInvocationsForInert: 3,
    // rAF chains longer than this are classified as animation loops and
    // become eligible for observed-inertness scoring.
    rafLoopChainThreshold: 60,
    // Regex source strings; matching fetch/XHR URLs never block (analytics
    // beacons, telemetry, etc.).
    ignoreUrlPatterns: [],
    // Whether an open WebSocket counts as a blocker.
    countOpenSockets: true,
    // Whether pending rAF counts at all (some suites only care about data).
    countRaf: true,
    // Whether outstanding subresource loads (img/media/iframe/object/script/
    // stylesheet) count as blockers.
    countResourceLoads: true,
    // Whether every quiet/busy transition is also written to console.debug.
    debugLog: false,
  };
  let compiledIgnores = [];
  function compileIgnores() {
    compiledIgnores = policy.ignoreUrlPatterns.map((s) => new RegExp(s));
  }
  function urlIgnored(url) {
    return compiledIgnores.some((re) => re.test(String(url)));
  }

  // ---- Ledger ---------------------------------------------------------------
  let nextId = 1;
  /** Map<ledgerId, entry> — entry: {id, type, meta, createdAt, inert, ignored} */
  const ledger = new Map();
  const listeners = new Set<(payload: any) => void>();
  let lastQuiet = null;
  let emitScheduled = false;

  function add(type, meta?, flags?) {
    const id = nextId++;
    ledger.set(id, {
      id, type, meta: meta || {},
      createdAt: native.now(),
      inert: !!(flags && flags.inert),
      ignored: !!(flags && flags.ignored),
    });
    scheduleEmit();
    return id;
  }
  function remove(id) {
    if (ledger.delete(id)) scheduleEmit();
  }
  function setInert(id, value) {
    const e = ledger.get(id);
    if (e && e.inert !== value) { e.inert = value; scheduleEmit(); }
  }

  function isBlocking(e) {
    if (e.ignored || e.inert) return false;
    switch (e.type) {
      case 'timeout':
        return e.meta.delay < policy.inertTimeoutMinDelayMs;
      case 'interval':
        return e.meta.period < policy.inertIntervalMinPeriodMs;
      case 'raf':
        return policy.countRaf;
      case 'websocket':
        return policy.countOpenSockets;
      case 'resource':
        return policy.countResourceLoads;
      default: // fetch, fetch-body, xhr
        return true;
    }
  }

  function getBlockers() {
    const out = [];
    for (const e of ledger.values()) {
      if (isBlocking(e)) {
        out.push({
          id: e.id, type: e.type, ageMs: native.now() - e.createdAt,
          ...e.meta,
        });
      }
    }
    return out;
  }
  function isQuiet() { return getBlockers().length === 0; }

  function scheduleEmit() {
    if (emitScheduled) return;
    emitScheduled = true;
    // Microtask coalescing so a burst of ledger churn emits one transition.
    Promise.resolve().then(() => {
      emitScheduled = false;
      const quiet = isQuiet();
      if (quiet !== lastQuiet) {
        lastQuiet = quiet;
        const payload = { quiet, blockers: quiet ? [] : getBlockers(), ts: native.now() };
        for (const cb of listeners) {
          try { cb(payload); } catch (err) { /* listener errors are not ours */ }
        }
        // Opt-in debug channel for remote ends without a BiDi channel wired
        // up; off by default because every transition would otherwise land in
        // the page console and in users' log.entryAdded handlers.
        if (policy.debugLog) {
          try {
            console.debug('[quiescence] stateChanged', JSON.stringify(payload));
          } catch (_) { /* ignore */ }
        }
      }
    });
  }

  // ---- Effect tracking for observed inertness -------------------------------
  // A single document-wide MutationObserver; takeRecords() lets us check
  // synchronously whether a callback mutated the DOM during its invocation.
  const effectFlags = { network: false, storage: false };
  let mutObs = null;
  function ensureObserver() {
    if (mutObs || !global.document || !global.MutationObserver) return;
    mutObs = new MutationObserver(() => {});
    // The document node, not documentElement: a preload can run before the
    // root element exists, and observing the document misses nothing then.
    mutObs.observe(global.document, {
      childList: true, subtree: true, attributes: true, characterData: true,
    });
  }
  if (global.document) {
    ensureObserver();
    global.document.addEventListener('DOMContentLoaded', ensureObserver, { once: true });
  }

  /**
   * Runs fn and reports to `record` whether it produced an observable effect
   * synchronously. Reported from `finally` rather than returned so an
   * exception from fn still propagates to the page's error handlers.
   */
  function runTracked(fn, thisArg, args, record) {
    ensureObserver();
    if (mutObs) mutObs.takeRecords(); // clear backlog
    effectFlags.network = false;
    effectFlags.storage = false;
    try {
      fn.apply(thisArg, args);
    } finally {
      const mutated = mutObs ? mutObs.takeRecords().length > 0 : true; // fail closed
      record(mutated || effectFlags.network || effectFlags.storage);
    }
  }

  // Storage writes count as observable effects.
  if (global.Storage && global.Storage.prototype) {
    for (const m of ['setItem', 'removeItem', 'clear']) {
      const orig = global.Storage.prototype[m];
      if (typeof orig === 'function') {
        global.Storage.prototype[m] = function (...a) {
          effectFlags.storage = true;
          return orig.apply(this, a);
        };
      }
    }
  }

  // ---- setTimeout / clearTimeout --------------------------------------------
  const timeoutLedgerByHandle = new Map();
  global.setTimeout = function (cb, delay, ...args) {
    const d = Number(delay) || 0;
    let ledgerId = null;
    const handle = native.setTimeout(function () {
      if (ledgerId !== null) remove(ledgerId);
      timeoutLedgerByHandle.delete(handle);
      if (typeof cb === 'function') cb.apply(this, args);
      else if (cb) (0, eval)(String(cb)); // string form, spec-compat
    }, d);
    ledgerId = add('timeout', { delay: d, source: 'setTimeout' });
    timeoutLedgerByHandle.set(handle, ledgerId);
    return handle;
  };
  // Timeouts and intervals share one list of active timers, so either clear
  // function cancels either kind; the ledger entry has to follow suit.
  function untrackTimer(handle) {
    for (const byHandle of [timeoutLedgerByHandle, intervalLedgerByHandle]) {
      const ledgerId = byHandle.get(handle);
      if (ledgerId !== undefined) { remove(ledgerId); byHandle.delete(handle); }
    }
  }
  global.clearTimeout = function (handle) {
    untrackTimer(handle);
    return native.clearTimeout(handle);
  };

  // ---- setInterval / clearInterval — with observed inertness ----------------
  const intervalLedgerByHandle = new Map();
  global.setInterval = function (cb, period, ...args) {
    const p = Number(period) || 0;
    const state = { quietStreak: 0, invocations: 0, ledgerId: null };
    function recordTick(effectful) {
      if (effectful) {
        state.quietStreak = 0;
        // Observed effects re-promote an interval unless it has been
        // cooperatively declared inert via markInert(); a declared annotation
        // is durable and must survive later effectful ticks.
        const entry = ledger.get(state.ledgerId);
        if (!(entry && entry.meta.declaredInert)) {
          setInert(state.ledgerId, false); // re-promote if it was inert
        }
      } else {
        state.quietStreak++;
        if (state.quietStreak >= policy.quietInvocationsForInert) {
          setInert(state.ledgerId, true); // provisionally inert
        }
      }
      const e = ledger.get(state.ledgerId);
      if (e) { e.meta.invocations = state.invocations; e.meta.quietStreak = state.quietStreak; }
    }
    const handle = native.setInterval(function () {
      state.invocations++;
      if (typeof cb === 'function') runTracked(cb, this, args, recordTick);
      else if (cb) { recordTick(true); (0, eval)(String(cb)); } // string form, spec-compat
      else recordTick(false);
    }, p);
    state.ledgerId = add('interval', {
      period: p, source: 'setInterval', invocations: 0, quietStreak: 0,
    });
    intervalLedgerByHandle.set(handle, state.ledgerId);
    return handle;
  };
  global.clearInterval = function (handle) {
    untrackTimer(handle);
    return native.clearInterval(handle);
  };

  // ---- requestAnimationFrame — chain detection + observed inertness ---------
  // A "chain" is a callback that schedules another rAF from within itself.
  // Each chain carries its own state, so a request made outside any frame
  // callback (a scroll handler, a framework scheduler) starts a new chain
  // instead of resetting a loop that is already running.
  let currentChain = null; // the chain whose frame callback is running
  const rafLedgerByHandle = new Map();
  if (native.requestAnimationFrame) {
    global.requestAnimationFrame = function (cb) {
      const chain = currentChain || { depth: 0, quietStreak: 0 };
      chain.depth++;

      let ledgerId = null;
      const handle = native.requestAnimationFrame(function (ts) {
        remove(ledgerId);
        rafLedgerByHandle.delete(handle);
        const outer = currentChain;
        currentChain = chain;
        try {
          if (chain.depth >= policy.rafLoopChainThreshold) {
            runTracked(cb, this, [ts], (effectful) => {
              if (effectful) chain.quietStreak = 0;
              else chain.quietStreak++;
            });
          } else {
            cb.call(this, ts);
          }
        } finally {
          currentChain = outer;
        }
      });
      const loopInert = chain.depth >= policy.rafLoopChainThreshold
        && chain.quietStreak >= policy.quietInvocationsForInert;
      ledgerId = add('raf', { chainDepth: chain.depth, source: 'requestAnimationFrame' },
        { inert: loopInert });
      rafLedgerByHandle.set(handle, ledgerId);
      return handle;
    };
    global.cancelAnimationFrame = function (handle) {
      const ledgerId = rafLedgerByHandle.get(handle);
      if (ledgerId !== undefined) { remove(ledgerId); rafLedgerByHandle.delete(handle); }
      return native.cancelAnimationFrame(handle);
    };
  }

  // ---- fetch -----------------------------------------------------------------
  // fetch() settles when headers arrive, not when the body has been read, so
  // a body read the page starts holds its own 'fetch-body' entry until it
  // finishes. Only reads that start are tracked: a response whose body is
  // never consumed must not block forever.
  const BODY_READERS = ['arrayBuffer', 'blob', 'bytes', 'formData', 'json', 'text'];
  function trackBodyReads(res, meta, flags) {
    for (const name of BODY_READERS) {
      const read = res[name];
      if (typeof read !== 'function') continue;
      res[name] = function (...a) {
        const ledgerId = add('fetch-body', meta, flags);
        let p;
        try {
          p = read.apply(this, a);
        } catch (err) {
          remove(ledgerId);
          throw err;
        }
        // Released a task later, so the page's own reactions to the body
        // have run before the entry clears.
        const release = () => native.setTimeout(() => remove(ledgerId), 0);
        p.then(release, release);
        return p;
      };
    }
    const clone = res.clone;
    if (typeof clone === 'function') {
      res.clone = function () { return trackBodyReads(clone.call(this), meta, flags); };
    }
    return res;
  }
  if (native.fetch) {
    global.fetch = function (input, init) {
      const url = (input && input.url) ? input.url : String(input);
      effectFlags.network = true;
      const ignored = urlIgnored(url);
      const ledgerId = add('fetch', { url }, { ignored });
      const p = native.fetch(input, init);
      // Registered before the page sees `p`, so the readers are wrapped
      // before any page reaction to the response runs.
      p.then((res) => {
        trackBodyReads(res, { url }, { ignored });
        remove(ledgerId);
      }, () => remove(ledgerId));
      return p;
    };
  }

  // ---- XMLHttpRequest ---------------------------------------------------------
  if (global.XMLHttpRequest) {
    const XHR = global.XMLHttpRequest;
    const origOpen = XHR.prototype.open;
    const origSend = XHR.prototype.send;
    XHR.prototype.open = function (method, url, ...rest) {
      this.__q_url = String(url);
      return origOpen.call(this, method, url, ...rest);
    };
    XHR.prototype.send = function (...a) {
      effectFlags.network = true;
      const ignored = urlIgnored(this.__q_url || '');
      const ledgerId = add('xhr', { url: this.__q_url || '' }, { ignored });
      this.addEventListener('loadend', () => remove(ledgerId), { once: true });
      try {
        return origSend.apply(this, a);
      } catch (err) {
        // A send that throws (before open(), or sent twice) never starts a
        // request, so no loadend will ever clear the entry.
        remove(ledgerId);
        throw err;
      }
    };
  }

  // ---- WebSocket ---------------------------------------------------------------
  const socketLedger = new WeakMap();
  if (native.WebSocket) {
    global.WebSocket = new Proxy(native.WebSocket, {
      construct(Target, args) {
        const ws = new Target(...args);
        effectFlags.network = true;
        const ledgerId = add('websocket', { url: String(args[0] || '') });
        socketLedger.set(ws, ledgerId);
        ws.addEventListener('close', () => remove(ledgerId), { once: true });
        const origSend = ws.send.bind(ws);
        ws.send = (...sa) => { effectFlags.network = true; return origSend(...sa); };
        return ws;
      },
    });
  }

  // ---- Subresource loading ---------------------------------------------------
  // Outstanding element-driven loads (img/media/iframe/object/script/
  // stylesheet) are ledger entries until their load/error (media: first
  // renderable data or suspend) events fire. Detection is edge-triggered:
  // insertions and src/href/data changes seen by the DOM observer, a
  // DOMContentLoaded sweep for parser-created elements still in flight, and a
  // src setter hook for detached loads (`new Image().src = ...` fetches
  // without ever entering the DOM).
  const RESOURCE_KIND_BY_TAG = {
    IMG: 'img', VIDEO: 'media', AUDIO: 'media', IFRAME: 'iframe',
    OBJECT: 'object', SCRIPT: 'script', LINK: 'stylesheet',
  };
  const RESOURCE_SELECTOR = 'img,video,audio,iframe,object,script[src],link[rel]';
  const MEDIA_SETTLE_EVENTS = ['loadeddata', 'suspend', 'error', 'abort', 'emptied'];
  const NETWORK_LOADING = 2;
  const resourceLedgerByEl = new WeakMap();
  // Script elements only ever fetch once (re-inserting a moved script does not
  // refetch), so each is tracked at most once to avoid a never-settling entry.
  const startedScripts = new WeakSet();
  function isStylesheetLink(el) {
    return el.relList ? el.relList.contains('stylesheet')
      : /(^|\s)stylesheet(\s|$)/i.test(el.rel || '');
  }
  // A script whose type is not JavaScript or a module (text/template,
  // text/x-handlebars, ...) is a data block the browser never fetches, and a
  // nomodule script is skipped by every module-capable browser. Neither fires
  // load or error, so tracking one would hold the ledger until timeout.
  const JS_MIME_TYPES = [
    'application/ecmascript', 'application/javascript', 'application/x-ecmascript',
    'application/x-javascript', 'text/ecmascript', 'text/javascript', 'text/javascript1.0',
    'text/javascript1.1', 'text/javascript1.2', 'text/javascript1.3', 'text/javascript1.4',
    'text/javascript1.5', 'text/jscript', 'text/livescript', 'text/x-ecmascript',
    'text/x-javascript',
  ];
  function scriptWillFetch(el) {
    if (el.noModule) return false;
    const type = (el.getAttribute('type') || '').trim().toLowerCase();
    return type === '' || type === 'module' || JS_MIME_TYPES.indexOf(type) !== -1;
  }
  function resourcePending(el, kind, atSweep) {
    switch (kind) {
      case 'img':
        return !!(el.getAttribute('src') || el.getAttribute('srcset'))
          && !el.complete && el.loading !== 'lazy';
      case 'media':
        return el.networkState === NETWORK_LOADING;
      case 'iframe':
        if (!el.getAttribute('src')) return false;
        if (atSweep) {
          // Only same-origin frames are introspectable at sweep time; a
          // cross-origin frame is skipped rather than risking an entry for
          // one that already finished (its load event will never re-fire).
          try {
            const doc = el.contentDocument;
            return !!doc && doc.readyState !== 'complete';
          } catch (_) { return false; }
        }
        return true; // edge-triggered: the load/error is still to come
      case 'script':
        if (atSweep || startedScripts.has(el)) return false;
        if (!el.getAttribute('src') || !el.isConnected) return false;
        if (!scriptWillFetch(el)) return false;
        startedScripts.add(el);
        return true;
      case 'stylesheet':
        return !atSweep && isStylesheetLink(el) && !!el.getAttribute('href')
          && el.isConnected && !el.sheet;
      case 'object':
        return !atSweep && !!el.getAttribute('data') && el.isConnected;
      default:
        return false;
    }
  }
  function trackResource(el, atSweep?) {
    if (!policy.countResourceLoads) return;
    const kind = el.tagName && RESOURCE_KIND_BY_TAG[el.tagName];
    if (!kind) return;
    // A src/href/data change aborts the previous load (its events may never
    // fire), so any prior entry for this element is retired first.
    const previous = resourceLedgerByEl.get(el);
    if (previous !== undefined) { remove(previous); resourceLedgerByEl.delete(el); }
    if (!resourcePending(el, kind, !!atSweep)) return;
    const url = String(el.currentSrc || el.src || el.href || el.data || '');
    const id = add('resource', { kind, url }, { ignored: urlIgnored(url) });
    resourceLedgerByEl.set(el, id);
    const settle = () => {
      if (resourceLedgerByEl.get(el) === id) resourceLedgerByEl.delete(el);
      remove(id);
    };
    const events = kind === 'media' ? MEDIA_SETTLE_EVENTS : ['load', 'error'];
    for (const ev of events) el.addEventListener(ev, settle, { once: true });
  }
  function scanRecordsForResources(records) {
    if (!policy.countResourceLoads) return;
    for (const rec of records) {
      if (rec.type === 'attributes') {
        const attr = rec.attributeName;
        const tag = rec.target.tagName;
        if (tag === 'SCRIPT') {
          // A script only ever fetches once, so a src change is ignored --
          // except the first src on a connected script inserted with neither
          // src nor text, which the browser has not started yet and now does.
          if (attr === 'src' && rec.oldValue === null && rec.target.text === '') {
            trackResource(rec.target);
          }
        } else if (attr === 'src' || attr === 'srcset' || attr === 'href' || attr === 'data'
            || (attr === 'rel' && tag === 'LINK') // becoming a stylesheet starts a load
            || (attr === 'loading' && tag === 'IMG')) { // lazy -> eager starts a load
          trackResource(rec.target);
        }
      } else if (rec.type === 'childList') {
        for (const node of rec.addedNodes) {
          if (node.nodeType !== 1) continue;
          if (RESOURCE_KIND_BY_TAG[node.tagName]) trackResource(node);
          if (node.querySelectorAll) {
            for (const el of node.querySelectorAll(RESOURCE_SELECTOR)) trackResource(el);
          }
        }
      }
    }
  }
  function sweepPendingResources() {
    if (!policy.countResourceLoads) return;
    const doc = global.document;
    if (!doc || !doc.querySelectorAll) return;
    // Only kinds whose "still loading" state is introspectable — a done
    // script/stylesheet is indistinguishable from a pending one after the
    // fact, and a stale entry would hold the ledger until timeout.
    for (const el of doc.querySelectorAll('img,video,audio,iframe')) trackResource(el, true);
  }
  if (global.document) {
    if (global.document.readyState === 'loading') {
      global.document.addEventListener('DOMContentLoaded', sweepPendingResources, { once: true });
    } else {
      sweepPendingResources();
    }
  }
  function hookSrcSetter(ctor) {
    if (!ctor || !ctor.prototype) return;
    const desc = Object.getOwnPropertyDescriptor(ctor.prototype, 'src');
    if (!desc || !desc.set || !desc.configurable) return;
    Object.defineProperty(ctor.prototype, 'src', {
      configurable: true,
      enumerable: desc.enumerable,
      get: desc.get,
      set(value) {
        desc.set.call(this, value);
        try { trackResource(this); } catch (_) { /* tracking must never break the page */ }
      },
    });
  }
  hookSrcSetter(global.HTMLImageElement);
  hookSrcSetter(global.HTMLMediaElement);
  // load() restarts a media element's fetch without touching any attribute
  // the observer sees. Resource selection runs asynchronously, so the load is
  // tracked when it actually starts.
  if (global.HTMLMediaElement && global.HTMLMediaElement.prototype.load) {
    const nativeLoad = global.HTMLMediaElement.prototype.load;
    // One shared handler: adding the same function again is a no-op, so
    // repeated load() calls that never reach loadstart cannot pile up
    // listeners. trackResource() retires any earlier entry for the element.
    const onMediaLoadStart = function (this: any) {
      try { trackResource(this); } catch (_) { /* tracking must never break the page */ }
    };
    global.HTMLMediaElement.prototype.load = function (...a) {
      try { this.addEventListener('loadstart', onMediaLoadStart); } catch (_) { /* ignore */ }
      return nativeLoad.apply(this, a);
    };
  }

  // ---- DOM mutation quiescence ----------------------------------------------
  // Backward-looking debounce: the DOM is "settled" when meaningful mutations
  // have stopped for a settle window. Uses its own observer — runTracked drains
  // mutObs synchronously via takeRecords(), which would steal records from an
  // async activity callback.
  const domPolicy = {
    settleMs: 100,
    timeoutMs: 10000,
    meaningfulAttributes: ['class', 'style', 'hidden', 'open', 'width', 'height', 'src', 'value'],
    ignoreAttributes: ['data-__webdriver_id', 'data-wd-inert'],
    quietCyclesForNoise: 4,
    cadenceCV: 0.3, // coeff. of variation below which a cadence is "regular"
    treatCssAnimationsAsActivity: true,
  };
  const domState = {
    buffer: [],                // ring of recent meaningful {ts, key, target}
    fingerprints: new Map(),   // key -> classification state
    inertNodes: new WeakSet(), // markDomInert targets (sticky)
    unobservable: [],          // {reason} for closed shadow roots / canvas, etc.
    lastMeaningfulTs: 0,
  };
  // A preload script runs before any page script, so the document is still
  // 'loading' when the ledger starts and nothing the page does is missed.
  // Installing any later -- the injection fallback, where preload
  // registration was unavailable -- means the work already in flight was
  // never seen, and "quiet" is then only evidence about the future. Record it
  // rather than let the report read as a clean bill of health.
  if (global.document && global.document.readyState !== 'loading') {
    domState.unobservable.push({ reason: 'late-install', ts: native.now() });
  }
  function stableTargetPath(node, maxDepth?) {
    maxDepth = maxDepth || 6;
    const parts = [];
    let n = node;
    while (n && n.nodeType && parts.length < maxDepth) {
      if (n.nodeType === 1) {
        let seg = n.tagName ? n.tagName.toLowerCase() : 'node';
        if (n.id) { parts.unshift(seg + '#' + n.id); break; }
        parts.unshift(seg);
        n = n.parentNode;
      } else {
        n = n.parentNode; // attribute text/comment change to owning element
      }
    }
    return parts.join('>') || 'document';
  }
  function fingerprint(rec) {
    const p = stableTargetPath(rec.target);
    if (rec.type === 'childList') return p + '|child';
    if (rec.type === 'attributes') return p + '|attr|' + rec.attributeName;
    return p + '|text';
  }
  function nodeInert(node) {
    // Composed ancestry, so an inert shadow host covers its shadow tree.
    for (let n = node; n; n = composedParent(n)) {
      if (domState.inertNodes.has(n)) return true;
      if (n.nodeType === 1 && n.hasAttribute && n.hasAttribute('data-wd-inert')) return true;
    }
    return false;
  }
  function isIgnoredAttr(rec) {
    return rec.type === 'attributes'
      && domPolicy.ignoreAttributes.indexOf(rec.attributeName) !== -1;
  }
  function isMeaningful(rec, fp) {
    if (nodeInert(rec.target)) return false;
    if (fp && fp.classifiedNoise) return false;
    switch (rec.type) {
      case 'childList':
        return (rec.addedNodes.length + rec.removedNodes.length) > 0;
      case 'characterData':
        return true;
      case 'attributes':
        return !isIgnoredAttr(rec)
          && domPolicy.meaningfulAttributes.indexOf(rec.attributeName) !== -1;
      default:
        return false;
    }
  }
  function _mean(a) { return a.reduce((s, x) => s + x, 0) / a.length; }
  function _cv(a) {
    if (a.length < 2) return Infinity;
    const m = _mean(a);
    if (m <= 0) return Infinity;
    const variance = _mean(a.map((x) => (x - m) * (x - m)));
    return Math.sqrt(variance) / m;
  }
  function hasElement(nodes) {
    for (let i = 0; i < nodes.length; i++) if (nodes[i].nodeType === 1) return true;
    return false;
  }
  function updateFingerprint(key, rec, now) {
    let fp = domState.fingerprints.get(key);
    if (!fp) {
      fp = {
        count: 0, lastTs: 0, intervals: [], valueOnly: true,
        structuralSeen: false, classifiedNoise: false, lastTarget: null,
      };
      domState.fingerprints.set(key, fp);
    }
    if (fp.lastTs) { fp.intervals.push(now - fp.lastTs); if (fp.intervals.length > 12) fp.intervals.shift(); }
    fp.lastTs = now; fp.count++; fp.lastTarget = rec.target;
    // Structural: the node count changes, or an element (not just a text
    // node, as textContent swaps) comes or goes -- swapping one element for
    // another at a steady cadence is a re-render, not a ticking value.
    if (rec.type === 'childList'
        && (rec.addedNodes.length !== rec.removedNodes.length
          || hasElement(rec.addedNodes) || hasElement(rec.removedNodes))) {
      fp.valueOnly = false; fp.structuralSeen = true; fp.classifiedNoise = false; // re-promote
    }
    // Noise is a claim about a regular cadence; once the cadence breaks, the
    // target's updates count again until it settles back into a rhythm.
    if (fp.classifiedNoise && _cv(fp.intervals) > domPolicy.cadenceCV) {
      fp.classifiedNoise = false;
    }
    // Observed inertness: value-only churn on a regular cadence is periodic
    // noise (a clock, a counter) and stops counting against quiescence.
    if (fp.valueOnly && !fp.structuralSeen
        && fp.count >= domPolicy.quietCyclesForNoise
        && _cv(fp.intervals) <= domPolicy.cadenceCV) {
      fp.classifiedNoise = true;
    }
    return fp;
  }
  let domObs = null;
  function ensureDomObserver() {
    if (domObs || !global.document || !global.MutationObserver) return;
    domObs = new MutationObserver((records) => {
      scanRecordsForResources(records);
      const now = native.now();
      let meaningful = false;
      for (const rec of records) {
        const key = fingerprint(rec);
        const fp = updateFingerprint(key, rec, now);
        if (isMeaningful(rec, fp)) {
          meaningful = true;
          domState.buffer.push({ ts: now, key, target: rec.target });
          if (domState.buffer.length > 512) domState.buffer.shift();
        }
      }
      if (meaningful) { domState.lastMeaningfulTs = now; scheduleEmit(); }
    });
    // The document node, for the same reason as ensureObserver().
    domObs.observe(global.document, {
      childList: true, subtree: true, attributes: true,
      characterData: true, attributeOldValue: true, characterDataOldValue: true,
    });
  }
  if (global.document) {
    ensureDomObserver();
    global.document.addEventListener('DOMContentLoaded', ensureDomObserver, { once: true });
  }

  // MutationObserver does not pierce shadow boundaries. Hook attachShadow so
  // open roots are observed too; closed roots are opaque and recorded as
  // unobservable rather than silently treated as quiet.
  if (global.Element && global.Element.prototype && global.Element.prototype.attachShadow) {
    const nativeAttachShadow = global.Element.prototype.attachShadow;
    global.Element.prototype.attachShadow = function (init) {
      const shadow = nativeAttachShadow.call(this, init);
      try {
        if (init && init.mode === 'open') {
          ensureDomObserver();
          if (domObs) {
            domObs.observe(shadow, {
              childList: true, subtree: true, attributes: true,
              characterData: true, attributeOldValue: true, characterDataOldValue: true,
            });
          }
        } else {
          domState.unobservable.push({ reason: 'closed-shadow', ts: native.now() });
        }
      } catch (_) { /* ignore */ }
      return shadow;
    };
  }

  // CSS animation activity source. MutationObserver is blind to
  // animations/transitions (they live at the style/compositor layer), so a
  // running animation is treated as activity — except infinite-iteration ones,
  // which are periodic noise (spinners) rather than settling work.
  function animationsActive(root) {
    try {
      if (!global.document || !global.document.getAnimations) return false;
      const anims = global.document.getAnimations({ subtree: true });
      for (const a of anims) {
        if (a.playState !== 'running') continue;
        const target = a.effect && a.effect.target;
        if (!target || nodeInert(target)) continue;
        if (root && !withinRoot(target, root)) continue;
        const timing = a.effect.getTiming ? a.effect.getTiming() : {};
        if (timing.iterations === Infinity) continue; // spinner-style noise
        return true;
      }
    } catch (_) { /* getAnimations unsupported */ }
    return false;
  }

  function resolveRoot(root) {
    if (!root) return null;
    return typeof root === 'string'
      ? (global.document && global.document.querySelector(root))
      : root;
  }
  function withinRoot(node, root) {
    if (!root) return true;
    // Plain containment covers a ShadowRoot scope (composed ancestry steps
    // from its children straight to the host); composed containment covers
    // a shadow host scope, whose shadow tree contains() cannot see.
    return !!node && ((root.contains && root.contains(node)) || composedContains(root, node));
  }
  function domLastMeaningfulTs(root) {
    if (!root) return domState.lastMeaningfulTs;
    for (let i = domState.buffer.length - 1; i >= 0; i--) {
      const e = domState.buffer[i];
      if (withinRoot(e.target, root) && !nodeInert(e.target)) return e.ts;
    }
    return 0;
  }

  function getActiveRegions(root) {
    const scope = resolveRoot(root);
    const now = native.now();
    const out = [];
    for (const [key, fp] of domState.fingerprints) {
      if (fp.classifiedNoise) continue;
      if ((now - fp.lastTs) > domPolicy.settleMs) continue; // not currently active
      if (scope && !withinRoot(fp.lastTarget, scope)) continue;
      out.push({ key, lastAgeMs: now - fp.lastTs, count: fp.count });
    }
    return out;
  }

  function awaitDomSettled(opts) {
    const o = opts || {};
    const settleMs = o.settleMs != null ? o.settleMs : domPolicy.settleMs;
    const timeoutMs = o.timeoutMs != null ? o.timeoutMs : domPolicy.timeoutMs;
    const requirePendingQuiet = o.requirePendingQuiet !== false;
    // A scope that resolves to nothing must not widen to the whole document:
    // the wait holds until the root exists (it may render later) and, if it
    // never does, says so instead of reporting on unrelated regions.
    const scoped = o.root != null;
    let root = resolveRoot(o.root);
    const started = native.now();
    let windowStart = started;
    // Fixed-cadence poll rather than event-driven re-arm: a mutation outside a
    // scoped `root` must not reset that root's settle window.
    const pollMs = Math.min(settleMs, 50);
    ensureDomObserver();
    return new Promise<any>((resolve) => {
      let pollHandle = null;
      let deadlineHandle = null;
      function settledNow() {
        if (scoped && !root) {
          root = resolveRoot(o.root);
          if (root) windowStart = native.now(); // observe it for a full window
          return false;
        }
        // Observe for at least one settle window before declaring settled, so
        // churn that begins just after the call is not missed.
        return (native.now() - windowStart) >= settleMs
          && (native.now() - domLastMeaningfulTs(root)) >= settleMs
          && (!requirePendingQuiet || isQuiet())
          && !(domPolicy.treatCssAnimationsAsActivity && animationsActive(root));
      }
      function finish(settled) {
        native.clearTimeout(pollHandle);
        native.clearTimeout(deadlineHandle);
        const missing = scoped && !root;
        const unobservable = domState.unobservable.slice();
        if (missing) unobservable.push({ reason: 'root-not-found', root: String(o.root) });
        resolve({
          settled,
          elapsedMs: native.now() - started,
          activeRegions: settled || missing ? [] : getActiveRegions(root),
          lastMutationAgeMs: missing ? null : native.now() - domLastMeaningfulTs(root),
          unobservable,
        });
      }
      function poll() {
        if (settledNow()) { finish(true); return; }
        pollHandle = native.setTimeout(poll, pollMs);
      }
      deadlineHandle = native.setTimeout(() => finish(false), timeoutMs);
      // Defer the first check so the async MutationObserver has flushed any
      // just-issued records (microtasks run before this timer fires).
      pollHandle = native.setTimeout(poll, pollMs);
    });
  }

  // ---- Element actionability -------------------------------------------------
  // Complements the region-level oracle above with an element-level question:
  // is *this* element safe to act on (visible, enabled, editable, in view, not
  // obstructed, not moving)? Built natively rather than vendored — see
  // .local/plans/acquiescence-gap-analysis.md. Semantics are ported from (not
  // imported from — that atom is Closure-style) javascript/atoms/dom.js's
  // bot.dom.isShown/isEnabled/isEditable, kept in parity with is_displayed()/
  // is_enabled(), extended with what that atom lacks: contenteditable/
  // aria-readonly, checked/indeterminate, and in-viewport clipping.
  function composedParent(node) {
    if (node.nodeType === 11 && node.host) return node.host; // a shadow root itself
    if (node.assignedSlot) return node.assignedSlot;
    const parent = node.parentNode;
    if (parent && parent.nodeType === 11 && parent.host) return parent.host; // shadow root
    return parent;
  }
  function hiddenByDetails(el) {
    let child = null;
    let node = el;
    while (node) {
      if (node.tagName === 'DETAILS' && !node.open) {
        const summary = node.querySelector && node.querySelector('summary');
        const insideSummary = summary && (summary === child || (child && summary.contains && summary.contains(child)));
        if (!insideSummary) return true;
      }
      child = node;
      node = composedParent(node);
    }
    return false;
  }
  function isShown(el) {
    if (!el || el.nodeType !== 1) return false;
    if (el.tagName === 'OPTION' || el.tagName === 'OPTGROUP') {
      const select = el.closest && el.closest('select');
      if (select) return isShown(select);
    }
    if (hiddenByDetails(el)) return false;
    const ownStyle = global.getComputedStyle(el);
    if (ownStyle.visibility === 'hidden' || ownStyle.visibility === 'collapse') return false;
    let node = el;
    while (node && node.nodeType === 1) {
      const cs = node === el ? ownStyle : global.getComputedStyle(node);
      if (cs.display === 'none') return false;
      if (cs.contentVisibility === 'hidden') return false;
      if (parseFloat(cs.opacity) === 0) return false;
      node = composedParent(node);
    }
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return false;
    node = composedParent(el);
    while (node && node.nodeType === 1) {
      const cs = global.getComputedStyle(node);
      if (!generatesNoBox(cs) && clipsOverflow(cs)) {
        const ar = node.getBoundingClientRect();
        if (rect.right <= ar.left || rect.left >= ar.right
            || rect.bottom <= ar.top || rect.top >= ar.bottom) {
          return false;
        }
      }
      node = composedParent(node);
    }
    return true;
  }
  /**
   * `display: contents` generates no box, so overflow does not apply to it and
   * it cannot clip its children -- but it still reports a computed overflow
   * and a 0x0 border box, which would clip everything inside it to nothing.
   */
  function generatesNoBox(cs) {
    return cs.display === 'contents';
  }
  function ariaDisabled(el) {
    for (let n = el; n && n.nodeType === 1; n = composedParent(n)) {
      const v = n.getAttribute && n.getAttribute('aria-disabled');
      if (v === 'true') return true;
      if (v === 'false') return false;
    }
    return false;
  }
  function isEnabled(el) {
    if (!el || el.nodeType !== 1) return true;
    if (ariaDisabled(el)) return false;
    const formTags = ['BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'OPTION', 'OPTGROUP', 'FIELDSET'];
    if (formTags.indexOf(el.tagName) === -1) return true;
    if (el.disabled) return false;
    let node = composedParent(el);
    while (node && node.nodeType === 1) {
      if (node.tagName === 'FIELDSET' && node.disabled) {
        // The first <legend> child of a disabled fieldset is exempt from
        // the disabling (HTML spec: form controls inside it stay enabled).
        const legend = node.querySelector && node.querySelector(':scope > legend');
        if (!(legend && legend.contains(el))) return false;
      } else if ((node.tagName === 'OPTGROUP' || node.tagName === 'SELECT') && node.disabled) {
        return false;
      }
      node = composedParent(node);
    }
    return true;
  }
  function ariaReadonly(el) {
    let node = el;
    while (node && node.nodeType === 1) {
      const v = node.getAttribute && node.getAttribute('aria-readonly');
      if (v != null) return v === 'true';
      node = composedParent(node);
    }
    return false;
  }
  // Same list as bot.dom.TEXTUAL_INPUT_TYPES_ (javascript/atoms/dom.js): a
  // checkbox or submit input is enabled but cannot take typed text.
  const TEXTUAL_INPUT_TYPES = ['text', 'search', 'tel', 'url', 'email', 'password', 'number'];
  function isEditable(el) {
    if (!el || el.nodeType !== 1) return false;
    if (el.tagName === 'INPUT' && TEXTUAL_INPUT_TYPES.indexOf(String(el.type).toLowerCase()) === -1) {
      return false;
    }
    if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
      return !el.readOnly && isEnabled(el);
    }
    if (el.isContentEditable) {
      return !ariaReadonly(el);
    }
    return false;
  }
  function readChecked(el) {
    if (!el || el.nodeType !== 1) return null;
    const type = (el.getAttribute && el.getAttribute('type') || '').toLowerCase();
    if (el.tagName === 'INPUT' && (type === 'checkbox' || type === 'radio')) return !!el.checked;
    const role = el.getAttribute && el.getAttribute('role');
    const checkableRoles = ['checkbox', 'switch', 'radio', 'menuitemcheckbox', 'menuitemradio'];
    if (role && checkableRoles.indexOf(role) !== -1) {
      const v = el.getAttribute('aria-checked');
      if (v === 'true') return true;
      if (v === 'mixed') return null;
      return false;
    }
    return null;
  }
  function rectIntersect(a, b) {
    const left = Math.max(a.left, b.left);
    const top = Math.max(a.top, b.top);
    const right = Math.min(a.right, b.right);
    const bottom = Math.min(a.bottom, b.bottom);
    if (right <= left || bottom <= top) return null;
    return { left, top, right, bottom };
  }
  // `clip` cuts content off like `hidden` but without a scroll container, so
  // a clipped-away control cannot be scrolled back into view either.
  function clipsOverflow(cs) {
    return [cs.overflow, cs.overflowX, cs.overflowY].some((v) => v === 'hidden' || v === 'clip');
  }
  function isClippingAncestor(cs) {
    if (generatesNoBox(cs)) return false;
    return clipsOverflow(cs)
      || cs.overflow === 'auto' || cs.overflow === 'scroll'
      || cs.overflowX === 'auto' || cs.overflowX === 'scroll'
      || cs.overflowY === 'auto' || cs.overflowY === 'scroll';
  }
  /**
   * Frame elements from `win` up to the top-level document. A user sees the
   * top-level page, so "in view" and "unobstructed" only hold if they hold in
   * every ancestor. A cross-origin (or opaque-origin) parent hides
   * `frameElement`; the walk stops there and says so, rather than treating
   * the unread ancestors as clear.
   */
  function ancestorFrames(win) {
    const frames = [];
    let w = win;
    while (w.parent && w.parent !== w) {
      let frameEl = null;
      try { frameEl = w.frameElement; } catch (_) { /* cross-origin parent */ }
      if (!frameEl) return { frames, crossOrigin: true };
      frames.push(frameEl);
      w = w.parent;
    }
    return { frames, crossOrigin: false };
  }
  /** Where the frame's viewport starts, in its parent document's coordinates. */
  function frameContentOrigin(frameEl) {
    const r = frameEl.getBoundingClientRect();
    const cs = frameEl.ownerDocument.defaultView.getComputedStyle(frameEl);
    return {
      x: r.left + frameEl.clientLeft + (parseFloat(cs.paddingLeft) || 0),
      y: r.top + frameEl.clientTop + (parseFloat(cs.paddingTop) || 0),
    };
  }
  function translateBox(box, dx, dy) {
    return { left: box.left + dx, top: box.top + dy, right: box.right + dx, bottom: box.bottom + dy };
  }
  /** Clips `box` to `win`'s viewport and every clipping ancestor from `node` up. */
  function clipInDocument(box, node, win) {
    box = rectIntersect(box, { left: 0, top: 0, right: win.innerWidth, bottom: win.innerHeight });
    while (box && node && node.nodeType === 1) {
      if (isClippingAncestor(win.getComputedStyle(node))) {
        const ar = node.getBoundingClientRect();
        box = rectIntersect(box, { left: ar.left, top: ar.top, right: ar.right, bottom: ar.bottom });
      }
      node = composedParent(node);
    }
    return box;
  }
  function visibleRectOf(el) {
    if (!isShown(el)) return null;
    const rect = el.getBoundingClientRect();
    let box = clipInDocument(
      { left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom }, composedParent(el), global);
    // Clip again in each ancestor document's coordinates, then map back.
    let dx = 0;
    let dy = 0;
    for (const frameEl of ancestorFrames(global).frames) {
      if (!box) return null;
      const origin = frameContentOrigin(frameEl);
      dx += origin.x;
      dy += origin.y;
      box = clipInDocument(
        translateBox(box, origin.x, origin.y), composedParent(frameEl), frameEl.ownerDocument.defaultView);
    }
    if (!box) return null;
    box = translateBox(box, -dx, -dy);
    return { x: box.left, y: box.top, width: box.right - box.left, height: box.bottom - box.top };
  }
  function rectOf(el) {
    const r = el.getBoundingClientRect();
    return { x: r.x, y: r.y, width: r.width, height: r.height };
  }
  // Below this, the element has not moved in any sense a user could act on:
  // sub-pixel drift comes from fractional layout and compositor rounding, and
  // demanding exact equality turns it into permanent instability.
  const STABLE_EPSILON_PX = 0.5;
  function rectsEqual(a, b, epsilonPx) {
    const e = epsilonPx == null ? STABLE_EPSILON_PX : epsilonPx;
    return Math.abs(a.x - b.x) <= e && Math.abs(a.y - b.y) <= e
      && Math.abs(a.width - b.width) <= e && Math.abs(a.height - b.height) <= e;
  }
  /**
   * Samples `el`'s bounding rect across `opts.frames` (default 2)
   * requestAnimationFrame callbacks; unstable if it moves by more than
   * `opts.epsilonPx`. Independent of `animationsActive()` (region-level,
   * tracked-animation only): a CSS-transition or JS-driven transform can move
   * an element with no DOM mutation and no animation the region oracle
   * classifies as "running".
   */
  function isStable(el, opts) {
    const o = opts || {};
    const frames = o.frames || 2;
    return new Promise<any>((resolve) => {
      if (!native.requestAnimationFrame) { resolve(true); return; }
      const rects = [rectOf(el)];
      function sample(remaining) {
        if (remaining <= 0) {
          for (let i = 1; i < rects.length; i++) {
            if (!rectsEqual(rects[0], rects[i], o.epsilonPx)) { resolve(false); return; }
          }
          resolve(true);
          return;
        }
        native.requestAnimationFrame(() => {
          rects.push(rectOf(el));
          sample(remaining - 1);
        });
      }
      sample(frames);
    });
  }
  /**
   * An animation with infinite iterations driving `el` (or a composed
   * ancestor) means the rect provably never stops changing. Waiting for
   * stability cannot halt, so the wait would spend its whole budget and then
   * fail an element that was interactable the entire time -- a false "not
   * ready" is a worse failure than acting a frame early. Returns a preview of
   * the animated node so the caller can report *why* it stopped asking, since
   * this is the region oracle's spinner-noise rule applied to one element.
   */
  function perpetualMotionSource(el) {
    try {
      if (!global.document || !global.document.getAnimations) return null;
      for (const a of global.document.getAnimations()) {
        if (a.playState !== 'running') continue;
        const timing = a.effect && a.effect.getTiming ? a.effect.getTiming() : null;
        if (!timing || timing.iterations !== Infinity) continue;
        const target = a.effect.target;
        if (!target || !composedContains(target, el)) continue;
        return nodePreview(target);
      }
    } catch (_) { /* getAnimations unsupported */ }
    return null;
  }
  function nodePreview(el) {
    if (!el || el.nodeType !== 1) return '';
    let s = el.tagName.toLowerCase();
    if (el.id) return s + '#' + el.id;
    if (typeof el.className === 'string' && el.className.trim()) {
      const cls = el.className.trim().split(/\s+/).slice(0, 2).join('.');
      if (cls) s += '.' + cls;
    }
    return s;
  }
  /** Composed-tree containment: does `a` (composed-)contain `b`, inclusive? */
  function composedContains(a, b) {
    for (let n = b; n; n = composedParent(n)) {
      if (n === a) return true;
    }
    return false;
  }
  /**
   * Interaction point + obstruction (hit-test). No vendored registry needed:
   * `document.elementsFromPoint()` already performs a composed hit test that
   * pierces open shadow trees. Closed shadow targets are an out-of-scope,
   * documented limitation (same posture as the DOM-mutation observer's
   * closed-shadow handling).
   *
   * In a frame, the same point is hit-tested again in every readable ancestor
   * document, where the frame element itself must be what is hit: an overlay
   * in the parent intercepts the click even though the frame's own document
   * cannot see it.
   */
  function interactionPoint(el) {
    const ancestry = ancestorFrames(global);
    const unobservable = ancestry.crossOrigin ? ['cross-origin-ancestor'] : [];
    const rect = visibleRectOf(el);
    if (!rect) return { point: null, obstructedBy: null, reason: 'notinview', unobservable };
    const point = { x: rect.x + rect.width / 2, y: rect.y + rect.height / 2 };
    let blocker = obstructionAt(global.document, point.x, point.y, el, unobservable);
    let x = point.x;
    let y = point.y;
    for (let i = 0; !blocker && i < ancestry.frames.length; i++) {
      const frameEl = ancestry.frames[i];
      const origin = frameContentOrigin(frameEl);
      x += origin.x;
      y += origin.y;
      blocker = obstructionAt(frameEl.ownerDocument, x, y, frameEl, unobservable);
    }
    if (!blocker) return { point, obstructedBy: null, reason: null, unobservable };
    return { point, obstructedBy: nodePreview(blocker), reason: 'obstructed', unobservable };
  }
  /**
   * The element a click at (x, y) actually lands on. The document-level hit
   * test retargets into shadow trees as their host, so it descends through
   * open shadow roots to the innermost hit; closed roots stop at the host.
   */
  function deepHitAt(doc, x, y) {
    let hit = doc.elementsFromPoint(x, y)[0];
    while (hit && hit.shadowRoot && hit.shadowRoot.elementsFromPoint) {
      const inner = hit.shadowRoot.elementsFromPoint(x, y)[0];
      if (!inner || inner === hit) break;
      hit = inner;
    }
    return hit;
  }
  function obstructionAt(doc, x, y, target, unobservable) {
    if (!doc.elementsFromPoint) return null;
    const top = deepHitAt(doc, x, y);
    // Only the target or something inside it receives the click. An ancestor
    // hit there means the target itself is not hit-testable (pointer-events:
    // none, clipped away), and the click would land on that ancestor.
    if (!top || composedContains(target, top)) return null;
    // Unless the descent stopped at a closed shadow host above the target:
    // script cannot hit-test inside a closed root, so this point is
    // unchecked, not obstructed by the target's own host.
    if (composedContains(top, target) && insideClosedShadowOf(top, target)) {
      if (unobservable.indexOf('closed-shadow') === -1) unobservable.push('closed-shadow');
      return null;
    }
    return top;
  }
  function insideClosedShadowOf(host, node) {
    for (let root = node.getRootNode ? node.getRootNode() : null;
      root && root.nodeType === 11 && root.host;
      root = root.host.getRootNode()) {
      if (root.mode === 'closed' && composedContains(host, root.host)) return true;
    }
    return false;
  }
  const INTERACTION_BACKOFF_MS = [0, 0, 20, 50, 100, 100, 500];
  const SCROLL_RETRY_MS = 250;
  function reasonFor(state, hit) {
    const preview = nodePreview(state.el);
    if (!state.visible) return 'not visible: ' + preview;
    if (state.requiresEnabled && !state.enabled) return 'not enabled: ' + preview;
    if (hit.reason === 'obstructed') return 'obstructed by ' + hit.obstructedBy;
    if (!state.inViewport) return 'not in viewport: ' + preview;
    if (state.requiresEditable && !state.editable) return 'not editable: ' + preview;
    return 'not stable: ' + preview;
  }
  /**
   * Polls (backoff, not a fixed interval) element state + hit-testing +
   * stability until `el` is safe to act on, auto-scrolling into view once if
   * it starts out of viewport. On timeout, `reason` is a short diagnostic
   * (not a full nodePreviewer-style report — see the gap analysis).
   */
  function waitForInteractionReady(el, opts) {
    const o = opts || {};
    const interaction = o.interaction || 'click';
    const timeoutMs = o.timeoutMs != null ? o.timeoutMs : 10000;
    const autoScroll = o.autoScroll !== false;
    const requiresEditable = interaction === 'type' || interaction === 'clear';
    // drop/screenshot act on the element regardless of its enabled state.
    const requiresEnabled = interaction !== 'drop' && interaction !== 'screenshot';
    const requireStable = o.requireStable !== false;
    const started = native.now();
    return new Promise<any>((resolve) => {
      let attempt = 0;
      let lastScrollAt = 0;
      let unobservable = [];
      function done(ready, point, reason, perpetualMotion?) {
        resolve({
          ready,
          interactionPoint: point,
          reason: reason || null,
          perpetualMotion: perpetualMotion || null,
          unobservable,
          elapsedMs: native.now() - started,
        });
      }
      function evaluate() {
        const state: any = elementState(el);
        state.el = el;
        state.requiresEditable = requiresEditable;
        state.requiresEnabled = requiresEnabled;
        const hit = interactionPoint(el);
        const ready = state.visible && (!requiresEnabled || state.enabled)
          && (!requiresEditable || state.editable)
          && !hit.obstructedBy && state.inViewport;
        return { state, hit, ready };
      }
      function tick() {
        const { state, hit, ready } = evaluate();
        unobservable = hit.unobservable;
        // Retried, not one-shot: a layout that restores its own scroll
        // position puts the element straight back out of view, and one scroll
        // then buys nothing. The cooldown keeps this from fighting a smooth
        // scroll still in progress, or a scroll-jacking page, every tick.
        if (hit.reason === 'notinview' && autoScroll
            && (native.now() - lastScrollAt) >= SCROLL_RETRY_MS) {
          lastScrollAt = native.now();
          try { el.scrollIntoView({ block: 'nearest', inline: 'nearest' }); } catch (_) { /* ignore */ }
        }
        if (ready) {
          if (!requireStable) { done(true, hit.point, null); return; }
          // Stability is sampled over animation frames, which a throttled or
          // hidden document may never deliver: the timeout still holds.
          let answered = false;
          const remaining = Math.max(0, timeoutMs - (native.now() - started));
          const deadline = native.setTimeout(() => {
            if (answered) return;
            answered = true;
            done(false, hit.point, reasonFor(state, hit));
          }, remaining);
          isStable(el, { epsilonPx: o.stableEpsilonPx }).then((stable) => {
            if (answered) return;
            answered = true;
            native.clearTimeout(deadline);
            const perpetual = stable ? null : perpetualMotionSource(el);
            if (!stable && !perpetual) { armNext(state, hit); return; }
            // The checks above ran before those frames; an overlay or a
            // disabled state could have arrived since, so ask again.
            const now = evaluate();
            if (now.ready) { done(true, now.hit.point, null, perpetual); return; }
            armNext(now.state, now.hit);
          });
          return;
        }
        armNext(state, hit);
      }
      function armNext(state, hit) {
        if (native.now() - started >= timeoutMs) {
          done(false, hit.point, reasonFor(state, hit));
          return;
        }
        const delay = INTERACTION_BACKOFF_MS[Math.min(attempt++, INTERACTION_BACKOFF_MS.length - 1)];
        native.setTimeout(tick, delay);
      }
      tick();
    });
  }
  function unsettledReason(dom) {
    const parts = [];
    const types = Array.from(new Set(getBlockers().map((b) => b.type)));
    if (types.length) parts.push('pending ' + types.join(', '));
    if (dom.activeRegions && dom.activeRegions.length) {
      parts.push(dom.activeRegions.length + ' mutating region(s)');
    }
    return parts.length ? parts.join('; ') : 'cause not observable';
  }
  /**
   * "Safe to act on X" = element-ready. Settledness is deliberately *not* on
   * this path: an application that long-polls or animates continuously never
   * settles, so composing it in would make every interaction pay the settle
   * timeout for a signal that says nothing about this element. Actionability
   * does not depend on settledness and is not derived from it.
   *
   * `opts.settled` opts into settle-then-act for a caller that knows the page
   * does quiesce — a slow re-render after a click, say. Failing to settle is
   * then reported, not silently stepped over: proceeding would spend the whole
   * budget and still act on a page that is visibly still working.
   */
  function waitUntilActionable(el, opts) {
    const o = opts || {};
    const timeoutMs = o.timeoutMs != null ? o.timeoutMs : 10000;
    const started = native.now();
    const elapsed = () => native.now() - started;
    if (!o.settled) return waitForInteractionReady(el, Object.assign({}, o, { timeoutMs }));
    return awaitDomSettled({ root: o.root, timeoutMs }).then((dom) => {
      if (!dom.settled) {
        return {
          ready: false,
          interactionPoint: null,
          reason: 'did not settle: ' + unsettledReason(dom),
        };
      }
      return waitForInteractionReady(
        el, Object.assign({}, o, { timeoutMs: Math.max(0, timeoutMs - elapsed()) }));
    }).then((result) => Object.assign({}, result, { elapsedMs: elapsed() }));
  }
  function elementState(el) {
    const rect = visibleRectOf(el);
    return {
      visible: isShown(el),
      enabled: isEnabled(el),
      editable: isEditable(el),
      checked: readChecked(el),
      indeterminate: !!el.indeterminate,
      inViewport: !!rect,
      visibleRect: rect,
    };
  }

  // ---- Public API ----------------------------------------------------------------
  function awaitQuiet(opts) {
    const o = opts || {};
    const timeoutMs = o.timeoutMs != null ? o.timeoutMs : 10000;
    const settleMs = o.settleMs != null ? o.settleMs : 75;
    const started = native.now();
    const pending = new Promise<any>((resolve) => {
      let settleHandle = null;
      let deadlineHandle = null;
      let unsub = null;
      const finish = (quiet) => {
        if (unsub) unsub();
        native.clearTimeout(settleHandle);
        native.clearTimeout(deadlineHandle);
        resolve({
          quiet,
          blockers: quiet ? [] : getBlockers(),
          elapsedMs: native.now() - started,
          unobservable: domState.unobservable.slice(),
        });
      };
      const armSettle = () => {
        native.clearTimeout(settleHandle);
        if (isQuiet()) {
          // Quiet must *hold* for settleMs to catch chained work
          // (fetch -> then -> setTimeout -> fetch ...).
          settleHandle = native.setTimeout(() => {
            if (isQuiet()) finish(true); // else next stateChanged re-arms
          }, settleMs);
        }
      };
      unsub = onStateChanged(() => armSettle());
      deadlineHandle = native.setTimeout(() => finish(false), timeoutMs);
      armSettle();
    });
    // Opt-in composition: also require the DOM (optionally under opts.root) to
    // settle, so a render pipeline (fetch -> mutate -> fetch) or a running
    // animation holds quiescence even once pending work drains.
    if (!o.dom) return pending;
    return pending.then((res) => {
      if (!res.quiet) return res;
      const remaining = Math.max(0, timeoutMs - (native.now() - started));
      return awaitDomSettled({
        root: o.root, settleMs, timeoutMs: remaining, requirePendingQuiet: true,
      }).then((dom) => ({
        quiet: res.quiet && dom.settled,
        blockers: res.blockers,
        activeRegions: dom.activeRegions,
        elapsedMs: native.now() - started,
        unobservable: dom.unobservable,
      }));
    });
  }

  function onStateChanged(cb) {
    listeners.add(cb);
    return () => listeners.delete(cb);
  }

  /**
   * Cooperative in-page annotation: the app declares work inert.
   * Accepts a setInterval/setTimeout handle, a WebSocket instance, a blocker
   * object from getBlockers() (unambiguous), or a raw ledger id (used only
   * when no timer has that handle).
   */
  function markInert(handle) {
    // A blocker object from getBlockers() names its ledger entry exactly; a
    // bare number is ambiguous (timer handles and ledger ids share a range),
    // so it keeps meaning a timer handle first, as it always has.
    if (handle && typeof handle === 'object' && typeof handle.id === 'number'
        && typeof handle.type === 'string') {
      const entry = ledger.get(handle.id);
      if (!entry || entry.type !== handle.type) return false;
      entry.inert = true;
      entry.meta.declaredInert = true;
      scheduleEmit();
      return true;
    }
    let ledgerId = intervalLedgerByHandle.get(handle);
    if (ledgerId === undefined) ledgerId = timeoutLedgerByHandle.get(handle);
    if (ledgerId === undefined && handle && typeof handle === 'object') {
      ledgerId = socketLedger.get(handle);
    }
    if (ledgerId === undefined && typeof handle === 'number' && ledger.has(handle)) {
      ledgerId = handle;
    }
    if (ledgerId === undefined) return false;
    const e = ledger.get(ledgerId);
    if (!e) return false;
    e.inert = true;
    e.meta.declaredInert = true;
    scheduleEmit();
    return true;
  }

  const URL_IGNORABLE_TYPES = ['fetch', 'fetch-body', 'xhr', 'resource'];
  function setPolicy(partial) {
    Object.assign(policy, partial || {});
    compileIgnores();
    // Ignore patterns describe requests, not when they started: one already in
    // flight follows the policy now in force, in either direction.
    for (const e of ledger.values()) {
      if (URL_IGNORABLE_TYPES.indexOf(e.type) !== -1) e.ignored = urlIgnored(e.meta.url || '');
    }
    scheduleEmit();
    return { ...policy };
  }

  /**
   * Cooperative annotation: the app declares a DOM region inert (a live ticker,
   * an ad, a chat widget). Sticky — never auto-cleared — so ongoing mutations
   * under it are always discounted. Accepts an element or a CSS selector.
   */
  function markDomInert(target) {
    const node = typeof target === 'string'
      ? (global.document && global.document.querySelector(target)) : target;
    if (!node) return false;
    domState.inertNodes.add(node);
    scheduleEmit();
    return true;
  }

  function setDomPolicy(partial) {
    Object.assign(domPolicy, partial || {});
    return { ...domPolicy };
  }

  compileIgnores();
  Object.defineProperty(global, '__quiescence', {
    value: Object.freeze({
      getBlockers, isQuiet, awaitQuiet, setPolicy, markInert, onStateChanged,
      awaitDomSettled, getActiveRegions, markDomInert, setDomPolicy, elementState, isStable,
      interactionPoint, waitForInteractionReady, waitUntilActionable,
      /** debug: raw ledger snapshot including inert/ignored entries */
      _snapshot: () => Array.from(ledger.values()).map((e) => ({ ...e, meta: { ...e.meta } })),
    }),
    writable: false, configurable: false,
  });
  scheduleEmit();
}
