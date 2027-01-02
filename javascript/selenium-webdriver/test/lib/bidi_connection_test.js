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
const { once } = require('node:events')
const { WebSocketServer } = require('ws')
const { getBidiConnection, closeBidiConnection } = require('selenium-webdriver/lib/bidi_connection')
const { Builder } = require('selenium-webdriver')
const { WebDriver } = require('selenium-webdriver/lib/webdriver')
const { Session } = require('selenium-webdriver/lib/session')
const { Capabilities } = require('selenium-webdriver/lib/capabilities')
const command = require('selenium-webdriver/lib/command')
const { SessionNotCreatedError } = require('selenium-webdriver/lib/error')

function startEchoServer() {
  return new Promise((resolve) => {
    const server = new WebSocketServer({ port: 0 }, () => {
      const { port } = server.address()
      resolve({ server, url: `ws://127.0.0.1:${port}` })
    })
    server.on('connection', (ws) => {
      ws.on('message', (data) => {
        const { id } = JSON.parse(data.toString())
        ws.send(JSON.stringify({ id, result: {} }))
      })
    })
  })
}

function closeServer(server) {
  return new Promise((resolve) => server.close(resolve))
}

function newSessionExecutor(caps) {
  return {
    async execute(cmd) {
      return cmd.getName() === command.Name.NEW_SESSION ? new Session('test-session-id', caps) : null
    },
  }
}

