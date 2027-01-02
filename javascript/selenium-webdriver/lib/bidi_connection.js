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

const BiDi = require('../bidi')

/**
 * One BiDi connection per session, kept outside the WebDriver class itself so
 * it isn't a discoverable method on it — see
 * docs/decisions/17670-bidi-implementation-boundaries.md. Not re-exported from
 * the package's public entry point.
 *
 * Keyed by Session because Builder#build() and the driver it resolves to are
 * separate WebDriver objects for the same session.
 *
 * Stores the in-flight promise, not the resolved connection, so a second
 * concurrent call for the same session awaits the same creation instead of
 * racing its own and leaking whichever connection loses.
 * @type {WeakMap<object, Promise<BiDi>>}
 */
const connections = new WeakMap()

/**
 * Keyed by Session, like the connections, because a connection can also be
 * opened later from a driver that never saw the config.
 * @type {WeakMap<object, object>}
 */
const clientConfigs = new WeakMap()

// A failed connection only warns unless BiDi was explicitly requested.
async function openBidiConnection(session, clientConfig, required = false) {
  clientConfigs.set(session, clientConfig)
  if (!required && !session.getCapabilities().get('webSocketUrl')) {
    return
  }
  try {
    await connectionFor(session)
  } catch (err) {
    if (required) {
      throw err
    }
    process.emitWarning(`Could not open the BiDi connection: ${err.message}`, 'BiDiConnectionWarning')
  }
}

/**
 * Returns the BiDi connection for the driver's session, opening it if needed.
 * @param {object} driver
 * @returns {Promise<BiDi>}
 */
async function getBidiConnection(driver) {
  return connectionFor(await driver.getSession())
}

function connectionFor(session) {
  if (!connections.has(session)) {
    connections.set(session, createConnection(session))
  }
  return connections.get(session)
}

async function createConnection(session) {
  const webSocketUrl = session.getCapabilities().get('webSocketUrl')
  if (!webSocketUrl) {
    throw new Error('WebDriver instance must support BiDi protocol')
  }
  // A browser without BiDi support can echo back the requested `true` instead of a URL.
  // The value is left out of the message because a URL can contain credentials.
  if (typeof webSocketUrl !== 'string' || !/^wss?:\/\//i.test(webSocketUrl) || !URL.canParse(webSocketUrl)) {
    throw new Error('the remote end did not return a valid webSocketUrl')
  }
  const bidi = new BiDi(webSocketUrl.replace('localhost', '127.0.0.1'), clientConfigs.get(session))
  await bidi.waitForConnection()
  return bidi
}

/**
 * Closes `session`'s BiDi connection, if one was ever opened. A no-op
 * otherwise — must not lazily create a connection just to close it.
 *
 * Callers (e.g. quit()) invoke this fire-and-forget, so it must never reject:
 * if the original connection attempt itself had failed, `pending` is already
 * rejected and there is nothing live to close.
 * @param {./session.Session} session The session whose BiDi connection should be closed.
 * @returns {Promise<void>} A promise that always resolves, once any open connection
 *     has been closed (or immediately, if none was ever opened).
 */
async function closeBidiConnection(session) {
  const pending = connections.get(session)
  if (pending === undefined) {
    return
  }
  connections.delete(session)
  try {
    const connection = await pending
    await connection.close()
  } catch {
    // Nothing to close — the original connection attempt failed.
  }
}

module.exports = { openBidiConnection, getBidiConnection, closeBidiConnection }
