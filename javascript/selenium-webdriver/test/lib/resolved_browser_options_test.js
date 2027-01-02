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

const assert = require('node:assert/strict')
const path = require('node:path')
const sinon = require('sinon')
const chrome = require('selenium-webdriver/chrome')
const edge = require('selenium-webdriver/edge')
const firefox = require('selenium-webdriver/firefox')
const { HttpClient, Response } = require('selenium-webdriver/http')
const { DriverService } = require('selenium-webdriver/remote')
const logging = require('selenium-webdriver/lib/logging')
const { serialize } = require('selenium-webdriver/lib/symbols')
const seleniumManager = require('selenium-webdriver/common/seleniumManager')

describe('Selenium Manager browser options', function () {
  let sandbox
  let manager
  let send
  let debug

  beforeEach(function () {
    sandbox = sinon.createSandbox()
    manager = sandbox.stub(seleniumManager, 'binaryPaths')
    send = sandbox
      .stub(HttpClient.prototype, 'send')
      .resolves(new Response(200, {}, JSON.stringify({ value: { sessionId: 'test-session', capabilities: {} } })))
    debug = sandbox.stub(logging.getLogger(logging.Type.DRIVER), 'debug')
  })

  afterEach(function () {
    sandbox.restore()
  })

  async function createSession(Driver, options, executable) {
    const service = new DriverService(executable, {})
    sandbox.stub(service, 'start').resolves('http://localhost:4444')
    sandbox.stub(service, 'kill').resolves()
    const driver = Driver.createSession(options, service)
    await driver.getSession()
    const request = send.lastCall.args[0]
    assert.equal(request.method, 'POST')
    assert.equal(request.path, '/session')
    return request.data.capabilities.alwaysMatch
  }

  for (const [binding, key] of [
    [chrome, 'goog:chromeOptions'],
    [edge, 'ms:edgeOptions'],
    [firefox, 'moz:firefoxOptions'],
  ]) {
    describe(key, function () {
      it('resolves a different browser for each session without changing reusable options', async function () {
        const options = new binding.Options().setBrowserVersion('157').addArguments('--headless')
        const vendorOptions = Object.freeze(options.get(key))
        for (const [i, version] of ['157', '156'].entries()) {
          options.setBrowserVersion(version)
          const binary = path.resolve('resolved', version, 'browser')
          manager.onCall(i).returns({ driverPath: 'driver', browserPath: binary })

          const sent = await createSession(binding.Driver, options)
          assert.equal('browserVersion' in sent, false)
          assert.equal(sent[key].binary, binary)
          assert.deepEqual(sent[key].args, ['--headless'])
          assert.equal(options.getBrowserVersion(), version)
          assert.equal(options.get(key), vendorOptions)
          assert.equal('binary' in vendorOptions, false)

          const args = manager.getCall(i).args[0]
          assert.equal(args[args.indexOf('--browser-version') + 1], version)
          assert.equal(args.includes('--browser-path'), false)
          assert.ok(debug.calledWithMatch(`Omitting browserVersion "${version}"`))
        }
      })

      it('retains custom vendor option serialization without modifying its receiver', async function () {
        const hook = binding === firefox ? serialize : 'toJSON'
        class VendorOptions {
          #args = ['--headless']

          async [hook]() {
            return { args: this.#args, binary: 'serialized-browser' }
          }
        }
        const vendorOptions = Object.freeze(new VendorOptions())
        const options = new binding.Options().setBrowserVersion('157').set(key, vendorOptions)
        manager.returns({ driverPath: 'driver', browserPath: 'resolved-browser' })

        const sent = await createSession(binding.Driver, options)
        assert.deepEqual(sent[key], { args: ['--headless'], binary: 'resolved-browser' })
        assert.equal(options.get(key), vendorOptions)
        assert.equal('binary' in vendorOptions, false)
      })

      it('passes an explicit binary to Selenium Manager without changing the caller path', async function () {
        const binary = path.join('explicit', 'browser')
        const resolvedBinary = path.resolve(binary)
        const options = new binding.Options().set(key, { binary })
        manager.returns({ driverPath: 'driver', browserPath: resolvedBinary })

        const sent = await createSession(binding.Driver, options)
        const args = manager.firstCall.args[0]
        assert.equal(args[args.indexOf('--browser-path') + 1], resolvedBinary)
        assert.equal(sent[key].binary, resolvedBinary)
        assert.equal(options.get(key).binary, binary)
        assert.equal(debug.calledWithMatch('Omitting browserVersion'), false)
      })

      it('leaves browser version and binary on the wire when using a preconfigured driver', async function () {
        const options = new binding.Options().setBrowserVersion('157').set(key, { binary: 'explicit-browser' })
        const sent = await createSession(binding.Driver, options, 'explicit-driver')

        assert.equal(sent.browserVersion, '157')
        assert.equal(sent[key].binary, 'explicit-browser')
        assert.equal(manager.called, false)
        assert.equal(debug.calledWithMatch('Omitting browserVersion'), false)
      })
    })
  }
})