describe('bidi_connection', function () {
  let server

  afterEach(async function () {
    if (server !== undefined) {
      // close() waits for connected clients, so drop any that a failed test left open.
      server.clients.forEach((client) => client.terminate())
      await closeServer(server)
      server = undefined
    }
  })

  it('creates exactly one BiDi connection under concurrent first access', async function () {
    const started = await startEchoServer()
    server = started.server

    let connections = 0
    server.on('connection', () => connections++)

    const driver = new WebDriver(
      new Promise((resolve) =>
        setTimeout(() => resolve(new Session('test-session-id', { webSocketUrl: started.url })), 20),
      ),
      { execute: async () => null },
    )

    const [a, b, c] = await Promise.all([
      getBidiConnection(driver),
      getBidiConnection(driver),
      getBidiConnection(driver),
    ])
    await a.waitForConnection()

    assert.strictEqual(a, b)
    assert.strictEqual(b, c)
    assert.strictEqual(connections, 1)

    await closeBidiConnection(await driver.getSession())
  })

  it('shares one connection between drivers for the same session', async function () {
    const started = await startEchoServer()
    server = started.server

    const session = new Session('test-session-id', { webSocketUrl: started.url })
    const first = new WebDriver(session, { execute: async () => null })
    const second = new WebDriver(session, { execute: async () => null })

    assert.strictEqual(await getBidiConnection(first), await getBidiConnection(second))

    await closeBidiConnection(session)
  })

  it('shares one connection between build() and the driver it resolves to', async function () {
    const started = await startEchoServer()
    server = started.server

    const closed = []
    server.on('connection', (ws) => closed.push(once(ws, 'close')))

    const remoteEnd = http.createServer((req, res) => {
      const value =
        req.method === 'POST' && req.url === '/session'
          ? { sessionId: 'test-session-id', capabilities: { webSocketUrl: started.url } }
          : null
      res.setHeader('Content-Type', 'application/json')
      res.end(JSON.stringify({ value }))
    })
    remoteEnd.listen(0, '127.0.0.1')
    await once(remoteEnd, 'listening')

    try {
      const thenable = new Builder()
        .disableEnvironmentOverrides()
        .forBrowser('firefox')
        .usingServer(`http://127.0.0.1:${remoteEnd.address().port}`)
        .build()
      const driver = await thenable

      assert.notStrictEqual(driver, thenable)
      assert.strictEqual(await getBidiConnection(driver), await getBidiConnection(thenable))
      assert.strictEqual(closed.length, 1, 'only one socket should have been opened')

      await driver.quit()
      await Promise.all(closed)

      await assert.rejects(getBidiConnection(thenable), /session has ended because WebDriver\.quit\(\) was called/)
      assert.strictEqual(closed.length, 1, 'no new socket should be opened after quit()')
    } finally {
      remoteEnd.closeAllConnections()
      await closeServer(remoteEnd)
    }
  })

  it('closeBidiConnection() is a no-op when no connection was ever opened', async function () {
    await assert.doesNotReject(closeBidiConnection(new Session('test-session-id', {})))
  })

  it('closeBidiConnection() does not reject when the original connection attempt failed', async function () {
    const session = new Session('test-session-id', {})
    const driver = new WebDriver(session, { execute: async () => null })
    await assert.rejects(getBidiConnection(driver), /must support BiDi/)
    // quit() calls this fire-and-forget (no await/catch at the call site), so
    // it must swallow the earlier failure rather than re-throwing it.
    await assert.doesNotReject(closeBidiConnection(session))
  })

  it('createSession() connects before the session resolves when webSocketUrl is returned', async function () {
    const started = await startEchoServer()
    server = started.server

    let connections = 0
    server.on('connection', () => connections++)

    const driver = WebDriver.createSession(newSessionExecutor({ webSocketUrl: started.url }), new Capabilities())
    await driver.getSession()
    // Checked before getBidiConnection(), which would open a missing connection itself.
    assert.strictEqual(connections, 1, 'the connection should already be open')

    await getBidiConnection(driver)
    assert.strictEqual(connections, 1, 'the open connection should be reused')

    await driver.quit()
  })

  it('createSession() does not connect when no webSocketUrl is returned', async function () {
    const driver = WebDriver.createSession(newSessionExecutor({}), new Capabilities())
    await driver.getSession()

    await assert.rejects(getBidiConnection(driver), /must support BiDi/)
  })

  for (const webSocketUrl of [true, 'http://user:secret@127.0.0.1:4444', 'ws://user:secret@127.0.0.1:bad']) {
    it(`createSession() warns and continues when webSocketUrl is ${webSocketUrl}`, async function () {
      const warned = once(process, 'warning')
      const driver = WebDriver.createSession(newSessionExecutor({ webSocketUrl }), new Capabilities())

      assert.strictEqual((await driver.getSession()).getId(), 'test-session-id')
      const [warning] = await warned
      assert.strictEqual(warning.name, 'BiDiConnectionWarning')
      assert.match(warning.message, /did not return a valid webSocketUrl$/)
      await assert.rejects(getBidiConnection(driver), /did not return a valid webSocketUrl/)
    })
  }

  for (const [name, webSocketUrl] of [
    ['no URL', undefined],
    ['false', false],
    ['an empty URL', ''],
    ['true', true],
    ['a non-WebSocket URL', 'http://user:secret@127.0.0.1:4444'],
    ['an array', ['ws://127.0.0.1:4444']],
  ]) {
    it(`createSession() fails and deletes the session when requested BiDi returns ${name}`, async function () {
      const commands = []
      const executor = {
        async execute(cmd) {
          commands.push(cmd.getName())
          if (cmd.getName() === command.Name.NEW_SESSION) {
            return new Session('test-session-id', { webSocketUrl })
          }
          assert.strictEqual(cmd.getParameter('sessionId'), 'test-session-id')
          return null
        },
      }
      const driver = WebDriver.createSession(executor, new Capabilities().set('webSocketUrl', true))

      await assert.rejects(driver.getSession(), (err) => {
        assert.ok(err instanceof SessionNotCreatedError)
        assert.match(err.message, /BiDi was enabled/)
        assert.ok(!err.message.includes('secret'))
        return true
      })
      assert.deepStrictEqual(commands, [command.Name.NEW_SESSION, command.Name.QUIT])
    })
  }

  it('createSession() rejects requested BiDi when the WebSocket connection fails', async function () {
    const started = await startEchoServer()
    await closeServer(started.server)
    const commands = []
    const executor = {
      async execute(cmd) {
        commands.push(cmd.getName())
        return cmd.getName() === command.Name.NEW_SESSION
          ? new Session('test-session-id', { webSocketUrl: started.url })
          : null
      },
    }

    const driver = WebDriver.createSession(executor, new Capabilities().set('webSocketUrl', true))
    await assert.rejects(driver.getSession(), SessionNotCreatedError)
    assert.deepStrictEqual(commands, [command.Name.NEW_SESSION, command.Name.QUIT])
  })

  for (const [name, webSocketUrl] of [
    ['no endpoint', undefined],
    ['an unusable endpoint', 'http://127.0.0.1:4444'],
  ]) {
    it(`createSession() rejects promised BiDi requests with ${name}`, async function () {
      const commands = []
      const executor = {
        async execute(cmd) {
          commands.push(cmd.getName())
          if (cmd.getName() === command.Name.NEW_SESSION) {
            assert.strictEqual(cmd.getParameter('capabilities').alwaysMatch.webSocketUrl, true)
            return new Session('test-session-id', { webSocketUrl })
          }
          assert.strictEqual(cmd.getParameter('sessionId'), 'test-session-id')
          return null
        },
      }
      const caps = new Capabilities().set('webSocketUrl', Promise.resolve(true))
      const driver = WebDriver.createSession(executor, caps)
      await assert.rejects(driver.getSession(), SessionNotCreatedError)
      assert.deepStrictEqual(commands, [command.Name.NEW_SESSION, command.Name.QUIT])
    })
  }

  for (const value of [false, undefined]) {
    it(`createSession() preserves classic sessions when promised webSocketUrl resolves to ${value}`, async function () {
      const commands = []
      const executor = {
        async execute(cmd) {
          commands.push(cmd.getName())
          if (cmd.getName() === command.Name.NEW_SESSION) {
            assert.strictEqual(cmd.getParameter('capabilities').alwaysMatch.webSocketUrl, value)
            return new Session('test-session-id', {})
          }
          return null
        },
      }
      const driver = WebDriver.createSession(executor, new Capabilities().set('webSocketUrl', Promise.resolve(value)))
      assert.strictEqual((await driver.getSession()).getId(), 'test-session-id')
      assert.deepStrictEqual(commands, [command.Name.NEW_SESSION])
      await driver.quit()
      assert.deepStrictEqual(commands, [command.Name.NEW_SESSION, command.Name.QUIT])
    })
  }

  it('createSession() succeeds when explicitly requested BiDi connects', async function () {
    const started = await startEchoServer()
    server = started.server

    const driver = WebDriver.createSession(newSessionExecutor({ webSocketUrl: started.url }), {
      webSocketUrl: true,
    })
    await driver.getSession()
    assert.strictEqual(server.clients.size, 1)
    await driver.quit()
  })

  it('createSession() still creates a classic session when BiDi is explicitly disabled', async function () {
    const driver = WebDriver.createSession(newSessionExecutor({}), { webSocketUrl: false })
    assert.strictEqual((await driver.getSession()).getId(), 'test-session-id')
    await driver.quit()
  })

  it('createSession() preserves the BiDi failure and invokes onQuit when remote cleanup fails', async function () {
    let cleanup = 0
    const executor = {
      async execute(cmd) {
        if (cmd.getName() === command.Name.NEW_SESSION) {
          return new Session('test-session-id', {})
        }
        assert.strictEqual(cmd.getName(), command.Name.QUIT)
        throw new Error('remote cleanup failed: http://user:secret@127.0.0.1:4444')
      },
    }

    const warnings = []
    const onWarning = (warning) => warnings.push(warning)
    process.on('warning', onWarning)
    try {
      const driver = WebDriver.createSession(executor, { webSocketUrl: true }, () => cleanup++)
      await assert.rejects(driver.getSession(), SessionNotCreatedError)
      assert.strictEqual(cleanup, 1)
      await new Promise(setImmediate)
      const cleanupWarnings = warnings.filter((warning) => warning.name === 'BiDiConnectionWarning')
      assert.strictEqual(cleanupWarnings.length, 1)
      assert.strictEqual(cleanupWarnings[0].message, 'Could not end the remote session after the BiDi failure')
    } finally {
      process.removeListener('warning', onWarning)
    }
  })

  it('createSession() still creates the session when the BiDi connection fails', async function () {
    const started = await startEchoServer()
    await closeServer(started.server)

    const driver = WebDriver.createSession(newSessionExecutor({ webSocketUrl: started.url }), new Capabilities())

    const session = await driver.getSession()
    assert.strictEqual(session.getId(), 'test-session-id')
    await assert.rejects(getBidiConnection(driver), /BiDi connection error/)
    await assert.doesNotReject(driver.quit())
  })

  for (const [name, onQuit] of [
    ['without', undefined],
    ['with', () => {}],
  ]) {
    it(`quit() closes the BiDi connection for a driver ${name} an onQuit callback`, async function () {
      const started = await startEchoServer()
      server = started.server

      const serverSawClose = new Promise((resolve) => {
        server.on('connection', (ws) => ws.on('close', () => resolve(true)))
      })

      const driver = WebDriver.createSession(
        newSessionExecutor({ webSocketUrl: started.url }),
        new Capabilities(),
        onQuit,
      )
      await driver.getSession()

      await driver.quit()

      assert.strictEqual(await serverSawClose, true, "quit() should close the driver's BiDi connection")
    })
  }
})
