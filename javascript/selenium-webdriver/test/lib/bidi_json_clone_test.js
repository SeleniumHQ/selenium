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

'use strict'

const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const { Browser, WebElement } = require('selenium-webdriver')
const { ShadowRoot } = require('selenium-webdriver/lib/webdriver')
const ScriptManager = require('selenium-webdriver/bidi/scriptManager')
const { EvaluateResultType } = require('selenium-webdriver/bidi/evaluateResult')
const error = require('selenium-webdriver/lib/error')
const { Pages, suite } = require('../../lib/test')

const CLONE = fs.readFileSync(path.join(__dirname, '../../lib/atoms/bidi-json-clone.js'), 'utf-8')
const WINDOW_KEY = 'window-fcc6-11e5-b4f8-330a88ab9d7f'
const FRAME_KEY = 'frame-075b-4da1-b6ba-e579c2d3230a'

suite(
  function (env) {
    let driver
    let script
    let handle

    beforeEach(async function () {
      driver = await env.builder().build()
      await driver.get(Pages.iframePage)
      handle = await driver.getWindowHandle()
      script = await ScriptManager(handle, driver)
    })

    afterEach(async function () {
      await driver.quit()
    })

    async function cloned(expression) {
      const functionDeclaration = `function () {
        const clone = ${CLONE};
        return clone((() => ${expression})());
      }`
      const result = await script.callFunctionInBrowsingContext(
        handle,
        functionDeclaration,
        false,
        null,
        null,
        null,
        'json-clone',
      )
      assert.equal(result.resultType, EvaluateResultType.SUCCESS, JSON.stringify(result))
      const sent = new Map()
      const [status, value] = result.result.value.map((item) => fromRemote(item, sent))
      return status === 'success' ? value : { error: status }
    }

    // What a binding does with the clone: BiDi sends a repeated value's contents only the first time
    function fromRemote(remote, sent) {
      if (remote.internalId) {
        remote = sent.get(remote.internalId) ?? sent.set(remote.internalId, remote).get(remote.internalId)
      }
      const value = remote.value
      switch (remote.type) {
        case 'undefined':
        case 'null':
          return null
        case 'string':
        case 'boolean':
        case 'number':
          return value
        case 'array':
          return value.map((item) => fromRemote(item, sent))
        case 'object':
          return Object.fromEntries(value.map(([key, item]) => [key, fromRemote(item, sent)]))
        case 'node':
          return value.nodeType === 1 ? { element: remote.sharedId } : { shadowRoot: remote.sharedId }
        case 'window':
          return { [value.context === handle ? WINDOW_KEY : FRAME_KEY]: value.context }
        default:
          throw new Error(`the clone left a ${remote.type}`)
      }
    }

    async function executed(expression) {
      try {
        return await normalized(await driver.executeScript(`return ${expression}`))
      } catch (e) {
        return { error: error.encodeError(e).error }
      }
    }

    async function normalized(value) {
      if (value instanceof WebElement) return { element: await value.getId() }
      if (value instanceof ShadowRoot) return { shadowRoot: await value.getId() }
      if (Array.isArray(value)) return Promise.all(value.map(normalized))
      if (value !== null && typeof value === 'object') {
        const entries = await Promise.all(Object.entries(value).map(async ([k, v]) => [k, await normalized(v)]))
        return Object.fromEntries(entries)
      }
      return value
    }

    describe('the BiDi JSON clone', function () {
      it('returns what execute script returns', async function () {
        const expressions = [
          'null',
          'undefined',
          'true',
          '"a"',
          '1.5',
          '[1, [2, {a: 3}]]',
          'new Array(2)',
          '(() => { const a = [1]; a.b = 2; return a })()',
          'document.getElementById("iframe1")',
          '[document.body, document.body]',
          'document.querySelectorAll("iframe")',
          'document.getElementsByTagName("iframe")',
          'document.body.classList',
          'new Map([["a", 1]])',
          'new Set([1])',
          '10n',
          'Symbol("s")',
          '(() => 1)',
          '/a/g',
          'new Error("e")',
          'window',
          'window.frames[0]',
          '(() => { const o = {a: 1}; return [o, o] })()',
          '({toJSON: () => 5})',
          '({toJSON: () => undefined})',
          '(function () { return arguments })(1, 2)',
          'Object.create({inherited: 1})',
          'JSON.parse(\'{"__proto__": 1}\')',
        ]

        for (const expression of expressions) {
          assert.deepStrictEqual(await cloned(expression), await executed(expression), expression)
        }
      })

      it('returns a window that is closing', async function () {
        const expression = '(() => { const w = window.open(); w.close(); return w })()'

        const reference = await cloned(expression)

        assert.ok(
          [WINDOW_KEY, FRAME_KEY].some((key) => key in reference),
          JSON.stringify(reference),
        )
      })

      it('returns a shadow root as execute script does', async function () {
        await driver.get(Pages.webComponents)
        const expression = 'document.querySelector("custom-checkbox-element").shadowRoot'

        assert.deepStrictEqual(await cloned(expression), await executed(expression))
      })

      it('refuses what execute script refuses', async function () {
        const errors = {
          '(() => { const o = {}; o.self = o; return o })()': 'javascript error',
          'document.createElement("div")': 'stale element reference',
          'document.createElement("div").attachShadow({mode: "open"})': 'detached shadow root',
        }

        for (const [expression, code] of Object.entries(errors)) {
          assert.deepStrictEqual(await executed(expression), { error: code }, expression)
          assert.deepStrictEqual(await cloned(expression), { error: code }, expression)
        }
      })

      it('follows the spec where drivers return different results', async function () {
        assert.deepStrictEqual(await cloned('[new Date(0), new Uint8Array([1, 2]), new String("ab")]'), [
          {},
          { 0: 1, 1: 2 },
          { 0: 'a', 1: 'b' },
        ])
        assert.deepStrictEqual(
          await cloned('({toJSON: () => [new Date(0), NaN, undefined, () => 1, document.body]})'),
          ['1970-01-01T00:00:00.000Z', null, null, null, {}],
        )
        assert.deepStrictEqual(
          await cloned(
            '({a: {toJSON: () => undefined}, b: {toJSON: () => ({toJSON: (key) => key})}, c: [{toJSON() {}}], constructor: {toJSON() {}}})',
          ),
          { b: 'b', c: [null] },
        )
        assert.deepStrictEqual(
          await cloned(
            '(() => { const f = document.createElement("iframe"); document.body.append(f); const w = f.contentWindow; f.remove(); return w })()',
          ),
          { error: 'stale element reference' },
        )
      })
    })
  },
  { browsers: [Browser.CHROME, Browser.FIREFOX] },
)
