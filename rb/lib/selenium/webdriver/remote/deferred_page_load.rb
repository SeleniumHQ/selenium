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

        # Navigating replaces a loading page, and the rest act on the session or on a prompt that blocks the page
        UNWAITED_COMMANDS = %i[
          new_session delete_session status get_timeouts set_timeout get_log get_available_log_types upload_file
          get refresh back forward
          get_window_handle get_window_handles switch_to_window close_window new_window
          dismiss_alert accept_alert get_alert_text send_alert_text
        ].freeze

        # ChromeDriver raises for a navigation that fails with a connection error, a net error code from -100 to -199
        CONNECTION_ERRORS = %w[
          CONNECTION_CLOSED CONNECTION_RESET CONNECTION_REFUSED CONNECTION_ABORTED CONNECTION_FAILED
          NAME_NOT_RESOLVED INTERNET_DISCONNECTED SSL_PROTOCOL_ERROR ADDRESS_INVALID ADDRESS_UNREACHABLE
          SSL_CLIENT_AUTH_CERT_NEEDED TUNNEL_CONNECTION_FAILED NO_SSL_VERSIONS_ENABLED
          SSL_VERSION_OR_CIPHER_MISMATCH SSL_RENEGOTIATION_REQUESTED PROXY_AUTH_UNSUPPORTED
          BAD_SSL_CLIENT_AUTH_CERT CONNECTION_TIMED_OUT HOST_RESOLVER_QUEUE_TOO_LARGE SOCKS_CONNECTION_FAILED
          SOCKS_CONNECTION_HOST_UNREACHABLE ALPN_NEGOTIATION_FAILED SSL_NO_RENEGOTIATION
          WINSOCK_UNEXPECTED_WRITTEN_BYTES SSL_DECOMPRESSION_FAILURE_ALERT SSL_BAD_RECORD_MAC_ALERT
          PROXY_AUTH_REQUESTED PROXY_CONNECTION_FAILED MANDATORY_PROXY_CONFIGURATION_FAILED
          PRECONNECT_MAX_SOCKET_LIMIT SSL_CLIENT_AUTH_PRIVATE_KEY_ACCESS_DENIED
          SSL_CLIENT_AUTH_CERT_NO_PRIVATE_KEY PROXY_CERTIFICATE_INVALID NAME_RESOLUTION_FAILED
          NETWORK_ACCESS_DENIED TEMPORARILY_THROTTLED HTTPS_PROXY_TUNNEL_RESPONSE_REDIRECT
          SSL_CLIENT_AUTH_SIGNATURE_FAILED MSG_TOO_BIG WS_PROTOCOL_ERROR ADDRESS_IN_USE
          SSL_HANDSHAKE_NOT_COMPLETED SSL_BAD_PEER_PUBLIC_KEY SSL_PINNED_KEY_NOT_IN_CERT_CHAIN
          CLIENT_AUTH_CERT_TYPE_UNSUPPORTED SSL_DECRYPT_ERROR_ALERT WS_THROTTLE_QUEUE_TOO_LARGE
          SSL_SERVER_CERT_CHANGED SSL_UNRECOGNIZED_NAME_ALERT SOCKET_SET_RECEIVE_BUFFER_SIZE_ERROR
          SOCKET_SET_SEND_BUFFER_SIZE_ERROR SOCKET_RECEIVE_BUFFER_SIZE_UNCHANGEABLE
          SOCKET_SEND_BUFFER_SIZE_UNCHANGEABLE SSL_CLIENT_AUTH_CERT_BAD_FORMAT ICANN_NAME_COLLISION
          SSL_SERVER_CERT_BAD_FORMAT CT_STH_PARSING_FAILED CT_STH_INCOMPLETE
          UNABLE_TO_REUSE_CONNECTION_FOR_PROXY_AUTH CT_CONSISTENCY_PROOF_PARSING_FAILED SSL_OBSOLETE_CIPHER
          WS_UPGRADE READ_IF_READY_NOT_IMPLEMENTED NO_BUFFER_SPACE SSL_CLIENT_AUTH_NO_COMMON_ALGORITHMS
          EARLY_DATA_REJECTED WRONG_VERSION_ON_EARLY_DATA TLS13_DOWNGRADE_DETECTED SSL_KEY_USAGE_INCOMPATIBLE
          INVALID_ECH_CONFIG_LIST ECH_NOT_NEGOTIATED ECH_FALLBACK_CERTIFICATE_INVALID
          PROXY_UNABLE_TO_CONNECT_TO_DESTINATION PROXY_DELEGATE_CANCELED_CONNECT_REQUEST
          PROXY_DELEGATE_CANCELED_CONNECT_RESPONSE CONTROL_MSG_TOO_BIG MULTICAST_NOT_ALLOWED
        ].map { |name| "net::ERR_#{name}" }.freeze

        # A fragment navigation starts no navigation to wait for; the browser resolves the URL as it navigates
        SAME_DOCUMENT = <<~JS
          (url) => {
            const withoutFragment = (href) => href.replace(/#.*$/, '');
            return withoutFragment(new URL(url, location.href).href) === withoutFragment(location.href);
          }
        JS

        def get(url)
          return super if !page_load_deferred? || same_document?(url)

          navigation_tracker.await(current_window, page_load_timeout,
                                   always_navigates: true, raise_for: CONNECTION_ERRORS) { super }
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

        # A script gets no answer while a prompt is open, and navigating then raises for the prompt
        def same_document?(url)
          return false if !url.include?('#') || navigation_tracker.prompt_open?(current_window)

          target = bidi_script.context_target(context: current_window)
          result = bidi_script.evaluate(expression: "(#{SAME_DOCUMENT})(#{JSON.generate(url)})", target: target,
                                        await_promise: false)
          value = result.result if result.is_a?(BiDi::Protocol::Script::EvaluationResultSuccess)
          value.is_a?(BiDi::Protocol::Script::BooleanValue) && value.value
        end
      end # DeferredPageLoad
    end # Remote
  end # WebDriver
end # Selenium
