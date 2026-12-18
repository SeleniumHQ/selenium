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
      # Converts script arguments and results as the WebDriver specification's Execute Script does: a result is cloned
      # in the page by the specification's algorithm, then unwrapped by the code that unwraps a Classic result.
      #
      # @api private
      #

      class Values
        # JSON has no NaN or Infinity, so execute_script returns them as null, and -0 as 0
        SPECIAL_NUMBERS = {'NaN' => nil, '-0' => 0, 'Infinity' => nil, '-Infinity' => nil}.freeze
        LISTS = %w[array nodelist htmlcollection].freeze
        ELEMENT_NODE = 1
        DOCUMENT_FRAGMENT_NODE = 11
        WINDOW_KEY = 'window-fcc6-11e5-b4f8-330a88ab9d7f'
        FRAME_KEY = 'frame-075b-4da1-b6ba-e579c2d3230a'
        # Read in ways a cross-origin window allows, and each listed once, since BiDi names the context of a repeated
        # value only the first time
        REACHABLE_WINDOWS = <<~JS
          [...new Set([window, opener, ...(function tree(w) {
            return [w, ...Array.from({length: w.length}, (_, i) => tree(w[i])).flat()];
          })(top)])].filter((w) => w)
        JS
        private_constant :REACHABLE_WINDOWS

        def initialize(bridge)
          @bridge = bridge
        end

        def arguments(args, target)
          JSON.parse(JSON.generate(args)).map { |arg| local_value(arg, target) }
        end

        # Only a thenable is awaited, so a timeout of 0 lets any other result return. The arguments are cloned only to
        # refuse, before the script runs, what a Classic driver refuses, such as an element no longer on the page.
        def cloning(declaration)
          <<~JS
            function () {
              return ((declaration, clone, self, args) => {
                const checked = clone(args);
                if (checked[0] !== 'success') return checked;
                const result = declaration.apply(self, args);
                return typeof result?.then === 'function' ? Promise.resolve(result).then(clone) : clone(result);
              })(
            #{declaration}
            , #{clone_atom}, this, arguments);
            }
          JS
        end

        def emitting(source)
          <<~JS
            function () {
              return ((handler, clone, emit) => handler((value) => emit(clone(value))))(
            #{source}
            , #{clone_atom}, arguments[0]);
            }
          JS
        end

        def result(remote)
          status, value = from_remote(remote)
          return value if status == 'success'

          error = (Error.for_error(status) || Error::WebDriverError).new(value)
          raise error
        end

        def from_remote(remote)
          @bridge.unwrap_script_result(clone(BiDi::Serialization::Record::Serializable.as_json(remote), [], {}))
        end

        # A console call takes values a script cannot return, such as a cyclic object; those stand in as nil
        def logged(remote)
          from_remote(remote)
        rescue Error::JavascriptError, Error::StaleElementReferenceError
          nil
        end

        private

        # The JSON clone of the WebDriver spec, run in the page, which alone can tell whether an element is still
        # attached, call a toJSON, or read the properties of a typed array
        def clone_atom = @clone_atom ||= Atoms.read(:jsonClone).strip

        def local_value(value, target)
          script = BiDi::Protocol::Script
          case value
          when nil then script::NullValue.new
          when true, false then script::BooleanValue.new(value: value)
          when Numeric then script::NumberValue.new(value: value)
          when String then script::StringValue.new(value: value)
          when Array then script::ArrayLocalValue.new(value: value.map { |item| local_value(item, target) })
          else object(value, target)
          end
        end

        def object(hash, target)
          reference = hash[Element::ELEMENT_KEY] || hash[ShadowRoot::ROOT_KEY]
          return BiDi::Protocol::Script::SharedReference.new(shared_id: reference) if reference
          return window_reference(hash[WINDOW_KEY], target, Error::NoSuchWindowError) if hash.key?(WINDOW_KEY)
          return window_reference(hash[FRAME_KEY], target, Error::NoSuchFrameError) if hash.key?(FRAME_KEY)

          BiDi::Protocol::Script::ObjectLocalValue.new(value: hash.map { |key, item| [key, local_value(item, target)] })
        end

        # BiDi takes a window only by the handle of one a script returned in the same realm, and gives a handle only to
        # the whole result, so the window is found first and then returned alone
        def window_reference(context, target, error)
          windows = in_page("() => #{REACHABLE_WINDOWS}", target)['value']
          index = windows.index { |window| window.dig('value', 'context') == context }
          raise error, "a script on this page cannot reach window #{context}" unless index

          handle = in_page("() => #{REACHABLE_WINDOWS}[#{index}]", target, result_ownership: :root)['handle']
          BiDi::Protocol::Script::RemoteObjectReference.new(handle: handle)
        end

        def in_page(declaration, target, **)
          reply = Script.classic_errors do
            @bridge.bidi_script.call_function(function_declaration: declaration, await_promise: false,
                                              target: target, **)
          end
          BiDi::Serialization::Record::Serializable.as_json(Script.check(reply).result)
        end

        def clone(remote, ancestors, seen)
          remote = first_sent(remote, ancestors, seen)
          value = remote['value']
          case remote['type']
          when 'undefined', 'null' then nil
          when 'string', 'boolean' then value
          when 'number' then SPECIAL_NUMBERS.fetch(value, value)
          when 'node' then node(remote)
          when 'window' then window(value['context'])
          else properties(remote, ancestors + [remote['internalId']], seen)
          end
        end

        # A value BiDi sends more than once carries its contents only the first time, and one that repeats an ancestor
        # is a cycle
        def first_sent(remote, ancestors, seen)
          id = remote['internalId']
          return remote unless id
          raise Error::JavascriptError, 'cyclic object value' if ancestors.include?(id)

          seen[id] ||= remote
        end

        # BiDi reports the enumerable properties of only lists and plain objects
        def properties(remote, ancestors, seen)
          value = remote['value']
          case remote['type']
          when *LISTS then Array(value).map { |item| clone(item, ancestors, seen) }
          when 'object' then Array(value).to_h { |key, item| [key, clone(item, ancestors, seen)] }
          else {}
          end
        end

        def node(remote)
          properties = remote['value'] || {}
          case properties['nodeType']
          when ELEMENT_NODE then {Element::ELEMENT_KEY => remote['sharedId']}
          # Only a shadow root carries a mode
          when DOCUMENT_FRAGMENT_NODE then properties.key?('mode') ? {ShadowRoot::ROOT_KEY => remote['sharedId']} : {}
          else {}
          end
        end

        # The tree names the parent that makes it a frame, and refuses a destroyed context
        def window(context)
          parent = @bridge.bidi_browsing_context.get_tree(root: context, max_depth: 0).contexts.first.parent
          {(parent.nil? || BiDi::Serialization::UNSET.equal?(parent) ? WINDOW_KEY : FRAME_KEY) => context}
        rescue Error::NoSuchFrameError
          raise Error::StaleElementReferenceError, "the browsing context of window #{context} is gone"
        end
      end # Values
    end # Script
  end # WebDriver
end # Selenium
