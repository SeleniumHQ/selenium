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

require 'json'
require 'securerandom'
require 'timeout'
require_relative 'script/values'
require_relative 'script/scope'
require_relative 'script/pinned_script'
require_relative 'script/legacy_entry'
require_relative 'script/console_message'
require_relative 'script/javascript_error'
require_relative 'script/dom_mutation'
require_relative 'script/handlers'

module Selenium
  module WebDriver
    #
    # Runs scripts, and handles the console messages, errors, DOM changes and other events of pages, in a BiDi
    # session; reached through Driver#script.
    #
    # Every script given as source is a JavaScript function expression, such as "(a, b) => a + b"; its arguments
    # are its parameters. A window_handle: limits an operation to one window and its frames, and a user_context: limits
    # #pin and the handlers to the windows of one user context. Without them, #execute runs in the current window, or
    # the frame switched to, and #pin and the handlers apply to every window, present and future. A sandbox: names an
    # isolated world, which shares the page's DOM but not its globals.
    #

    class Script
      # @api private
      REFERENCE = 'https://www.selenium.dev/documentation/warnings/bidi-implementation/'

      MUTATION_TYPES = %i[attributes child_list character_data].freeze
      # Scripts Selenium injects on its own behalf stay out of the page's globals
      SANDBOX = 'selenium'
      PINNED = "globalThis[Symbol.for('selenium.pinned')]"
      # OPTIONS is replaced with the observer's options
      MUTATION_OBSERVER = <<~JS
        (emit) => {
          const elements = (nodes) => Array.from(nodes).filter((node) => node.nodeType === Node.ELEMENT_NODE);
          const shape = (record) => {
            const {type, target, attributeName, oldValue} = record;
            if (type === 'attributes') {
              return {kind: 'attributes', element: target, attributeName, oldValue,
                      newValue: target.getAttributeNS(record.attributeNamespace, attributeName)};
            }
            if (type === 'characterData') {
              return {kind: 'character_data', element: target.parentElement, oldValue, newValue: target.data};
            }
            return {kind: 'child_list', element: target, addedNodes: elements(record.addedNodes),
                    removedNodes: elements(record.removedNodes)};
          };
          new MutationObserver((records) => records.forEach((record) => emit(shape(record))))
            .observe(document, OPTIONS);
        }
      JS
      private_constant :MUTATION_TYPES, :SANDBOX, :PINNED, :MUTATION_OBSERVER

      # @api private
      # @raise [Error::JavascriptError] if the script threw
      def self.check(result)
        return result unless result.is_a?(BiDi::Protocol::Script::EvaluationResultException)

        details = result.exception_details
        trace = JavaScriptError.format(BiDi::Serialization::Record::Serializable.as_json(details.stack_trace))
        raise Error::JavascriptError, [details.text, trace].compact.join("\n")
      end

      # @api private
      def initialize(bridge)
        @bridge = bridge
        @script = bridge.bidi_script
        @values = Values.new(bridge)
        @handlers = Handlers.new(bridge, @values)
      end

      #
      # Runs a script and returns its result, once a promise it returns settles. Arguments and results are
      # converted as Driver#execute_script converts them.
      #
      # @example
      #   driver.script.execute('(a, b) => a + b', 1, 2)
      #   driver.script.execute('return document.title', body: true)
      #
      # @param script [String, PinnedScript] a function expression, or what #pin returned to invoke that script
      # @param args [Array] its arguments
      # @param window_handle [String] the window to run in, instead of the current window or frame
      # @param sandbox [String] the isolated world to run in; a pinned script runs in its own
      # @param body [Boolean] takes the script as a function body, as Driver#execute_script does
      # @param timeout [Numeric] seconds to wait for the result, instead of the session's script timeout
      # @raise [Error::JavascriptError] if the script throws
      # @raise [Error::ScriptTimeoutError] if the result does not arrive in time; the script keeps running
      # @return [Object]
      #

      def execute(script, *args, window_handle: nil, sandbox: nil, body: false, timeout: nil)
        context = window_handle || @bridge.current_context
        if script.is_a?(PinnedScript)
          raise ArgumentError, 'body: applies to a script source, not to a pinned script' if body

          return execute_pinned(script, args, context, sandbox, timeout)
        end

        run(body ? "function () {\n#{script}\n}" : script, args, context, sandbox, timeout)
      end

      #
      # Keeps a script on every page loaded from now on, run before the page's own scripts. A script that declares
      # a parameter is kept to be invoked by passing what this returns to #execute; one that declares none runs
      # itself on each load, and #execute runs it again. Pages already loaded get it from the first #execute there.
      #
      # @example
      #   displayed = driver.script.pin('(el) => el.offsetParent !== null')
      #   driver.script.execute(displayed, element)
      #
      # @param script [String] a function expression
      # @param window_handle [String] limits it to the later loads of one window
      # @param user_context [String] limits it to the later loads of the windows of one user context
      # @param sandbox [String] the isolated world to keep it in
      # @raise [Error::JavascriptError] if the script does not compile, such as a function body; nothing is pinned
      # @return [PinnedScript] to pass to #execute and #unpin
      #

      def pin(script, window_handle: nil, user_context: nil, sandbox: nil)
        scope = Scope.of(window_handle, user_context)
        compile(script, window_handle || @bridge.current_context)
        key = SecureRandom.uuid
        id = @script.add_preload_script(function_declaration: preload(script, key), contexts: scope.contexts,
                                        user_contexts: scope.user_contexts, sandbox: sandbox || unset).script
        PinnedScript.new(id: id, key: key, source: script, sandbox: sandbox)
      end

      #
      # Stops a pinned script from reaching pages loaded from now on; pages it already reached keep it.
      #
      # @param pinned [PinnedScript] what #pin returned
      #

      def unpin(pinned)
        return unless pinned.pinned?

        @script.remove_preload_script(script: pinned.id)
        pinned.unpin!
        nil
      end

      #
      # @yieldparam message [ConsoleMessage]
      # @param window_handle [String] limits it to one window and its frames
      # @param user_context [String] limits it to the windows of one user context
      # @return [Object] the handle to pass to #remove_console_message_handler
      #

      def add_console_message_handler(window_handle: nil, user_context: nil, &block)
        @handlers.add_log_handler(:console_message, Scope.of(window_handle, user_context), block)
      end

      # @param handle [Object] what #add_console_message_handler returned; one no longer held is ignored
      def remove_console_message_handler(handle)
        @handlers.remove(:console_message, handle)
      end

      #
      # @yieldparam error [JavaScriptError]
      # @param window_handle [String] limits it to one window and its frames
      # @param user_context [String] limits it to the windows of one user context
      # @return [Object] the handle to pass to #remove_javascript_error_handler
      #

      def add_javascript_error_handler(window_handle: nil, user_context: nil, &block)
        @handlers.add_log_handler(:javascript_error, Scope.of(window_handle, user_context), block)
      end

      # @param handle [Object] what #add_javascript_error_handler returned; one no longer held is ignored
      def remove_javascript_error_handler(handle)
        @handlers.remove(:javascript_error, handle)
      end

      #
      # Handles changes to the DOM of the pages loaded now, and of those loaded later.
      #
      # @example
      #   driver.script.add_dom_mutation_handler(types: [:attributes]) { |mutation| puts mutation.attribute_name }
      #
      # @param types [Array<Symbol>] :attributes, :child_list and :character_data; all of them by default
      # @param window_handle [String] limits it to one window and its frames
      # @param user_context [String] limits it to the windows of one user context
      # @yieldparam mutation [DomMutation]
      # @return [Object] the handle to pass to #remove_dom_mutation_handler
      #

      def add_dom_mutation_handler(types: nil, window_handle: nil, user_context: nil, &block)
        types = Array(types)
        unknown = types - MUTATION_TYPES
        raise ArgumentError, "unknown mutation types #{unknown}; use #{MUTATION_TYPES}" unless unknown.empty?

        types = MUTATION_TYPES if types.empty?
        @handlers.add_channel_handler(:dom_mutation, mutation_observer(types), block,
                                      scope: Scope.of(window_handle, user_context), sandbox: SANDBOX, persistent: true)
      end

      # @param handle [Object] what #add_dom_mutation_handler returned; one no longer held is ignored
      def remove_dom_mutation_handler(handle)
        @handlers.remove(:dom_mutation, handle)
      end

      #
      # Handles the events a page-side script emits. The script is called with an emit function; each value it is
      # called with reaches the handler converted as Driver#execute_script converts results. The script runs now,
      # and again on each later load unless persistent: is false. Removing the handler does not stop a script
      # already running in a page.
      #
      # @example
      #   driver.script.add_event_handler(
      #     "(emit) => new PerformanceObserver(l => emit(l.getEntries())).observe({type: 'paint'})"
      #   ) { |entries, window_handle| puts entries }
      #
      # @param script [String] a function expression, called with an emit function
      # @param window_handle [String] limits it to one window and its frames
      # @param user_context [String] limits it to the windows of one user context
      # @param sandbox [String] the isolated world to run the script in
      # @param persistent [Boolean] false runs it only in the pages loaded now
      # @yieldparam value [Object] what the script emitted
      # @yieldparam window_handle [String, nil] the window it was emitted in
      # @return [Object] the handle to pass to #remove_event_handler
      #

      def add_event_handler(script, window_handle: nil, user_context: nil, sandbox: nil, persistent: true, &block)
        @handlers.add_channel_handler(:event, script, block, scope: Scope.of(window_handle, user_context),
                                                             sandbox: sandbox, persistent: persistent)
      end

      # @param handle [Object] what #add_event_handler returned; one no longer held is ignored
      def remove_event_handler(handle)
        @handlers.remove(:event, handle)
      end

      private

      def run(declaration, args, context, sandbox, timeout)
        @values.from_remote(Script.check(call(declaration, args, context, sandbox, timeout)).result)
      end

      def call(declaration, args, context, sandbox, timeout)
        target = BiDi::Protocol::Script::ContextTarget.new(context: context, sandbox: sandbox || unset)
        arguments = args.map { |arg| @values.local_value(arg) }
        timeout ||= @bridge.script_timeout
        # BiDi has no script timeout, so the binding stops waiting for the result. Timeout.timeout does not limit 0,
        # so then a promise is left unawaited and times out, as in Driver#execute_script
        wait = !timeout&.zero?
        result = Timeout.timeout(timeout) do
          @script.call_function(function_declaration: declaration, await_promise: wait, target: target,
                                arguments: arguments)
        end
        raise Timeout::Error if !wait && promise?(result)

        result
      rescue Timeout::Error
        raise Error::ScriptTimeoutError, "script did not return a result within #{timeout} seconds"
      end

      # Only the first call on a page the pinned script has not reached carries its source
      def execute_pinned(pinned, args, context, sandbox, timeout)
        raise ArgumentError, "#{pinned.inspect} cannot be executed" unless pinned.pinned?
        if sandbox && sandbox != pinned.sandbox
          raise ArgumentError, 'a pinned script runs in the sandbox it was pinned with'
        end

        found, value = run(invoke(pinned), args, context, pinned.sandbox, timeout)
        return value if found

        run(install(pinned), args, context, pinned.sandbox, timeout)
      end

      def preload(source, key)
        <<~JS
          function () {
          #{keep(source, key)}
            if (pinned.length === 0) pinned();
          }
        JS
      end

      # Returns a promise only when the pinned script does, so a timeout of 0 treats both alike. The tag, unlike
      # instanceof, also finds a promise made in another frame.
      def invoke(pinned)
        <<~JS
          function (...args) {
            const pinned = #{PINNED}?.get(#{pinned.key.to_json});
            if (!pinned) return [false];
            const value = pinned(...args);
            const promise = Object.prototype.toString.call(value) === '[object Promise]';
            return promise ? value.then((resolved) => [true, resolved]) : [true, value];
          }
        JS
      end

      # The remote end only evaluates a preload script on a later load, so the browser compiles it here; the early
      # return keeps it from running
      def compile(source, context)
        Script.check(call("function () { return; (\n#{source}\n); }", [], context, SANDBOX, nil))
      end

      def install(pinned)
        <<~JS
          function (...args) {
          #{keep(pinned.source, pinned.key)}
            return pinned(...args);
          }
        JS
      end

      def keep(source, key)
        <<~JS.chomp
          const pinned = (
          #{source}
          );
          (#{PINNED} ??= new Map()).set(#{key.to_json}, pinned);
        JS
      end

      def mutation_observer(types)
        attributes = types.include?(:attributes)
        character_data = types.include?(:character_data)
        options = {subtree: true, childList: types.include?(:child_list), attributes: attributes,
                   attributeOldValue: attributes, characterData: character_data, characterDataOldValue: character_data}
        MUTATION_OBSERVER.sub('OPTIONS', JSON.generate(options))
      end

      def promise?(result) = result.respond_to?(:result) && result.result.type == 'promise'

      def unset = BiDi::Serialization::UNSET
    end # Script
  end # WebDriver
end # Selenium
