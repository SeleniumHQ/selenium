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

        Record = Struct.new(:context, :started, :committed, :checked, :finished, :error, :order)
        private_constant :Record

        def initialize(bridge, page_load_strategy)
          @script = bridge.bidi_script
          @context_tree = bridge.context_tree
          eager = page_load_strategy == 'eager'
          @ready_states = eager ? %w[interactive complete] : %w[complete]
          @records = {}
          @prompts = Set.new
          @version = 0
          @mutex = Mutex.new
          @changed = ConditionVariable.new
          listen(bridge, eager ? :dom_content_loaded : :load)
        end

        #
        # Waits for the window's latest navigation while it is still loading, as a remote end that waits for page
        # loads does before running a command. A page showing a prompt is not waited for, so the prompt can be handled.
        #
        # @raise [Error::TimeoutError] when the page has not loaded within the timeout
        #

        def await_pending(window, timeout)
          navigation = @mutex.synchronize { pending_in(window) }
          await_load(window, navigation, now + timeout, timeout, from_history: true) if navigation
          nil
        rescue Error::NoSuchFrameError
          nil
        end

        #
        # Runs the command in the block, then waits for the navigation it starts in the window to load as far as the
        # page load strategy waits for, to fail, or to open a prompt. A command that may not navigate gets
        # start_within seconds to start one; a navigation that replaces it is waited for by the next command.
        # A command that may restore a page from history says so with from_history.
        #
        # @raise [Error::TimeoutError] when the page has not loaded within the timeout
        # @raise [Error::UnknownError] when the navigation fails with a network error listed in raise_for
        #

        def await(window, timeout, always_navigates: false, start_within: NAVIGATION_START, from_history: false,
                  raise_for: [])
          deadline = now + timeout
          mark = version
          yield
          navigation = if always_navigates
                         started_since(mark, deadline) { |context| context == window } || raise(timeout_error(timeout))
                       else
                         started_since(mark, now + start_within) { |context| in_window?(context, window) }
                       end
          return unless navigation

          await_load(window, navigation, deadline, timeout, from_history: from_history)
          error = @mutex.synchronize { @records[navigation]&.error }
          raise Error::UnknownError, error if raise_for.include?(error)

          nil
        rescue Error::NoSuchFrameError => e
          raise Error::NoSuchWindowError, e.message
        end

        #
        # Waits briefly for the prompt a classic command closed to be reported closed, since the report arrives over
        # BiDi and may come after the command returns.
        #

        def await_prompt_closed(window)
          deadline = now + NAVIGATION_START
          @mutex.synchronize do
            @changed.wait(@mutex, deadline - now) while @prompts.include?(window) && deadline > now
          end
          nil
        end

        private

        def listen(bridge, finished_event)
          browsing_context = bridge.bidi_browsing_context
          ended_events = [finished_event, :navigation_failed, :navigation_aborted]
          browsing_context.add_navigation_started_listener do |info|
            record(info) { |entry| entry.started = info.timestamp }
          end
          browsing_context.add_navigation_committed_listener do |info|
            record(info) { |entry| entry.committed = true }
          end
          ended_events.each do |event|
            browsing_context.public_send(:"add_#{event}_listener") do |info|
              record(info) { |entry| entry.finished = true }
            end
          end
          browsing_context.add_user_prompt_opened_listener { |info| prompt(info.context, open: true) }
          browsing_context.add_user_prompt_closed_listener { |info| prompt(info.context, open: false) }
          bridge.bidi_network.add_fetch_error_listener do |info|
            record(info) { |entry| entry.error = info.error_text }
          end
          events = [:navigation_started, :navigation_committed, *ended_events, :user_prompt_opened, :user_prompt_closed]
          events = events.map { |event| BiDi::Protocol::BrowsingContext::EVENTS.fetch(event) }
          bridge.bidi_session.subscribe(events: [*events, BiDi::Protocol::Network::EVENTS.fetch(:fetch_error)])
        end

        def record(info)
          navigation = info.navigation
          context = info.context
          return unless navigation && context

          @mutex.synchronize do
            @version += 1
            yield(@records[navigation] ||= Record.new(context: context, order: @version))
            @records.shift while @records.size > 200
            @changed.broadcast
          end
        end

        def prompt(context, open:)
          window = top_level(context)
          @mutex.synchronize do
            open ? @prompts.add(window) : @prompts.delete(window)
            @version += 1
            @changed.broadcast
          end
        end

        # The latest navigation of the window itself, while it has not finished
        def pending_in(window)
          return if @prompts.include?(window)

          latest = @records.select { |_, entry| entry.context == window && entry.started }
                           .max_by { |_, entry| entry.started }
          latest&.first unless latest&.last&.finished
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

        def await_load(window, navigation, deadline, timeout, from_history:)
          loop do
            seen, record = @mutex.synchronize { [@version, @records[navigation]] }
            return if record.nil? || record.finished || prompt_open?(window)
            return finish(record) if from_history && restored?(record)

            if now >= deadline
              finish(record)
              stop_loading(record)
              raise timeout_error(timeout)
            end

            wait_for_change(seen, deadline)
          end
        end

        # A page restored from the back/forward cache is ready when it commits and never reports its load. Reading the
        # page is left to navigations that may restore one, since it blocks while a page loading anew shows a prompt.
        def restored?(record)
          unchecked = @mutex.synchronize do
            next false if !record.committed || record.checked

            record.checked = true
          end
          unchecked && @ready_states.include?(ready_state(record.context))
        end

        # Taken as done, so later commands do not wait for it again
        def finish(record)
          @mutex.synchronize { record.finished = true }
          nil
        end

        # As ChromeDriver does on a page load timeout; a page that has not committed runs no script until it does
        def stop_loading(record)
          return unless @mutex.synchronize { record.committed }

          target = @script.context_target(context: record.context)
          @script.evaluate(expression: 'window.stop()', target: target, await_promise: false)
        rescue Error::WebDriverError
          nil
        end

        def prompt_open?(window)
          @mutex.synchronize { @prompts.include?(window) }
        end

        def wait_for_change(seen, deadline)
          @mutex.synchronize { @changed.wait(@mutex, deadline - now) if seen == @version && deadline > now }
        end

        def in_window?(context, window)
          context == window || top_level(context) == window
        end

        def top_level(context)
          @context_tree.top_level(context)
        rescue Error::WebDriverError
          context
        end

        def ready_state(context)
          target = @script.context_target(context: context)
          result = @script.evaluate(expression: 'document.readyState', target: target, await_promise: false)
          result.result.value if result.type == 'success'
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
