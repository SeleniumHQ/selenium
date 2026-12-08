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

module Selenium
  module WebDriver
    class Script
      #
      # Converts script arguments to BiDi values and results back, as Driver#execute_script converts them.
      #
      # @api private
      #

      class Values
        MAX_SAFE_INTEGER = 9_007_199_254_740_991
        SPECIAL_NUMBERS = {'NaN' => Float::NAN, '-0' => -0.0, 'Infinity' => Float::INFINITY,
                           '-Infinity' => -Float::INFINITY}.freeze
        LISTS = %w[array set nodelist htmlcollection].freeze
        # JSON.stringify drops these, so execute_script returns them as null
        WITHOUT_JSON_FORM = %w[undefined null function symbol].freeze
        ELEMENT_NODE = 1
        DOCUMENT_FRAGMENT_NODE = 11
        WINDOW_KEY = 'window-fcc6-11e5-b4f8-330a88ab9d7f'

        def initialize(bridge)
          @bridge = bridge
        end

        def local_value(value)
          script = BiDi::Protocol::Script
          case value
          when nil then script::NullValue.new
          when true, false then script::BooleanValue.new(value: value)
          when Numeric then number(value)
          when String, Symbol then script::StringValue.new(value: value.to_s)
          when Array, Hash then collection(value)
          when Element, ShadowRoot then script::SharedReference.new(shared_id: value.ref.last)
          else raise ArgumentError, "#{value.class} cannot be passed to a script"
          end
        end

        # @param remote [BiDi::Protocol::Script::RemoteValue, Hash] as typed, or as JSON
        def from_remote(remote)
          remote = BiDi::Serialization::Record::Serializable.as_json(remote)
          type = remote['type']
          value = remote['value']
          case type
          when *WITHOUT_JSON_FORM then nil
          when 'string', 'boolean', 'date' then value
          when 'number' then SPECIAL_NUMBERS.fetch(value, value)
          when 'bigint' then Integer(value)
          else structured(type, remote)
          end
        end

        private

        def structured(type, remote)
          value = remote['value']
          case type
          when *LISTS then Array(value).map { |item| from_remote(item) }
          when 'object', 'map' then entries(value)
          when 'node' then node(remote)
          when 'window' then {WINDOW_KEY => value['context']}
          else {}
          end
        end

        def collection(value)
          script = BiDi::Protocol::Script
          return script::ArrayLocalValue.new(value: value.map { |item| local_value(item) }) if value.is_a?(Array)

          script::ObjectLocalValue.new(value: value.map { |key, item| [key.to_s, local_value(item)] })
        end

        def number(value)
          script = BiDi::Protocol::Script
          return script::NumberValue.new(value: float(value)) if value.is_a?(Float)
          return script::NumberValue.new(value: value) if value.abs <= MAX_SAFE_INTEGER

          script::BigIntValue.new(value: value.to_s)
        end

        def float(value)
          if value.nan? then 'NaN'
          elsif value.infinite? then value.positive? ? 'Infinity' : '-Infinity'
          elsif value.zero? && (1 / value).negative? then '-0'
          else value
          end
        end

        def entries(pairs)
          Array(pairs).each_with_object({}) do |(key, item), hash|
            hash[key.is_a?(String) ? key : from_remote(key).to_s] = from_remote(item)
          end
        end

        def node(remote)
          shared_id = remote['sharedId']
          properties = remote['value'] || {}
          return unless shared_id

          case properties['nodeType']
          when ELEMENT_NODE then Remote::Bridge.element_class.new(@bridge, shared_id)
          # Only a shadow root carries a mode; other fragments have no classic equivalent
          when DOCUMENT_FRAGMENT_NODE then ShadowRoot.new(@bridge, shared_id) if properties.key?('mode')
          end
        end
      end # Values
    end # Script
  end # WebDriver
end # Selenium
