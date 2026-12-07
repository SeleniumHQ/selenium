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
    class Navigation
      #
      # Waits for the navigation a classic command starts, by the events the remote end reports over BiDi, for a
      # remote end told not to wait itself.
      #
      # @api private
      #

      class Tracker
        # The latest a navigation was measured to start after a classic click returned was 17.5 ms
        NAVIGATION_START = 0.05

        Record = Struct.new(:context, :started, :finished, :failed, :order)
        private_constant :Record

        def initialize(bridge, page_load_strategy)
          @script = bridge.bidi_script
          @context_tree = bridge.context_tree
          eager = page_load_strategy == 'eager'
          @ready_states = eager ? %w[interactive complete] : %w[complete]
          @records = {}
          @version = 0
          @mutex = Mutex.new
          @changed = ConditionVariable.new
          listen(bridge.bidi_browsing_context, bridge.bidi_session, eager ? :dom_content_loaded : :load)
        end

        #
        # Runs the command in the block, then waits for the navigation it starts in the window to load as far as the
        # page load strategy waits for, following a navigation that replaces it. A command that may not navigate
        # gets start_within seconds to start one.
        #
        # @raise [Error::TimeoutError] when the page has not loaded within the timeout
        #

        def await(window, timeout, always_navigates: false, start_within: NAVIGATION_START)
          deadline = now + timeout
          mark = version
          yield
          navigation = if always_navigates
                         started_since(mark, deadline) { |context| context == window } || raise(timeout_error(timeout))
                       else
                         started_since(mark, now + start_within) { |context| in_window?(context, window) }
                       end
          await_load(navigation, mark, deadline, timeout) if navigation
          nil
        end

        # A page restored from the back/forward cache reports no load, so the document is asked instead
        def await_traversal(window, timeout)
          deadline = now + timeout
          before = document_state(window)
          mark = version
          yield
          return unless started_since(mark, now + NAVIGATION_START) { |context| in_window?(context, window) }

          loop do
            seen = version
            return if loaded?(document_state(window), before)
            raise timeout_error(timeout) if now >= deadline

            wait_for_change(seen, [now + 0.05, deadline].min)
          end
        rescue Error::NoSuchFrameError => e
          raise Error::NoSuchWindowError, e.message
        end

        private

        def listen(browsing_context, session, finished_event)
          failed_events = %i[navigation_failed navigation_aborted]
          browsing_context.add_navigation_started_listener do |info|
            record(info) { |entry| entry.started = info.timestamp }
          end
          browsing_context.public_send(:"add_#{finished_event}_listener") do |info|
            record(info) { |entry| entry.finished = true }
          end
          failed_events.each do |event|
            browsing_context.public_send(:"add_#{event}_listener") do |info|
              record(info) { |entry| entry.failed = now }
            end
          end
          events = [:navigation_started, finished_event, *failed_events]
          session.subscribe(events: events.map { |event| BiDi::Protocol::BrowsingContext::EVENTS.fetch(event) })
        end

        def record(info)
          return unless info.navigation

          @mutex.synchronize do
            @version += 1
            yield(@records[info.navigation] ||= Record.new(context: info.context, order: @version))
            @records.shift while @records.size > 200
            @changed.broadcast
          end
        end

        # Counts the navigation events recorded, so a navigation seen after a mark has a higher order
        def version
          @mutex.synchronize { @version }
        end

        # The first navigation recorded after the mark in a context the block accepts, by the browser's clock
        def started_since(mark, deadline)
          loop do
            seen, started = @mutex.synchronize do
              [@version, @records.select { |_, record| record.started && record.order > mark }]
            end
            started = started.sort_by { |_, record| record.started }
            navigation, = started.find { |_, record| yield(record.context) }
            return navigation if navigation || now >= deadline

            wait_for_change(seen, deadline)
          end
        end

        def await_load(navigation, mark, deadline, timeout)
          @mutex.synchronize do
            loop do
              record = @records[navigation]
              return if record.nil? || record.finished

              wait_until = deadline
              if (failed_at = record.failed)
                replacement = replacement_of(record, mark)
                if replacement
                  navigation = replacement
                  next
                end

                # Events run on their own threads, so the replacement's start can be recorded after the failure
                replaced_by = failed_at + NAVIGATION_START
                return if now >= replaced_by

                wait_until = replaced_by if replaced_by < deadline
              end
              raise timeout_error(timeout) if now >= deadline

              remaining = wait_until - now
              @changed.wait(@mutex, remaining) if remaining.positive?
            end
          end
        end

        # The latest navigation in the same context that started after the failed one, such as a script redirect
        def replacement_of(failed, mark)
          since = failed.started
          return unless since

          later = @records.select do |_, record|
            !record.equal?(failed) && record.started && record.order > mark &&
              record.context == failed.context && record.started >= since
          end
          later.max_by { |_, record| record.started }&.first
        end

        def wait_for_change(seen, deadline)
          @mutex.synchronize { @changed.wait(@mutex, deadline - now) if seen == @version && deadline > now }
        end

        def in_window?(context, window)
          context == window || @context_tree.top_level(context) == window
        rescue Error::WebDriverError
          false
        end

        def loaded?(state, before)
          state && state.first(2) != before&.first(2) && @ready_states.include?(state[2])
        end

        # @return [Array, nil] the document's time origin, URL and ready state, or nil while it is being replaced
        def document_state(window)
          result = @script.evaluate(
            expression: 'JSON.stringify([performance.timeOrigin, location.href, document.readyState])',
            target: @script.context_target(context: window), await_promise: false
          )
          JSON.parse(result.result.value) if result.type == 'success'
        rescue Error::TimeoutError, Error::NoSuchFrameError
          raise
        rescue Error::WebDriverError
          nil
        end

        def timeout_error(timeout)
          Error::TimeoutError.new("timed out waiting for the page to load after #{timeout} seconds")
        end

        def now
          Process.clock_gettime(Process::CLOCK_MONOTONIC)
        end
      end # Tracker
    end # Navigation
  end # WebDriver
end # Selenium
