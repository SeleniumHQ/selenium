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
const url = require('node:url')
const { once } = require('node:events')
const sinon = require('sinon')

const { TimeoutError } = require('selenium-webdriver/lib/error')
const HttpClient = require('selenium-webdriver/http').HttpClient
const HttpRequest = require('selenium-webdriver/lib/http').Request
const Server = require('../../lib/test/httpserver').Server

describe('HttpClient', function () {
  const server = new Server(function (req, res) {
    // eslint-disable-next-line n/no-deprecated-api
    const parsedUrl = url.parse(req.url)

    if (req.method === 'GET' && req.url === '/echo') {
      res.writeHead(200)
      res.end(JSON.stringify(req.headers))
    } else if (req.method === 'GET' && req.url === '/redirect') {
      res.writeHead(303, { Location: server.url('/hello') })
      res.end()
    } else if (req.method === 'GET' && req.url === '/hello') {
      res.writeHead(200, { 'content-type': 'text/plain' })
      res.end('hello, world!')
    } else if (req.method === 'GET' && req.url === '/chunked') {
      res.writeHead(200, {
        'content-type': 'text/html; charset=utf-8',
        'transfer-encoding': 'chunked',
      })
      res.write('<!DOCTYPE html>')
      setTimeout(() => res.end('<h1>Hello, world!</h1>'), 20)
    } else if (req.method === 'GET' && req.url === '/badredirect') {
      res.writeHead(303, {})
      res.end()
    } else if (req.method === 'GET' && req.url === '/protected') {
      const denyAccess = function () {
        res.writeHead(401, { 'WWW-Authenticate': 'Basic realm="test"' })
        res.end('Access denied')
      }

      // eslint-disable-next-line no-useless-escape
      const basicAuthRegExp = /^\s*basic\s+([a-z0-9\-\._~\+\/]+)=*\s*$/i
      const auth = req.headers.authorization
      const match = basicAuthRegExp.exec(auth || '')
      if (!match) {
        denyAccess()
        return
      }

      const userNameAndPass = Buffer.from(match[1], 'base64').toString()
      const parts = userNameAndPass.split(':', 2)
      if (parts[0] !== 'genie' && parts[1] !== 'bottle') {
        denyAccess()
        return
      }

      res.writeHead(200, { 'content-type': 'text/plain' })
      res.end('Access granted!')
    } else if (req.method === 'GET' && parsedUrl.pathname && parsedUrl.pathname.endsWith('/proxy')) {
      let headers = Object.assign({}, req.headers)
      headers['x-proxy-request-uri'] = req.url
      res.writeHead(200, headers)
      res.end()
    } else if (req.method === 'GET' && parsedUrl.pathname && parsedUrl.pathname.endsWith('/proxy/redirect')) {
      let path = `/proxy${parsedUrl.search || ''}${parsedUrl.hash || ''}`
      res.writeHead(303, { Location: path })
      res.end()
    } else {
      res.writeHead(404, {})
      res.end()
    }
  })

  before(function () {
    return server.start()
  })

  after(function () {
    return server.stop()
  })

  it('can send a basic HTTP request', function () {
    const request = new HttpRequest('GET', '/echo')
    request.headers.set('Foo', 'Bar')

    const agent = new http.Agent()
    agent.maxSockets = 1 // Only making 1 request.

    const client = new HttpClient(server.url(), agent)
    return client.send(request).then(function (response) {
      assert.strictEqual(200, response.status)

      const headers = JSON.parse(response.body)
      assert.strictEqual(headers['content-length'], '0')
      assert.strictEqual(headers['connection'], 'keep-alive')
      assert.strictEqual(headers['host'], server.host())

      const regex = /^selenium\/.* \(js (windows|mac|linux)\)$/
      assert.ok(regex.test(headers['user-agent']), `${headers['user-agent']} does not match ${regex}`)

      assert.strictEqual(request.headers.get('Foo'), 'Bar')
      assert.strictEqual(request.headers.get('Accept'), 'application/json; charset=utf-8')
      assert.strictEqual(agent.keepAlive, false)
    })
  })

  it('can send a basic HTTP request with custom user-agent via client_options', function () {
    const request = new HttpRequest('GET', '/echo')
    request.headers.set('Foo', 'Bar')

    const agent = new http.Agent()
    agent.maxSockets = 1 // Only making 1 request.

    const client = new HttpClient(server.url(), agent, null, {
      'user-agent': 'test',
    })

    return client.send(request).then(function (response) {
      assert.strictEqual(200, response.status)

      const headers = JSON.parse(response.body)
      assert.strictEqual(headers['content-length'], '0')
      assert.strictEqual(headers['connection'], 'keep-alive')
      assert.strictEqual(headers['host'], server.host())
      assert.strictEqual(headers['user-agent'], 'test')

      assert.strictEqual(request.headers.get('Foo'), 'Bar')
      assert.strictEqual(agent.keepAlive, false)
      assert.strictEqual(request.headers.get('Accept'), 'application/json; charset=utf-8')
    })
  })

  it('can send a basic HTTP request with keep-alive being set to true via client_options', function () {
    const request = new HttpRequest('GET', '/echo')
    request.headers.set('Foo', 'Bar')

    const agent = new http.Agent()
    agent.maxSockets = 1 // Only making 1 request.

    const client = new HttpClient(server.url(), agent, null, {
      'keep-alive': 'true',
    })

    return client.send(request).then(function (response) {
      assert.strictEqual(200, response.status)

      const headers = JSON.parse(response.body)
      assert.strictEqual(headers['content-length'], '0')
      assert.strictEqual(headers['connection'], 'keep-alive')
      assert.strictEqual(headers['host'], server.host())

      const regex = /^selenium\/.* \(js (windows|mac|linux)\)$/
      assert.ok(regex.test(headers['user-agent']), `${headers['user-agent']} does not match ${regex}`)

      assert.strictEqual(request.headers.get('Foo'), 'Bar')
      assert.strictEqual(agent.keepAlive, true)
      assert.strictEqual(request.headers.get('Accept'), 'application/json; charset=utf-8')
    })
  })

  it('handles chunked responses', function () {
    let request = new HttpRequest('GET', '/chunked')

    let client = new HttpClient(server.url())
    return client.send(request).then((response) => {
      assert.strictEqual(200, response.status)
      assert.strictEqual(response.body, '<!DOCTYPE html><h1>Hello, world!</h1>')
    })
  })

  it('can use basic auth', function () {
    // eslint-disable-next-line n/no-deprecated-api
    const parsed = url.parse(server.url())
    parsed.auth = 'genie:bottle'

    const client = new HttpClient(url.format(parsed))
    const request = new HttpRequest('GET', '/protected')
    return client.send(request).then(function (response) {
      assert.strictEqual(200, response.status)
      assert.strictEqual(response.headers.get('content-type'), 'text/plain')
      assert.strictEqual(response.body, 'Access granted!')
    })
  })

  it('fails requests missing required basic auth', function () {
    const client = new HttpClient(server.url())
    const request = new HttpRequest('GET', '/protected')
    return client.send(request).then(function (response) {
      assert.strictEqual(401, response.status)
      assert.strictEqual(response.body, 'Access denied')
    })
  })

  it('automatically follows redirects', function () {
    const request = new HttpRequest('GET', '/redirect')
    const client = new HttpClient(server.url())
    return client.send(request).then(function (response) {
      assert.strictEqual(200, response.status)
      assert.strictEqual(response.headers.get('content-type'), 'text/plain')
      assert.strictEqual(response.body, 'hello, world!')
    })
  })

  it('handles malformed redirect responses', function () {
    const request = new HttpRequest('GET', '/badredirect')
    const client = new HttpClient(server.url())
    return client.send(request).then(assert.fail, function (err) {
      assert.ok(/Failed to parse "Location"/.test(err.message), 'Not the expected error: ' + err.message)
    })
  })

  describe('timeouts', function () {
    this.timeout(2000)

    let timeoutServer
    let sockets
    let requests
    let onRequest

    beforeEach(async function () {
      sockets = []
      requests = []
      onRequest = () => {}
      timeoutServer = http.createServer((req, res) => {
        requests.push(req.url)
        onRequest(req, res)
      })
      timeoutServer.on('connection', (socket) => sockets.push(socket))
      timeoutServer.listen(0, '127.0.0.1')
      await once(timeoutServer, 'listening')
    })

    afterEach(async function () {
      sockets.forEach((socket) => socket.destroy())
      await new Promise((resolve) => timeoutServer.close(resolve))
    })

    function timeoutServerUrl() {
      return `http://127.0.0.1:${timeoutServer.address().port}`
    }

    function rejectsWithTimeout(promise, message) {
      return assert.rejects(promise, (err) => {
        assert.ok(err instanceof TimeoutError, `unexpected error: ${err}`)
        assert.match(err.message, message)
        return true
      })
    }

    // Longer than the delay before a retry.
    function waitForRetry() {
      return new Promise((resolve) => setTimeout(resolve, 60))
    }

    it('waits indefinitely by default', async function () {
      const received = new Promise((resolve) => (onRequest = (req, res) => resolve(res)))
      const clock = sinon.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      try {
        const response = new HttpClient(timeoutServerUrl()).send(new HttpRequest('GET', '/slow'))
        const res = await received
        await clock.tickAsync(24 * 60 * 60 * 1000)
        res.end('done')
        assert.strictEqual((await response).body, 'done')
      } finally {
        clock.restore()
      }
    })

    it('readTimeout rejects without a retry when the server never answers', async function () {
      const client = new HttpClient(timeoutServerUrl(), null, null, { readTimeout: 60 })

      await rejectsWithTimeout(
        client.send(new HttpRequest('POST', '/session', {})),
        /POST \/session.*readTimeout of 60ms/,
      )
      await waitForRetry()
      assert.deepStrictEqual(requests, ['/session'])
    })

    it('readTimeout rejects without a retry when the response stalls partway', async function () {
      onRequest = (req, res) => {
        res.writeHead(200)
        res.write('partial')
      }
      const client = new HttpClient(timeoutServerUrl(), null, null, { readTimeout: 60 })

      await rejectsWithTimeout(client.send(new HttpRequest('GET', '/stall')), /readTimeout of 60ms/)
      await waitForRetry()
      assert.deepStrictEqual(requests, ['/stall'])
    })

    it('readTimeout applies after a redirect', async function () {
      onRequest = (req, res) => {
        if (req.url === '/redirect') {
          res.writeHead(303, { Location: '/target' })
          res.end()
        }
      }
      const client = new HttpClient(timeoutServerUrl(), null, null, { readTimeout: 60 })

      await rejectsWithTimeout(client.send(new HttpRequest('GET', '/redirect')), /readTimeout of 60ms/)
      assert.deepStrictEqual(requests, ['/redirect', '/target'])
    })

    it('readTimeout applies through a proxy and does not report credentials', async function () {
      const client = new HttpClient('http://user:secret@another.server.com', null, timeoutServerUrl(), {
        readTimeout: 60,
      })

      await assert.rejects(client.send(new HttpRequest('GET', '/status')), (err) => {
        assert.ok(err instanceof TimeoutError, `unexpected error: ${err}`)
        assert.doesNotMatch(err.message, /secret/)
        return true
      })
    })

    it('does not leave timers running after a response', async function () {
      onRequest = (req, res) => res.end('done')
      const clock = sinon.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      try {
        const client = new HttpClient(timeoutServerUrl(), null, null, { connectionTimeout: 5000, readTimeout: 5000 })
        await client.send(new HttpRequest('GET', '/'))
        assert.strictEqual(clock.countTimers(), 0)
      } finally {
        clock.restore()
      }
    })

    it('does not leave timers running after a malformed redirect', async function () {
      onRequest = (req, res) => {
        res.writeHead(303)
        res.end()
      }
      const clock = sinon.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      try {
        const client = new HttpClient(timeoutServerUrl(), null, null, { connectionTimeout: 5000, readTimeout: 5000 })
        await assert.rejects(client.send(new HttpRequest('GET', '/')), /Failed to parse "Location"/)
        assert.strictEqual(clock.countTimers(), 0)
      } finally {
        clock.restore()
      }
    })

    it('closes the connection after a malformed redirect whose response stays open', async function () {
      let closed
      onRequest = (req, res) => {
        closed = once(res, 'close')
        res.writeHead(303)
        res.write('partial')
      }

      const client = new HttpClient(timeoutServerUrl())
      await assert.rejects(client.send(new HttpRequest('GET', '/')), /Failed to parse "Location"/)
      await closed
    })

    it('connectionTimeout rejects without a retry when connecting stalls', async function () {
      let lookups = 0
      const agent = new http.Agent({ lookup: () => lookups++ })
      const client = new HttpClient('http://selenium.test:4444', agent, null, { connectionTimeout: 60 })

      await rejectsWithTimeout(
        client.send(new HttpRequest('GET', '/status')),
        /selenium\.test:4444.*connectionTimeout of 60ms/,
      )
      await waitForRetry()
      assert.strictEqual(lookups, 1)
    })

    it('connectionTimeout covers a stalled TLS handshake', async function () {
      const stalled = []
      const stallingServer = net.createServer((socket) => stalled.push(socket))
      stallingServer.listen(0, '127.0.0.1')
      await once(stallingServer, 'listening')
      try {
        const client = new HttpClient(`https://127.0.0.1:${stallingServer.address().port}`, null, null, {
          connectionTimeout: 60,
        })
        await rejectsWithTimeout(client.send(new HttpRequest('GET', '/status')), /connectionTimeout of 60ms/)
        await waitForRetry()
        assert.strictEqual(stalled.length, 1)
      } finally {
        stalled.forEach((socket) => socket.destroy())
        await new Promise((resolve) => stallingServer.close(resolve))
      }
    })

    it('connectionTimeout is shared between retries', async function () {
      let lookups = 0
      const agent = new http.Agent({
        lookup: (hostname, options, callback) => {
          lookups++
          setTimeout(() => callback(Object.assign(new Error('refused'), { code: 'ECONNREFUSED' })), 100)
        },
      })
      const client = new HttpClient('http://selenium.test:4444', agent, null, { connectionTimeout: 150 })

      await rejectsWithTimeout(client.send(new HttpRequest('GET', '/status')), /connectionTimeout of 150ms/)
      assert.strictEqual(lookups, 2)
    })

    it('connectionTimeout does not fire while waiting for a response', async function () {
      onRequest = (req, res) => setTimeout(() => res.end('done'), 150)
      const agent = new http.Agent({ keepAlive: true })
      const client = new HttpClient(timeoutServerUrl(), agent, null, { connectionTimeout: 60 })

      try {
        // The second request reuses the first one's socket, which never emits 'connect' again.
        for (let i = 0; i < 2; i++) {
          assert.strictEqual((await client.send(new HttpRequest('GET', '/slow'))).body, 'done')
        }
        assert.strictEqual(sockets.length, 1, 'the socket should have been reused')
      } finally {
        agent.destroy()
      }
    })

    it('connectionTimeout does not fire while queued for a busy agent', async function () {
      onRequest = (req, res) => setTimeout(() => res.end('done'), 150)
      const agent = new http.Agent({ maxSockets: 1 })
      const client = new HttpClient(timeoutServerUrl(), agent, null, { connectionTimeout: 60 })

      const responses = await Promise.all([
        client.send(new HttpRequest('GET', '/first')),
        client.send(new HttpRequest('GET', '/second')),
      ])
      assert.deepStrictEqual(
        responses.map((response) => response.body),
        ['done', 'done'],
      )
    })
  })

  describe('with proxy', function () {
    it('sends request to proxy with absolute URI', function () {
      const request = new HttpRequest('GET', '/proxy')
      const client = new HttpClient('http://another.server.com', undefined, server.url())
      return client.send(request).then(function (response) {
        assert.strictEqual(200, response.status)
        assert.strictEqual(response.headers.get('host'), 'another.server.com')
        assert.strictEqual(response.headers.get('x-proxy-request-uri'), 'http://another.server.com/proxy')
      })
    })

    it('uses proxy when following redirects', function () {
      const request = new HttpRequest('GET', '/proxy/redirect')
      const client = new HttpClient('http://another.server.com', undefined, server.url())
      return client.send(request).then(function (response) {
        assert.strictEqual(200, response.status)
        assert.strictEqual(response.headers.get('host'), 'another.server.com')
        assert.strictEqual(response.headers.get('x-proxy-request-uri'), 'http://another.server.com/proxy')
      })
    })

    it('includes search and hash in redirect URI', function () {
      const request = new HttpRequest('GET', '/proxy/redirect?foo#bar')
      const client = new HttpClient('http://another.server.com', undefined, server.url())
      return client.send(request).then(function (response) {
        assert.strictEqual(200, response.status)
        assert.strictEqual(response.headers.get('host'), 'another.server.com')
        assert.strictEqual(response.headers.get('x-proxy-request-uri'), 'http://another.server.com/proxy?foo#bar')
      })
    })
  })
})
