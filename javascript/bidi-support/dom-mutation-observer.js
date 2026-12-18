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

function observeDomMutations(emit, kinds) {
  const observed = kinds && kinds.length ? kinds : ['attributes', 'child_list', 'character_data']
  const attributes = observed.includes('attributes')
  const characterData = observed.includes('character_data')
  const liveValue = (record) =>
    record.type === 'attributes'
      ? record.target.getAttributeNS(record.attributeNamespace, record.attributeName)
      : record.target.data
  // A record has no new value: it is the next change's old value, or the live value for the last change.
  const newValues = (records) => {
    const following = new Map()
    const values = []
    for (let i = records.length - 1; i >= 0; i--) {
      const record = records[i]
      if (record.type === 'childList') continue
      const key = record.type === 'attributes' ? JSON.stringify([record.attributeNamespace, record.attributeName]) : 'data'
      const pending = following.get(record.target) || new Map()
      following.set(record.target, pending)
      values[i] = pending.has(key) ? pending.get(key) : liveValue(record)
      pending.set(key, record.oldValue)
    }
    return values
  }
  const isElement = (node) => node !== null && node.nodeType === Node.ELEMENT_NODE
  const elements = (nodes) => Array.from(nodes).filter(isElement)
  const shape = (record, value) => {
    const { type, target, attributeName, attributeNamespace, oldValue } = record
    if (type === 'attributes') {
      return { kind: 'attributes', element: target, attributeName, attributeNamespace, oldValue, value }
    }
    if (type === 'characterData') {
      return { kind: 'character_data', element: target.parentElement, oldValue, value }
    }
    return {
      kind: 'child_list',
      element: target,
      addedElements: elements(record.addedNodes),
      removedElements: elements(record.removedNodes),
    }
  }
  const present = (record) => Object.fromEntries(Object.entries(record).filter(([, value]) => value !== null))
  new MutationObserver((records) => {
    const values = newValues(records)
    const batch = records
      .map((record, i) => shape(record, values[i]))
      .filter((record) => isElement(record.element))
      .map(present)
    if (batch.length) emit(batch)
  }).observe(document, {
    subtree: true,
    childList: observed.includes('child_list'),
    attributes,
    attributeOldValue: attributes,
    characterData,
    characterDataOldValue: characterData,
  })
}
