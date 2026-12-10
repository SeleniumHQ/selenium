# frozen_string_literal: true

# Licensed to the Software Freedom Conservancy (SFC) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The SFC licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

require File.expand_path('../../spec_helper', __dir__)
require File.expand_path('../../../../../../lib/selenium/webdriver/bidi/protocol', __dir__)

module Selenium
  module WebDriver
    class Script
      describe Values do
        let(:bridge) { Remote::Bridge.new(http_client: nil) }
        let(:values) { described_class.new(bridge) }
        let(:element_key) { Element::ELEMENT_KEY }

        def local(*args)
          values.arguments(args).map(&:as_json)
        end

        def remote(type, value = nil, **extra)
          keys = {shared_id: 'sharedId', internal_id: 'internalId'}
          {'type' => type, 'value' => value, **extra.transform_keys(keys)}.compact
        end

        def with_contexts(parents)
          tree = Struct.new(:parents) do
            def get_tree(root:, max_depth:)
              raise Error::NoSuchFrameError, root unless parents.key?(root) && max_depth.zero?

              Struct.new(:contexts).new([Struct.new(:parent).new(parents[root])])
            end
          end
          bridge.define_singleton_method(:bidi_browsing_context) { tree.new(parents) }
        end

        it 'passes primitives as execute_script does' do
          expect(local(nil, true, 1, 1.5, 'text', :sym)).to eq(
            [{'type' => 'null'}, {'type' => 'boolean', 'value' => true}, {'type' => 'number', 'value' => 1},
             {'type' => 'number', 'value' => 1.5}, {'type' => 'string', 'value' => 'text'},
             {'type' => 'string', 'value' => 'sym'}]
          )
        end

        it 'passes a large integer as a number, as execute_script does' do
          expect(local(2**60)).to eq([{'type' => 'number', 'value' => 2**60}])
        end

        it 'refuses the numbers JSON cannot hold, as execute_script does' do
          expect { local(Float::NAN) }.to raise_error(JSON::GeneratorError)
        end

        it 'passes other objects as the JSON they generate, as execute_script does' do
          expect(local(Time.at(0).utc)).to eq([{'type' => 'string', 'value' => '1970-01-01 00:00:00 UTC'}])
        end

        it 'passes collections with string keys' do
          expect(local([1, {a: 'b'}])).to eq(
            [{'type' => 'array',
              'value' => [{'type' => 'number', 'value' => 1},
                          {'type' => 'object', 'value' => [['a', {'type' => 'string', 'value' => 'b'}]]}]}]
          )
        end

        it 'passes elements and shadow roots by reference' do
          expect(local(Element.new(bridge, 'el-1'), ShadowRoot.new(bridge, 'root-1')))
            .to eq([{'sharedId' => 'el-1'}, {'sharedId' => 'root-1'}])
        end

        it 'refuses a window, which BiDi cannot pass' do
          expect { local(described_class::WINDOW_KEY => 'win-1') }.to raise_error(ArgumentError, /window/)
          expect { local(described_class::FRAME_KEY => 'frame-1') }.to raise_error(ArgumentError, /window/)
        end

        it 'returns primitives as execute_script does' do
          results = [remote('undefined'), remote('null'), remote('string', 'a'), remote('number', 2),
                     remote('boolean', false)]

          expect(results.map { |result| values.from_remote(result) }).to eq([nil, nil, 'a', 2, false])
        end

        it 'returns the numbers JSON cannot hold as execute_script does' do
          results = %w[NaN Infinity -Infinity -0].map { |number| values.from_remote(remote('number', number)) }

          expect(results).to eq([nil, nil, nil, 0])
        end

        it 'returns an empty object for a value with no enumerable properties BiDi reports' do
          types = %w[bigint symbol function date regexp map set error promise typedarray proxy]
          results = types.map { |type| values.from_remote(remote(type, type == 'map' ? [['a', remote('null')]] : 'x')) }

          expect(results).to all(eq({}))
        end

        it 'returns lists as arrays and objects as hashes' do
          result = remote('array', [remote('object', [['a', remote('boolean', true)]]),
                                    remote('nodelist', []), remote('htmlcollection', [])])

          expect(values.from_remote(result)).to eq([{'a' => true}, [], []])
        end

        it 'repeats a value BiDi sends once in full' do
          first = remote('object', [['a', remote('number', 1)]], internal_id: 'obj-1')
          result = remote('array', [first, remote('object', internal_id: 'obj-1')])

          expect(values.from_remote(result)).to eq([{'a' => 1}, {'a' => 1}])
        end

        it 'raises a javascript error for a value that contains itself, as execute_script does' do
          cyclic = remote('object', [['self', remote('object', internal_id: 'obj-1')]], internal_id: 'obj-1')

          expect { values.from_remote(cyclic) }.to raise_error(Error::JavascriptError, /cyclic/)
        end

        it 'returns element and shadow root nodes as elements and shadow roots' do
          element = values.from_remote(remote('node', {'nodeType' => 1}, shared_id: 'el-1'))
          root = values.from_remote(remote('node', {'nodeType' => 11, 'mode' => 'open'}, shared_id: 'root-1'))

          expect(element).to be_an(Element).and(have_attributes(ref: [:element, 'el-1']))
          expect(root).to be_a(ShadowRoot).and(have_attributes(ref: [:shadow_root, 'root-1']))
        end

        it 'returns other nodes as empty objects' do
          text = remote('node', {'nodeType' => 3}, shared_id: 'text-1')
          fragment = remote('node', {'nodeType' => 11}, shared_id: 'fragment-1')

          expect([text, fragment].map { |node| values.from_remote(node) }).to eq([{}, {}])
        end

        it 'returns an object holding an element reference as an element, as execute_script does' do
          result = remote('object', [[element_key, remote('string', 'el-1')]])

          expect(values.from_remote(result)).to be_an(Element).and(have_attributes(ref: [:element, 'el-1']))
        end

        it 'returns window and frame references, and raises for a window that is gone' do
          with_contexts('win-1' => nil, 'frame-1' => 'win-1')

          expect(values.from_remote(remote('window', {'context' => 'win-1'})))
            .to eq(described_class::WINDOW_KEY => 'win-1')
          expect(values.from_remote(remote('window', {'context' => 'frame-1'})))
            .to eq(described_class::FRAME_KEY => 'frame-1')
          expect { values.from_remote(remote('window', {'context' => 'gone'})) }
            .to raise_error(Error::StaleElementReferenceError)
        end

        it 'logs what a script cannot return as nil' do
          cyclic = remote('object', [['self', remote('object', internal_id: 'obj-1')]], internal_id: 'obj-1')

          expect(values.logged(cyclic)).to be_nil
        end
      end
    end
  end
end
