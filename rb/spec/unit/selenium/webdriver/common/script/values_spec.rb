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
        let(:bridge) { Object.new }
        let(:values) { described_class.new(bridge) }

        def local(value)
          values.local_value(value).as_json
        end

        it 'passes primitives as execute_script does' do
          expect([nil, true, 1, 1.5, 'text', :sym].map { |value| local(value) }).to eq(
            [{'type' => 'null'}, {'type' => 'boolean', 'value' => true}, {'type' => 'number', 'value' => 1},
             {'type' => 'number', 'value' => 1.5}, {'type' => 'string', 'value' => 'text'},
             {'type' => 'string', 'value' => 'sym'}]
          )
        end

        it 'passes the numbers JSON cannot hold' do
          numbers = [Float::NAN, Float::INFINITY, -Float::INFINITY, -0.0].map { |value| local(value)['value'] }

          expect(numbers).to eq(%w[NaN Infinity -Infinity -0])
        end

        it 'passes a large integer as a number, as execute_script does' do
          expect(local(2**60)).to eq('type' => 'number', 'value' => 2**60)
        end

        it 'passes collections with string keys' do
          expect(local([1, {a: 'b'}])).to eq(
            'type' => 'array',
            'value' => [{'type' => 'number', 'value' => 1},
                        {'type' => 'object', 'value' => [['a', {'type' => 'string', 'value' => 'b'}]]}]
          )
        end

        it 'passes elements and shadow roots by reference' do
          expect(local(Element.new(bridge, 'el-1'))).to eq('sharedId' => 'el-1')
          expect(local(ShadowRoot.new(bridge, 'root-1'))).to eq('sharedId' => 'root-1')
        end

        it 'refuses what execute_script cannot pass' do
          expect { local(Object.new) }.to raise_error(ArgumentError, /Object cannot be passed/)
        end

        it 'returns primitives as execute_script does' do
          results = [{'type' => 'undefined'}, {'type' => 'null'}, {'type' => 'string', 'value' => 'a'},
                     {'type' => 'number', 'value' => 2}, {'type' => 'bigint', 'value' => '12'}, {'type' => 'function'}]

          expect(results.map { |result| values.from_remote(result) }).to eq([nil, nil, 'a', 2, 12, nil])
        end

        it 'returns the numbers JSON cannot hold as execute_script does' do
          numbers = %w[NaN Infinity -Infinity -0]
          results = numbers.map { |number| values.from_remote('type' => 'number', 'value' => number) }

          expect(results).to eq([nil, nil, nil, 0])
        end

        it 'returns collections' do
          result = {'type' => 'array', 'value' => [
            {'type' => 'object', 'value' => [['a', {'type' => 'boolean', 'value' => true}]]},
            {'type' => 'map', 'value' => [[{'type' => 'number', 'value' => 1}, {'type' => 'string', 'value' => 'x'}]]}
          ]}

          expect(values.from_remote(result)).to eq([{'a' => true}, {'1' => 'x'}])
        end

        it 'returns element and shadow root nodes as elements and shadow roots' do
          element = values.from_remote('type' => 'node', 'sharedId' => 'el-1', 'value' => {'nodeType' => 1})
          root = values.from_remote('type' => 'node', 'sharedId' => 'root-1',
                                    'value' => {'nodeType' => 11, 'mode' => 'open'})

          expect(element).to be_an(Element).and(have_attributes(ref: [:element, 'el-1']))
          expect(root).to be_a(ShadowRoot).and(have_attributes(ref: [:shadow_root, 'root-1']))
        end

        it 'returns other nodes as nil' do
          text = {'type' => 'node', 'sharedId' => 'text-1', 'value' => {'nodeType' => 3}}

          expect(values.from_remote(text)).to be_nil
        end
      end
    end
  end
end
