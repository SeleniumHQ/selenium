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
      # the next command; a request whose handler settled it in a way the browser refuses is then failed. A request
      # handler added with collect_body: has a data collector of its own, added before its intercept and removed with it.
      #
      # @api private
      #

      class HandlerRegistry
        Handler = Data.define(:intercept, :block, :user_context, :collector)
        private_constant :Handler

        # The largest request body collected for a handler
        BODY_SIZE_LIMIT = 10 * 1024 * 1024

        # Their network.getData waits for a held navigation request to be settled, so it cannot answer the handler
        WITHOUT_HELD_NAVIGATION_BODIES = %i[chrome chrome_headless_shell msedge microsoftedge].freeze

        def initialize(bridge, phase, type)
          @event = BiDi::Protocol::Network::EVENTS.fetch(phase)
          @phase = phase
          @type = type
          @network = bridge.bidi_network
          @session = bridge.bidi_session
          @errors = bridge.listener_errors
          @held_navigation_bodies = !WITHOUT_HELD_NAVIGATION_BODIES.include?(bridge.browser)
          @handlers = {}
          @subscription = nil
          @mutex = Mutex.new
          @network.public_send(:"add_#{phase}_listener") { |params| dispatch(params) }
        end

        def add(block, url_patterns: nil, window_handle: nil, user_context: nil, collect_body: false)
          raise ArgumentError, 'a block is required to add a handler' unless block
          if window_handle && user_context
            raise ArgumentError, 'a handler is scoped by a window_handle or a user_context, not both'
          end

          patterns = UrlPatterns.build(url_patterns) || BiDi::Serialization::UNSET
          contexts = window_handle ? [window_handle] : BiDi::Serialization::UNSET
          @mutex.synchronize do
            @subscription ||= @session.subscribe(events: [@event]).subscription
            intercept, collector = add_intercept(contexts, patterns, user_context, collect_body)
            Object.new.tap { |handle| @handlers[handle] = Handler.new(intercept, block, user_context, collector) }
          end
        end

        # A handle it does not hold is ignored
        def remove(handle)
          @mutex.synchronize do
            handler = @handlers.delete(handle)
            next unless handler

            @network.remove_intercept(intercept: handler.intercept)
            @network.remove_data_collector(collector: handler.collector) if handler.collector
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
          handlers.reverse!
          collectors = handlers.filter_map(&:collector)
          event = if collectors.empty?
                    @type.new(params)
                  else
                    InterceptedRequest.new(params, body: collected_body(params, collectors))
                  end
          consult(event, handlers) ? settle(event) : abandon(event)
        end

        # The collector is added first, so it holds the body of the first request the intercept blocks
        def add_intercept(contexts, patterns, user_context, collect_body)
          collector = add_collector(contexts, user_context) if collect_body
          intercept = @network.add_intercept(phases: [@phase], contexts: contexts, url_patterns: patterns).intercept
          [intercept, collector]
        rescue StandardError
          @network.remove_data_collector(collector: collector) if collector
          unsubscribe
          raise
        end

        def add_collector(contexts, user_context)
          @network.add_data_collector(data_types: [:request], max_encoded_data_size: BODY_SIZE_LIMIT,
                                      contexts: contexts,
                                      user_contexts: user_context ? [user_context] : BiDi::Serialization::UNSET)
                  .collector
        end

        # Read from one collector and disowned by the others, so the browser does not keep holding it
        def collected_body(params, collectors)
          request = params.request
          if params.navigation && !@held_navigation_bodies
            WebDriver.logger.debug("No body is collected for #{request.url}: this browser does not give the body " \
                                   'of a navigation request while it is held', id: :network)
            return
          end

          first, *others = collectors
          others.each { |collector| disown(collector, request.request) }
          @network.get_data(data_type: :request, request: request.request, collector: first, disown: true).bytes
        rescue Error::WebDriverError => e
          WebDriver.logger.debug("No body was collected for #{request.url}: #{e.class}: #{e.message}", id: :network)
          nil
        end

        def disown(collector, request)
          @network.disown_data(data_type: :request, collector: collector, request: request)
        rescue Error::WebDriverError => e
          WebDriver.logger.debug("Could not disown the body of #{request}: #{e.class}: #{e.message}", id: :network)
        end

        # @return [Boolean] false when a handler raised
        def consult(event, handlers)
          handlers.each do |handler|
            event.collects_body = !handler.collector.nil? if event.is_a?(InterceptedRequest)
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
          # A browser that stopped answering would not answer a failure
          return if left_to_browser?(event) || e.is_a?(Error::TimeoutError) || [command, args] == event.failure

          abandon(event)
        rescue StandardError => e
          # Nothing reached the browser, which still holds the request
          store(event, e, 'settle')
          abandon(event)
        end

        # A challenge no handler answered is the browser's to decide, so a refusal is not followed by a cancel
        def left_to_browser?(event)
          event.is_a?(AuthenticationChallenge) && !event.settled?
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
