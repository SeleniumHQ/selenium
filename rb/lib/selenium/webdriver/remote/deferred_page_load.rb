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
    module Remote
      #
      # ChromeDriver does not deliver a BiDi network handler's reply while it waits on a navigation:
      # https://issues.chromium.org/issues/425906330
      # So a Chromium remote end with BiDi is sent pageLoadStrategy none, and the binding waits for the page instead.
      #
      # @api private
      #

      module DeferredPageLoad
        CHROMIUM_BROWSERS = %w[chrome chrome-headless-shell msedge MicrosoftEdge].freeze

        # Navigating replaces a loading page, and the rest neither read the page nor can wait for it behind a prompt
        UNWAITED_COMMANDS = %i[
          new_session delete_session status get refresh back forward
          get_window_handle get_window_handles switch_to_window close_window new_window
          dismiss_alert accept_alert get_alert_text send_alert_text
        ].freeze

        def get(url)
          return super if !page_load_deferred? || same_document?(url)

          navigation_tracker.await(current_window, page_load_timeout, always_navigates: true) { super }
        end

        def refresh
          return super unless page_load_deferred?

          navigation_tracker.await(current_window, page_load_timeout, always_navigates: true) { super }
        end

        def click_element(element)
          return super unless page_load_deferred?

          navigation_tracker.await(current_window, page_load_timeout) { super }
        end

        def submit_element(element)
          return super unless page_load_deferred?

          # A form submission was seen to start more than 50 ms after the script that submitted it returned
          navigation_tracker.await(current_window, page_load_timeout, start_within: 0.2) { super }
        end

        def go_back
          return super unless page_load_deferred?

          navigation_tracker.await(current_window, page_load_timeout, from_history: true) { super }
        end

        def go_forward
          return super unless page_load_deferred?

          navigation_tracker.await(current_window, page_load_timeout, from_history: true) { super }
        end

        def accept_alert
          return super unless page_load_deferred?

          super.tap { navigation_tracker.await_prompt_closed(current_window) }
        end

        def dismiss_alert
          return super unless page_load_deferred?

          super.tap { navigation_tracker.await_prompt_closed(current_window) }
        end

        private

        def execute(command, *)
          if page_load_deferred? && !UNWAITED_COMMANDS.include?(command)
            navigation_tracker.await_pending(current_window, page_load_timeout)
          end
          super
        end

        def prepare_capabilities_payload(capabilities)
          payload = super
          first_match = payload[:capabilities][:firstMatch]
          first_match = override_for_bidi(first_match, :page_load_strategy, 'none') do |candidate|
            deferred_page_load_strategy(candidate)
          end
          payload[:capabilities][:firstMatch] = first_match
          payload
        end

        def deferred_page_load_strategy(candidate)
          return unless CHROMIUM_BROWSERS.include?(candidate['browserName'])

          strategy = candidate.fetch('pageLoadStrategy', 'normal').to_s
          strategy if %w[normal eager].include?(strategy)
        end

        # A remote end that drops webSocketUrl leaves no BiDi events to wait on, and another firstMatch entry may match
        def page_load_deferred?
          @bidi_overrides.key?(:page_load_strategy) && bidi? && CHROMIUM_BROWSERS.include?(@capabilities[:browser_name])
        end

        # A fragment navigation starts no navigation to wait for; the browser resolves the URL as it navigates
        def same_document?(url)
          url.include?('#') && execute_script(<<~JS, url)
            const withoutFragment = (href) => href.replace(/#.*$/, '');
            return withoutFragment(new URL(arguments[0], location.href).href) === withoutFragment(location.href);
          JS
        rescue Error::JavascriptError
          false
        end
      end # DeferredPageLoad
    end # Remote
  end # WebDriver
end # Selenium
