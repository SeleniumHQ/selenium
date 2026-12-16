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
const http = require('node:http')
const net = require('node:net')
const { once } = require('node:events')
const sinon = require('sinon')
const { WebSocketServer } = require('ws')
const { Builder } = require('selenium-webdriver')
const error = require('selenium-webdriver/lib/error')
const ie = require('selenium-webdriver/ie')
const remote = require('selenium-webdriver/remote')
const { getBidiConnection, closeBidiConnection } = require('selenium-webdriver/lib/bidi_connection')

describe('Builder#usingClientConfig()', function () {
  describe('validation', function () {
    for (const name of ['connectionTimeout', 'readTimeout', 'webSocketTimeout']) {
      for (const value of [0, -1, 1.5, NaN, Infinity, 2 ** 31, '1000', null]) {
        it(`rejects ${name} of ${typeof value} ${value}`, function () {
          assert.throws(
            () => new Builder().usingClientConfig({ [name]: value }),
            (err) => err instanceof error.InvalidArgumentError && err.message.includes(name),
          )
        })
      }

      it(`accepts ${name} from 1 to 2147483647`, function () {
        assert.doesNotThrow(() => new Builder().usingClientConfig({ [name]: 1 }))
        assert.doesNotThrow(() => new Builder().usingClientConfig({ [name]: 2147483647 }))
      })
    }

    it('treats undefined as not set', function () {
      assert.doesNotThrow(() =>
        new Builder().usingClientConfig({
          connectionTimeout: undefined,
          readTimeout: undefined,
          webSocketTimeout: undefined,
        }),
      )
    })

    it('rejects unknown settings', function () {
      assert.throws(
        () => new Builder().usingClientConfig({ websocketTimeout: 1000 }),
        (err) => err instanceof error.InvalidArgumentError && err.message.includes('websocketTimeout'),
      )
    })

    for (const config of [undefined, null, 1000, 'readTimeout', [1000]]) {
      it(`rejects ${JSON.stringify(config)} as the config`, function () {
        assert.throws(() => new Builder().usingClientConfig(config), error.InvalidArgumentError)
      })
    }

    it('accepts an empty config and returns the builder', function () {
      const builder = new Builder()
      assert.strictEqual(builder.usingClientConfig({}), builder)
    })
  })

  describe('drivers', function () {
    // Shorter than the defaults, so that a setting that has no effect fails the test.
    this.timeout(2000)

    let remoteEnd
    let webSocketServer
    let stallingServer
    let stalledSockets
    let webSocketUrl
    let newSessionRequests
    let serverUrl

    // Answers New Session only, so every other command waits for a response.
    beforeEach(async function () {
      newSessionRequests = []
      remoteEnd = http.createServer((req, res) => {
        if (req.method !== 'POST' || req.url !== '/session') {
          return
        }
        let body = ''
        req.on('data', (chunk) => (body += chunk))
        req.on('end', () => {
          newSessionRequests.push(body)
          res.setHeader('Content-Type', 'application/json')
          res.end(JSON.stringify({ value: { sessionId: 'test-session-id', capabilities: { webSocketUrl } } }))
        })
      })
      webSocketServer = new WebSocketServer({ port: 0, host: '127.0.0.1' })
      stalledSockets = []
      stallingServer = net.createServer((socket) => stalledSockets.push(socket))
      remoteEnd.listen(0, '127.0.0.1')
      stallingServer.listen(0, '127.0.0.1')
      await Promise.all([remoteEnd, webSocketServer, stallingServer].map((server) => once(server, 'listening')))

      serverUrl = `http://127.0.0.1:${remoteEnd.address().port}`
      webSocketUrl = `ws://127.0.0.1:${webSocketServer.address().port}`

      sinon.stub(remote.DriverService.prototype, 'getExecutable').returns('not-a-real-driver')
      sinon.stub(remote.DriverService.prototype, 'start').callsFake(async () => serverUrl)
      sinon.stub(remote.DriverService.prototype, 'kill').resolves()
    })

    afterEach(async function () {
      sinon.restore()
      remoteEnd.closeAllConnections()
      webSocketServer.clients.forEach((client) => client.terminate())
      stalledSockets.forEach((socket) => socket.destroy())
      await Promise.all(
        [remoteEnd, webSocketServer, stallingServer].map((server) => new Promise((resolve) => server.close(resolve))),
      )
    })

    function builderFor(browser, isRemote) {
      const builder = new Builder().disableEnvironmentOverrides().forBrowser(browser)
      return isRemote ? builder.usingServer(serverUrl) : builder.setIeService(new ie.ServiceBuilder())
    }

    const targets = ['chrome', 'MicrosoftEdge', 'firefox', 'internet explorer', 'safari'].flatMap((browser) => [
      [browser, false],
      [browser, true],
    ])

    for (const [browser, isRemote] of targets) {
      const name = `${isRemote ? 'remote' : 'local'} ${browser}`

      it(`applies readTimeout and webSocketTimeout to ${name}`, async function () {
        const driver = await builderFor(browser, isRemote)
          .usingClientConfig({ readTimeout: 200, webSocketTimeout: 60 })
          .build()

        await assert.rejects(driver.getTitle(), (err) => {
          assert.ok(err instanceof error.TimeoutError, `unexpected error: ${err}`)
          assert.match(err.message, /readTimeout of 200ms/)
          return true
        })
        const bidi = await getBidiConnection(driver)
        await assert.rejects(bidi.send({ method: 'session.status', params: {} }), /timed out/)

        assert.strictEqual(newSessionRequests.length, 1)
        assert.doesNotMatch(newSessionRequests[0], /readTimeout|webSocketTimeout|connectionTimeout/)
        await closeBidiConnection(await driver.getSession())
      })

      it(`applies connectionTimeout to the BiDi connection of ${name}`, async function () {
        webSocketUrl = `ws://127.0.0.1:${stallingServer.address().port}`
        const warned = once(process, 'warning')

        const driver = await builderFor(browser, isRemote).usingClientConfig({ connectionTimeout: 60 }).build()

        assert.strictEqual((await driver.getSession()).getId(), 'test-session-id')
        const [warning] = await warned
        assert.strictEqual(warning.name, 'BiDiConnectionWarning')
        assert.match(warning.message, /handshake has timed out/)
      })
    }

    it('applies connectionTimeout to the HTTP connection', async function () {
      // The lookup never calls back, so the socket stays in the connecting state.
      const agent = new http.Agent({ lookup: () => {} })
      const driver = new Builder()
        .disableEnvironmentOverrides()
        .forBrowser('firefox')
        .usingServer('http://selenium.test:4444')
        .usingHttpAgent(agent)
        .usingClientConfig({ connectionTimeout: 60 })
        .build()

      await assert.rejects(Promise.resolve(driver), /connectionTimeout of 60ms/)
    })

    it('is not affected by later changes to the object', async function () {
      const config = { webSocketTimeout: 60 }
      const builder = builderFor('firefox', true).usingClientConfig(config)
      config.webSocketTimeout = 60000

      const driver = await builder.build()
      const bidi = await getBidiConnection(driver)
      await assert.rejects(bidi.send({ method: 'session.status', params: {} }), /timed out/)
      await closeBidiConnection(await driver.getSession())
    })

    it('is not affected by reusing the builder for another driver', async function () {
      const builder = builderFor('firefox', true).usingClientConfig({ readTimeout: 60 })
      const first = builder.build()
      builder.usingClientConfig({ readTimeout: 200 })

      await assert.rejects(first.getTitle(), /readTimeout of 60ms/)
      await closeBidiConnection(await first.getSession())
    })

    it('applies to a BiDi connection opened after session creation', async function () {
      const driver = await builderFor('firefox', true).usingClientConfig({ webSocketTimeout: 60 }).build()
      const session = await driver.getSession()
      await closeBidiConnection(session)

      const bidi = await getBidiConnection(driver)
      await assert.rejects(bidi.send({ method: 'session.status', params: {} }), /timed out/)
      await closeBidiConnection(session)
    })
  })
})
