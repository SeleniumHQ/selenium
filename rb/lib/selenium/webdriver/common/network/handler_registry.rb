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
    class Network
      #
      # Holds the handlers of one family (request, response or authentication) and settles the events their
      # intercepts block. Each handler has an intercept of its own, and the family's event is subscribed to while it
      # has a handler. An event's handlers run last added first until one settles it, and how it settled is sent once
      # that handler returns; an event no handler settles gets its family's default. One that raises fails the
      # request, or cancels the challenge, even if it settled it. Errors, and what the browser refuses, are raised at
      # the next command; a request whose handler settled it in a way the browser refuses is then failed.
      #
      # @api private
      #

      class HandlerRegistry
        Handler = Data.define(:intercept, :block, :user_context)
        private_constant :Handler

        def initialize(bridge, phase, type)
          @event = BiDi::Protocol::Network::EVENTS.fetch(phase)
          @phase = phase
          @type = type
          @network = bridge.bidi_network
          @session = bridge.bidi_session
          @errors = bridge.listener_errors
          @handlers = {}
          @subscription = nil
          @mutex = Mutex.new
          @network.public_send(:"add_#{phase}_listener") { |params| dispatch(params) }
        end

        def add(block, url_patterns: nil, window_handle: nil, user_context: nil)
          raise ArgumentError, 'a block is required to add a handler' unless block
          if window_handle && user_context
            raise ArgumentError, 'a handler is scoped by a window_handle or a user_context, not both'
          end

          patterns = UrlPatterns.build(url_patterns) || BiDi::Serialization::UNSET
          contexts = window_handle ? [window_handle] : BiDi::Serialization::UNSET
          @mutex.synchronize do
            @subscription ||= @session.subscribe(events: [@event]).subscription
            begin
              intercept = @network.add_intercept(phases: [@phase], contexts: contexts,
                                                 url_patterns: patterns).intercept
            rescue StandardError
              unsubscribe
              raise
            end
            Object.new.tap { |handle| @handlers[handle] = Handler.new(intercept, block, user_context) }
          end
        end

        # A handle it does not hold is ignored
        def remove(handle)
          @mutex.synchronize do
            handler = @handlers.delete(handle)
            next unless handler

            @network.remove_intercept(intercept: handler.intercept)
            unsubscribe
          end
          nil
        end

        def clear
          handles.each { |handle| remove(handle) }
          nil
        end

        # @return [Array<Object>] in the order they were added
        def handles
          @mutex.synchronize { @handlers.keys }
        end

        def include?(handle)
          @mutex.synchronize { @handlers.key?(handle) }
        end

        # @return [String, nil] the id of the intercept added for the handler
        def intercept(handle)
          @mutex.synchronize { @handlers[handle]&.intercept }
        end

        private

        # By id rather than event name, which would also end the subscriptions of other users of the connection
        def unsubscribe
          return unless @handlers.empty?
          # Safari subscribes without returning an id, so it stays subscribed until the session ends
          return if BiDi::Serialization::UNSET.equal?(@subscription)

          @session.unsubscribe(subscriptions: [@subscription])
          @subscription = nil
        end

        def dispatch(params)
          return unless params.is_blocked

          handlers = @mutex.synchronize do
            # A user context is matched here because intercepts can only be limited to windows
            @handlers.values.select do |handler|
              params.intercepts.include?(handler.intercept) &&
                (handler.user_context.nil? || handler.user_context == params.user_context)
            end
          end
          event = @type.new(params)
          consult(event, handlers.reverse) ? settle(event) : abandon(event)
        end

        # @return [Boolean] false when a handler raised
        def consult(event, handlers)
          handlers.each do |handler|
            handler.block.call(event)
            break if event.settled?
          end
          true
        # Nothing above a listener thread can handle what escapes it, and test assertions are not StandardErrors
        rescue Exception => e # rubocop:disable Lint/RescueException
          @errors.add(e)
          false
        end

        def settle(event)
          command, args = event.settlement
          @network.public_send(command, **args)
        rescue Error::NoSuchRequestError => e
          log_gone(event, e)
        rescue Error::WebDriverError => e
          store(event, e, 'settle')
          # A default leaves the outcome to the browser, and a browser that stopped answering would not answer a failure
          return if !event.settled? || e.is_a?(Error::TimeoutError) || [command, args] == event.failure

          abandon(event)
        rescue StandardError => e
          # Nothing reached the browser, which still holds the request
          store(event, e, 'settle')
          abandon(event)
        end

        # A request the browser still holds must not be left waiting
        def abandon(event)
          command, args = event.failure
          @network.public_send(command, **args)
        rescue Error::NoSuchRequestError => e
          log_gone(event, e)
        rescue Error::WebDriverError => e
          store(event, e, 'fail')
        end

        def store(event, error, action)
          @errors.add(error.exception("could not #{action} the #{@event} event for #{event.url}: " \
                                      "#{error.message.strip}"))
        end

        # Expected when a page navigates or closes while one of its requests is held
        def log_gone(event, error)
          WebDriver.logger.warn("The request for #{event.url} is gone, so it was not answered " \
                                "(#{error.message.strip})", id: :network)
        end
      end # HandlerRegistry
    end # Network
  end # WebDriver
end # Selenium
