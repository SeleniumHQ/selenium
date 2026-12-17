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
require_relative 'script/values'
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
    # are its parameters. A window_handle: limits an operation to one window and its frames. Without one, #execute runs
    # in the current window, or the frame switched to, and #pin and the handlers apply to every window, present and
    # future. A sandbox: names an isolated world, which shares the page's DOM but not its globals.
    #

    class Script
      # @api private
      REFERENCE = 'https://www.selenium.dev/documentation/warnings/bidi-implementation/'

      MUTATION_TYPES = %i[attributes child_list character_data].freeze
      # Scripts Selenium injects on its own behalf stay out of the page's globals
      SANDBOX = 'selenium'
      PINNED = "globalThis[Symbol.for('selenium.pinned')]"
      Pin = Data.define(:id, :key, :sandbox)
      private_constant :MUTATION_TYPES, :SANDBOX, :PINNED, :Pin

      # @api private
      # @raise [Error::JavascriptError] if the script threw
      def self.check(result)
        return result unless result.is_a?(BiDi::Protocol::Script::EvaluationResultException)

        details = result.exception_details
        trace = JavaScriptError.format(BiDi::Serialization::Record::Serializable.as_json(details.stack_trace))
        raise Error::JavascriptError, [details.text, trace].compact.join("\n")
      end

      # @api private
      # Raises the errors of Driver#execute_script for a window, or the page of an element, that is gone
      def self.classic_errors
        yield
      rescue Error::NoSuchFrameError => e
        raise Error::NoSuchWindowError, e.message
      rescue Error::NoSuchNodeError => e
        raise Error::StaleElementReferenceError, e.message
      end

      # @api private
      def initialize(bridge)
        @bridge = bridge
        @script = bridge.bidi_script
        @values = Values.new(bridge)
        @handlers = Handlers.new(bridge, @values)
        @pins = {}
      end

      #
      # Runs a script and returns its result, once a promise it returns settles. Arguments and results are
      # converted as Driver#execute_script converts them.
      #
      # @example
      #   driver.script.execute('(a, b) => a + b', 1, 2)
      #   driver.script.execute('return document.title', body: true)
      #
      # @param script [String, Object] a function expression, or what #pin returned to invoke that script
      # @param args [Array] its arguments
      # @param window_handle [String] the window to run in, instead of the current window or frame
      # @param sandbox [String] the isolated world to run in; not for a pinned script, which runs in its own
      # @param body [Boolean] takes the script as a function body, as Driver#execute_script does
      # @param timeout [Numeric] seconds to wait for the result, instead of the session's script timeout
      # @raise [Error::JavascriptError] if the script throws
      # @raise [Error::StaleElementReferenceError] if an element given is no longer on the page; the script does not run
      # @raise [Error::NoSuchWindowError] if the window is closed, or one given as an argument is out of the page's reach
      # @raise [Error::ScriptTimeoutError] if the result does not arrive in time; the script keeps running
      # @raise [Error::InvalidArgumentError] if the page has no such pinned script, such as one loaded before #pin
      # @return [Object]
      #

      def execute(script, *args, window_handle: nil, sandbox: nil, body: false, timeout: nil)
        context = window_handle || @bridge.current_context
        unless script.is_a?(String)
          raise ArgumentError, 'body: applies to a script source, not to a pinned script' if body

          return execute_pinned(script, args, context, sandbox, timeout)
        end

        run(body ? "function () {\n#{script}\n}" : script, args, context, sandbox, timeout)
      end

      #
      # Keeps a function on every page loaded from now on, before the page's own scripts, for #execute to call by
      # what this returns. A function that requires no arguments also runs on each load, unless run_on_load is
      # false. Pages loaded before this do not have it.
      #
      # @example
      #   displayed = driver.script.pin('(el) => el.offsetParent !== null')
      #   driver.navigate.refresh
      #   driver.script.execute(displayed, element)
      #
      # @param script [String] a function expression
      # @param window_handle [String] limits it to the later loads of one window and its frames
      # @param sandbox [String] the isolated world to keep it in
      # @param run_on_load [Boolean] false keeps a function that requires no arguments from running on each load
      # @raise [Error::JavascriptError] if the script does not compile, such as a function body; nothing is pinned
      # @return [Object] the handle to pass to #execute and #unpin
      #

      def pin(script, window_handle: nil, sandbox: nil, run_on_load: true)
        compile(script, window_handle || @bridge.current_context)
        key = SecureRandom.uuid
        preload = @script.add_preload_script(function_declaration: preload(script, key, run_on_load),
                                             contexts: window_handle ? [window_handle] : unset,
                                             sandbox: sandbox || unset)
        Object.new.tap { |handle| @pins[handle] = Pin.new(preload.script, key, sandbox) }
      end

      #
      # Stops a pinned script from reaching pages loaded from now on; pages it already reached keep it.
      #
      # @param handle [Object] what #pin returned; one no longer held is ignored
      #

      def unpin(handle)
        pin = @pins[handle]
        return unless pin

        @script.remove_preload_script(script: pin.id)
        @pins.delete(handle)
        nil
      end

      #
      # @yieldparam message [ConsoleMessage]
      # @param window_handle [String] limits it to one window and its frames
      # @return [Object] the handle to pass to #remove_console_message_handler
      #

      def add_console_message_handler(window_handle: nil, &block)
        @handlers.add_log_handler(:console_message, window_handle, block)
      end

      # @param handle [Object] what #add_console_message_handler returned; one no longer held is ignored
      def remove_console_message_handler(handle)
        @handlers.remove(:console_message, handle)
      end

      #
      # @yieldparam error [JavaScriptError]
      # @param window_handle [String] limits it to one window and its frames
      # @return [Object] the handle to pass to #remove_javascript_error_handler
      #

      def add_javascript_error_handler(window_handle: nil, &block)
        @handlers.add_log_handler(:javascript_error, window_handle, block)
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
      # @yieldparam mutation [DomMutation]
      # @return [Object] the handle to pass to #remove_dom_mutation_handler
      #

      def add_dom_mutation_handler(types: nil, window_handle: nil, &block)
        types = Array(types)
        unknown = types - MUTATION_TYPES
        raise ArgumentError, "unknown mutation types #{unknown}; use #{MUTATION_TYPES}" unless unknown.empty?

        types = MUTATION_TYPES if types.empty?
        @handlers.add_channel_handler(:dom_mutation, mutation_observer(types), block,
                                      window_handle: window_handle, sandbox: SANDBOX, persistent: true)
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
      # @param sandbox [String] the isolated world to run the script in
      # @param persistent [Boolean] false runs it only in the pages loaded now
      # @yieldparam value [Object] what the script emitted
      # @yieldparam window_handle [String, nil] the window it was emitted in
      # @return [Object] the handle to pass to #remove_event_handler
      #

      def add_event_handler(script, window_handle: nil, sandbox: nil, persistent: true, &block)
        @handlers.add_channel_handler(:event, @values.emitting(script), block, window_handle: window_handle,
                                                                               sandbox: sandbox, persistent: persistent)
      end

      # @param handle [Object] what #add_event_handler returned; one no longer held is ignored
      def remove_event_handler(handle)
        @handlers.remove(:event, handle)
      end

      private

      def run(declaration, args, context, sandbox, timeout)
        @values.result(Script.check(call(@values.cloning(declaration), args, context, sandbox, timeout)).result)
      end

      def call(declaration, args, context, sandbox, timeout)
        target = BiDi::Protocol::Script::ContextTarget.new(context: context, sandbox: sandbox || unset)
        arguments = @values.arguments(args, target)
        timeout ||= @bridge.script_timeout
        # BiDi has no script timeout, so the binding stops waiting for the reply. No reply arrives within 0 seconds,
        # so then a result is still waited for, and only a promise times out, as in Driver#execute_script
        wait = !timeout&.zero?
        command = lambda do
          @script.call_function(function_declaration: declaration, await_promise: wait, target: target,
                                arguments: arguments)
        end
        result = Script.classic_errors { wait ? @script.reply_within(timeout, &command) : command.call }
        raise Error::TimeoutError if !wait && promise?(result)

        result
      rescue Error::TimeoutError
        raise Error::ScriptTimeoutError, "script did not return a result within #{timeout} seconds"
      end

      def execute_pinned(handle, args, context, sandbox, timeout)
        pin = @pins.fetch(handle) do
          raise ArgumentError, "#{handle.inspect} is not a script source or a pinned script; it cannot be executed"
        end
        raise ArgumentError, 'a pinned script runs in the sandbox it was pinned with' if sandbox

        found, value = run(invoke(pin.key), args, context, pin.sandbox, timeout)
        return value if found

        raise Error::InvalidArgumentError,
              'the pinned script is not on this page; pages loaded before #pin, or outside its window, do not have it'
      end

      # A source is evaluated as an argument, outside the wrapper's own names, so it still reads the page's globals
      def preload(source, key, run_on_load)
        <<~JS
          function () {
            ((pinned) => {
              (#{PINNED} ??= new Map()).set(#{key.to_json}, pinned);
              #{'if (pinned.length === 0) pinned();' if run_on_load}
            })(
          #{source}
          );
          }
        JS
      end

      # Returns a promise only when the pinned script returns a thenable, so a timeout of 0 treats both alike
      def invoke(key)
        <<~JS
          function (...args) {
            const pinned = #{PINNED}?.get(#{key.to_json});
            if (!pinned) return [false];
            const value = pinned(...args);
            return typeof value?.then === 'function' ? Promise.resolve(value).then((resolved) => [true, resolved])
                                                       : [true, value];
          }
        JS
      end

      # The remote end only evaluates a preload script on a later load, so the browser compiles it here; the early
      # return keeps it from running
      def compile(source, context)
        Script.check(call("function () { return; (\n#{source}\n); }", [], context, SANDBOX, nil))
      rescue Error::SerializationError => e
        WebDriver.logger.info("Could not tell if the script compiles, so pinning it anyway: #{e.message}", id: :script)
      end

      def mutation_observer(types)
        "(emit) => (#{Atoms.read(:domMutationObserver).strip})(emit, #{JSON.generate(types)})"
      end

      def promise?(result) = result.respond_to?(:result) && result.result.type == 'promise'

      def unset = BiDi::Serialization::UNSET
    end # Script
  end # WebDriver
end # Selenium
