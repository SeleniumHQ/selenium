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

// The WebDriver JSON clone, leaving elements, shadow roots and windows for BiDi to serialize as references.
// Returns ['success', clone], or [error code, message] where Classic execute script returns an error.
function jsonClone(value) {
  const tag = (v) => Object.prototype.toString.call(v).slice(8, -1)
  const collections = [
    'Arguments',
    'DOMTokenList',
    'FileList',
    'HTMLAllCollection',
    'HTMLCollection',
    'HTMLFormControlsCollection',
    'HTMLOptionsCollection',
    'NodeList',
  ]

  class Refusal {
    constructor(error, message) {
      this.error = error
      this.message = message
    }
  }

  const inactive = (node) => node.ownerDocument.defaultView?.document !== node.ownerDocument
  const stale = (element) => !element.isConnected || inactive(element)
  const seen = []

  const clone = (v, key = '') => {
    if (v === undefined || v === null) {
      return null
    }
    if (['boolean', 'number', 'string'].includes(typeof v)) {
      return v
    }
    // Checked first, since a cross-origin window throws on reading nodeType and hides its toString tag
    if (v.window === v) {
      // Only a discarded browsing context has no top; a closing one still has one, and is still returned
      if (v.top === null) {
        throw new Refusal('stale element reference', 'the browsing context of the window has been discarded')
      }
      return v
    }
    if (v.nodeType === 1 && tag(v).endsWith('Element')) {
      if (stale(v)) {
        throw new Refusal('stale element reference', 'the element is no longer attached to the DOM')
      }
      return v
    }
    if (tag(v) === 'ShadowRoot') {
      if (stale(v.host) || inactive(v)) {
        throw new Refusal('detached shadow root', 'the shadow root is detached from the DOM')
      }
      return v
    }
    if (Object.prototype.hasOwnProperty.call(v, 'toJSON')) {
      const toJSON = v.toJSON
      // The spec leaves this result for the JSON serialization of the response, which passes it the key, and
      // omits the property when it serializes to nothing
      if (typeof toJSON === 'function') {
        const serialized = JSON.parse(JSON.stringify({ [key]: Reflect.apply(toJSON, v, []) }))
        return Object.prototype.hasOwnProperty.call(serialized, key) ? serialized[key] : undefined
      }
    }
    if (seen.includes(v)) {
      throw new Refusal('javascript error', 'cyclic object value')
    }
    seen.push(v)
    const list = Array.isArray(v) || collections.includes(tag(v))
    const result = list ? new Array(v.length) : {}
    for (const name in v) {
      const cloned = clone(v[name], name)
      if (cloned !== undefined || list) {
        result[name] = cloned
      }
    }
    seen.pop()
    return result
  }

  try {
    return ['success', clone(value) ?? null]
  } catch (error) {
    if (error instanceof Refusal) {
      return [error.error, error.message]
    }
    throw error
  }
}
