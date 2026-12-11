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

require 'securerandom'

module Selenium
  module WebDriver
    class Script
      #
      # Holds the event handlers of Script. Each handler has a subscription of its own, limited to its window or user
      # context when it has one, and cancelled by id when it is removed. Console and error handlers share the log.entryAdded listener;
      # handlers fed by a page-side script each have a channel of their own on the script.message listener, and a
      # preload script that re-arms it on later loads. A handler that raises is logged, and the others still run.
      #
      # @api private
      #

      class Handlers
        Handler = Data.define(:kind, :block, :scope, :subscription, :channel, :preload)
        private_constant :Handler

        LOG_EVENT = 'log.entryAdded'
        LOG_KINDS = {'console' => :console_message, 'javascript' => :javascript_error}.freeze
        MESSAGE_EVENT = 'script.message'
        STARTED = "(globalThis[Symbol.for('selenium.started')] ??= new Set())"
        private_constant :STARTED

        def initialize(bridge, values)
          @bridge = bridge
          @values = values
          @session = bridge.bidi_session
          @log = bridge.bidi_log
          @script = bridge.bidi_script
          @handlers = {}
          @mutex = Mutex.new
        end

        # @param kind [Symbol] :console_message or :javascript_error
        def add_log_handler(kind, scope, block)
          raise ArgumentError, 'a block is required to add a handler' unless block

          @mutex.synchronize { @log_listener ||= @log.add_entry_added_listener { |entry| dispatch_log(entry) } }
          subscription = subscribe(LOG_EVENT, scope)
          @mutex.synchronize { register(Handler.new(kind, block, scope, subscription, nil, nil)) }
        end

        # Runs the source now in the windows of its scope and their frames, and with persistent: on each later load
        # there. The source is called with a channel, which the page calls to emit a value to the block.
        def add_channel_handler(kind, source, block, scope:, sandbox:, persistent:)
          raise ArgumentError, 'a block is required to add a handler' unless block

          channel = "selenium.#{SecureRandom.uuid}"
          argument = channel_argument(channel)
          source = once(source, channel)
          message_listener
          subscription = subscribe(MESSAGE_EVENT, scope)
          begin
            preload = add_preload(source, argument, scope, sandbox) if persistent
            handle = @mutex.synchronize { register(Handler.new(kind, block, scope, subscription, channel, preload)) }
            run_now(source, argument, scope, sandbox)
          rescue StandardError
            handle ? remove(kind, handle) : unsubscribe(subscription)
            raise
          end
          handle
        end

        # A handle it does not hold is ignored
        def remove(kind, handle)
          handler = @mutex.synchronize do
            found = @handlers[handle]
            check_kind(found, kind, handle) if found
            @handlers.delete(handle)
          end
          return unless handler

          @script.remove_preload_script(script: handler.preload) if handler.preload
          unsubscribe(handler.subscription)
          nil
        end

        private

        # The console and error removers were once one method, so each still removes the other's handlers
        def check_kind(handler, kind, handle)
          return if handler.kind == kind

          remover = "Script#remove_#{handler.kind}_handler"
          message = "#{handle.inspect} is a #{handler.kind} handler; remove it with #{remover}"
          raise ArgumentError, message unless LOG_KINDS.value?(kind) && LOG_KINDS.value?(handler.kind)

          WebDriver.logger.deprecate("Script#remove_#{kind}_handler for a #{handler.kind} handler", remover,
                                     id: :script_handler, reference: REFERENCE)
        end

        def channel_argument(channel)
          properties = BiDi::Protocol::Script::ChannelProperties.new(channel: channel)
          BiDi::Protocol::Script::ChannelValue.new(value: properties)
        end

        def message_listener
          @mutex.synchronize do
            @message_listener ||= @script.add_message_listener { |message| dispatch_message(message) }
          end
        end

        def register(handler) = Object.new.tap { |handle| @handlers[handle] = handler }

        def subscribe(event, scope)
          @session.subscribe(events: [event], contexts: scope.contexts, user_contexts: scope.user_contexts).subscription
        end

        # Safari subscribes without returning an id, so it stays subscribed until the session ends
        def unsubscribe(subscription)
          return if unset.equal?(subscription)

          @session.unsubscribe(subscriptions: [subscription])
        end

        def add_preload(source, argument, scope, sandbox)
          @script.add_preload_script(function_declaration: source, arguments: [argument], contexts: scope.contexts,
                                     user_contexts: scope.user_contexts, sandbox: sandbox || unset).script
        end

        # A document that replaces the page while the handler is added can be reached by the preload script and by
        # the run now
        def once(source, channel)
          <<~JS
            function () {
              return ((handler, emit, started) => {
                if (started.has(#{channel.to_json})) return;
                started.add(#{channel.to_json});
                return handler(emit);
              })(
            #{source}
            , arguments[0], #{STARTED});
            }
          JS
        end

        def run_now(source, argument, scope, sandbox)
          tree = @bridge.bidi_browsing_context.get_tree(root: scope.window_handle || unset).contexts
          each_context(scope.windows(tree)) do |context|
            target = BiDi::Protocol::Script::ContextTarget.new(context: context, sandbox: sandbox || unset)
            Script.check(@script.call_function(function_declaration: source, await_promise: false, target: target,
                                               arguments: [argument]))
          rescue Error::NoSuchFrameError => e
            WebDriver.logger.debug("Not running a handler's script in #{context}, which is gone: #{e.message}",
                                   id: :script)
          end
        end

        def each_context(contexts, &block)
          contexts.each do |info|
            yield info.context
            children = info.children
            each_context(children, &block) unless children.nil? || unset.equal?(children)
          end
        end

        def dispatch_log(entry)
          entry = BiDi::Serialization::Record::Serializable.as_json(entry)
          kind = LOG_KINDS[entry['type']]
          handlers = matching { |handler| handler.kind == kind }
          return if handlers.empty?

          source = entry['source']
          window_handle = window_of(source)
          handlers = handlers.select { |handler| handler.scope.include?(window_handle) { user_context_of(source) } }
          return if handlers.empty?

          payload = if kind == :console_message
                      arguments = Array(entry['args']).map { |arg| @values.logged(arg) }
                      ConsoleMessage.new(entry, arguments: arguments, window_handle: window_handle)
                    else
                      JavaScriptError.new(entry, window_handle: window_handle)
                    end
          handlers.each { |handler| call(handler) { |block| block.call(payload) } }
        end

        def dispatch_message(message)
          handler, = matching { |candidate| candidate.channel == message.channel }
          return unless handler

          window_handle = window_of(BiDi::Serialization::Record::Serializable.as_json(message.source))
          call(handler) do |block|
            if handler.kind == :dom_mutation
              block.call(DomMutation.from(@values.from_remote(message.data), window_handle))
            else
              block.call(@values.result(message.data), window_handle)
            end
          end
        end

        def matching(&block)
          @mutex.synchronize { @handlers.values.select(&block) }
        end

        # An iframe has no window handle, so it reports the window that holds it
        def window_of(source) = look_up(source, :top_level)

        def user_context_of(source) = (source && source['userContext']) || look_up(source, :user_context)

        def look_up(source, attribute)
          context = source && source['context']
          return unless context

          @bridge.context_tree.public_send(attribute, context)
        rescue Error::WebDriverError => e
          WebDriver.logger.debug("No #{attribute} found for browsing context #{context}: #{e.message}", id: :script)
          nil
        end

        def call(handler)
          yield handler.block
        # A passive monitor must not fail the session, and test assertions are not StandardErrors
        rescue Exception => e # rubocop:disable Lint/RescueException
          backtrace = Array(e.backtrace).first(5).join("\n")
          WebDriver.logger.error("A #{handler.kind} handler raised #{e.class}: #{e.message}\n#{backtrace}",
                                 id: :script)
        end

        def unset = BiDi::Serialization::UNSET
      end # Handlers
    end # Script
  end # WebDriver
end # Selenium
