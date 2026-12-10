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
const { Browser } = require('selenium-webdriver')
const { Pages, suite } = require('../../lib/test')
const { locate } = require('../../lib/test/resources')
const fileServer = require('../../lib/test/fileserver')
const until = require('selenium-webdriver/lib/until')
const ScriptManager = require('selenium-webdriver/bidi/scriptManager')
const { ChannelValue, LocalValue } = require('selenium-webdriver/bidi/protocolValue')

suite(
  function (env) {
    let driver

    beforeEach(async function () {
      driver = await env.builder().build()
    })

    afterEach(async function () {
      await driver.quit()
    })

    describe('script()', function () {
      async function waitForLogEntry(getLogEntry, message) {
        await driver.wait(() => getLogEntry() != null, 5000, message)
      }

      async function waitForLogText(logs, text) {
        await driver.wait(() => logs.includes(text), 5000, `Timed out waiting for console log "${text}"`)
      }

      it('can listen to console log', async function () {
        let log = null
        const handler = await driver.script().addConsoleMessageHandler((logEntry) => {
          log = logEntry
        })

        await driver.get(Pages.logEntryAdded)
        await driver.findElement({ id: 'consoleLog' }).click()
        await waitForLogEntry(() => log, 'Timed out waiting for console log entry')

        assert.equal(log.text, 'Hello, world!')
        assert.equal(log.realm, null)
        assert.equal(log.type, 'console')
        assert.equal(log.level, 'info')
        assert.equal(log.method, 'log')
        assert.equal(log.args.length, 1)
        await driver.script().removeConsoleMessageHandler(handler)
      })

      it('can listen to javascript error', async function () {
        let log = null
        const handler = await driver.script().addJavaScriptErrorHandler((logEntry) => {
          log = logEntry
        })

        await driver.get(Pages.logEntryAdded)
        await driver.findElement({ id: 'jsException' }).click()
        await waitForLogEntry(() => log, 'Timed out waiting for JavaScript error log entry')

        assert.equal(log.text, 'Error: Not working')
        assert.equal(log.type, 'javascript')
        assert.equal(log.level, 'error')

        await driver.script().removeJavaScriptErrorHandler(handler)
      })

      it('throws an error while removing a handler that does not exist', async function () {
        try {
          await driver.script().removeJavaScriptErrorHandler(10)
          assert.fail('Expected error not thrown. Non-existent handler cannot be removed')
        } catch (e) {
          assert.strictEqual(e.message, 'Callback with id 10 not found')
        }
      })

      it('can listen to dom mutations', async function () {
        const mutations = []
        await driver.script().addDomMutationHandler((m) => {
          mutations.push(m)
        })

        await driver.get(fileServer.Pages.dynamicPage)

        let element = driver.findElement({ id: 'reveal' })
        await element.click()
        let revealed = driver.findElement({ id: 'revealed' })
        await driver.wait(until.elementIsVisible(revealed), 5000)

        // Firefox's click also mutates the clicked button's style, so the last mutation may not be the reveal.
        const revealedId = await revealed.getId()
        const message = await driver.wait(
          async () => {
            for (const m of mutations) {
              if ((await m.element.getId()) === revealedId) return m
            }
          },
          5000,
          'Timed out waiting for DOM mutation on revealed element',
        )

        assert.strictEqual(message['attribute_name'], 'style')
        assert.strictEqual(message['current_value'], '')
        assert.strictEqual(message['old_value'], 'display:none;')
      })

      it('can remove to dom mutation handler', async function () {
        let message = null
        let id = await driver.script().addDomMutationHandler((m) => {
          message = m
        })

        await driver.get(fileServer.Pages.dynamicPage)

        await driver.script().removeDomMutationHandler(id)

        let element = driver.findElement({ id: 'reveal' })
        await element.click()
        let revealed = driver.findElement({ id: 'revealed' })
        await driver.wait(until.elementIsVisible(revealed), 5000)

        assert.strictEqual(message, null)
      })

      describe('dom mutation observer atom', function () {
        const atom = fs.readFileSync(
          locate('javascript/selenium-webdriver/lib/atoms/dom-mutation-observer.js'),
          'utf-8',
        )

        async function observe(kinds) {
          const records = []
          const manager = await ScriptManager(await driver.getWindowHandle(), driver)
          await manager.onMessage((message) => records.push(message.data.value))
          await manager.addPreloadScript(
            `(channel) => (${atom})(channel, ${JSON.stringify(kinds)})`,
            [LocalValue.createChannelValue(new ChannelValue('mutations'))],
            'selenium',
          )
          await driver.get(fileServer.Pages.dynamicPage)
          return records
        }

        async function waitForRecord(records, predicate, message) {
          return driver.wait(() => records.find(predicate), 5000, message)
        }

        it('reports attribute changes as records holding the element', async function () {
          const records = await observe(['attributes'])

          await driver.findElement({ id: 'reveal' }).click()
          const revealed = driver.findElement({ id: 'revealed' })
          const revealedId = await revealed.getId()
          const record = await waitForRecord(
            records,
            (r) => r.element.sharedId === revealedId,
            'Timed out waiting for attribute record on revealed element',
          )

          assert.strictEqual(record.kind.value, 'attributes')
          assert.strictEqual(record.attributeName.value, 'style')
          assert.strictEqual(record.oldValue.value, 'display:none;')
          assert.strictEqual(record.newValue.value, '')
          assert.strictEqual(await revealed.getAttribute('data-__webdriver_id'), null)
        })

        it('reports each change with its own values when changes are batched', async function () {
          const records = await observe(['attributes'])
          const revealed = driver.findElement({ id: 'revealed' })
          const revealedId = await revealed.getId()

          await driver.executeScript(
            "arguments[0].setAttribute('title', 'added'); arguments[0].removeAttribute('title')",
            revealed,
          )
          const removed = await waitForRecord(
            records,
            (r) => r.element.sharedId === revealedId && r.attributeName.value === 'title' && 'oldValue' in r,
            'Timed out waiting for attribute removal',
          )
          const added = records.find(
            (r) => r.element.sharedId === revealedId && r.attributeName.value === 'title' && !('oldValue' in r),
          )

          assert.strictEqual(added.newValue.value, 'added')
          assert.strictEqual(removed.oldValue.value, 'added')
          assert.ok(!('newValue' in removed))
        })

        it('reports the namespace of a namespaced attribute', async function () {
          const records = await observe(['attributes'])
          const revealed = driver.findElement({ id: 'revealed' })
          const revealedId = await revealed.getId()
          const xlink = 'http://www.w3.org/1999/xlink'

          await driver.executeScript(
            "arguments[0].setAttribute('href', 'plain'); arguments[0].setAttributeNS(arguments[1], 'xlink:href', 'linked')",
            revealed,
            xlink,
          )
          const linked = await waitForRecord(
            records,
            (r) => r.element.sharedId === revealedId && 'attributeNamespace' in r,
            'Timed out waiting for namespaced attribute record',
          )
          const plain = records.find(
            (r) =>
              r.element.sharedId === revealedId && r.attributeName.value === 'href' && !('attributeNamespace' in r),
          )

          assert.strictEqual(linked.attributeName.value, 'href')
          assert.strictEqual(linked.attributeNamespace.value, xlink)
          assert.strictEqual(linked.newValue.value, 'linked')
          assert.strictEqual(plain.newValue.value, 'plain')
        })

        it('reports only the requested kinds', async function () {
          const records = await observe(['child_list', 'character_data'])

          await driver.executeScript(`
            const added = document.createElement('div')
            added.id = 'added'
            document.body.append(added, 'text')
            added.append('old')
            added.setAttribute('title', 'ignored')
            added.firstChild.data = 'new'
          `)
          const addedId = await driver.findElement({ id: 'added' }).getId()
          const characterData = await waitForRecord(
            records,
            (r) => r.kind.value === 'character_data' && r.element.sharedId === addedId,
            'Timed out waiting for character data record',
          )
          const childList = records.find(
            (r) => r.kind.value === 'child_list' && r.addedNodes.value.some((node) => node.sharedId === addedId),
          )

          assert.strictEqual(characterData.oldValue.value, 'old')
          assert.strictEqual(characterData.newValue.value, 'new')
          const [element, text] = childList.addedNodes.value
          assert.strictEqual(childList.addedNodes.value.length, 2)
          assert.strictEqual(element.sharedId, addedId)
          assert.strictEqual(text.value.nodeType, 3)
          assert.strictEqual(text.value.nodeValue, 'text')
          assert.ok(!records.some((r) => r.kind.value === 'attributes'))
        })
      })

      it('can pin script', async function () {
        await driver.script().pin("() => { console.log('Hello!'); }")
        let log

        await driver.script().addConsoleMessageHandler((logEntry) => {
          log = logEntry
        })

        await driver.get(Pages.logEntryAdded)
        await waitForLogEntry(() => log, 'Timed out waiting for pinned script log entry')

        assert.equal(log.text, 'Hello!')
      })

      it('can unpin script', async function () {
        const id = await driver.script().pin("() => { console.log('Hello'); }")
        await driver.script().pin("() => { console.log('World'); }")

        const logs = []
        await driver.script().addConsoleMessageHandler((logEntry) => {
          logs.push(logEntry.text)
        })

        await driver.get(Pages.logEntryAdded)
        await waitForLogText(logs, 'Hello')
        await waitForLogText(logs, 'World')
        assert.ok(logs.includes('Hello'), `[${logs}] should contain "Hello"`)
        assert.ok(logs.includes('World'), `[${logs}] should contain "World"`)

        await driver.script().unpin(id)

        logs.length = 0
        await driver.get(Pages.logEntryAdded)
        await waitForLogText(logs, 'World')
        assert.ok(logs.includes('World'), `[${logs}] should contain "World"`)
        assert.ok(!logs.includes('Hello'), `[${logs}] should not contain "Hello"`)
      })
    })
  },
  { browsers: [Browser.FIREFOX, Browser.CHROME, Browser.EDGE] },
)
