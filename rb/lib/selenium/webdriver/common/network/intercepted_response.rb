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
      # The response a response handler is given, before its body arrives. Handlers consulted after this one see
      # the changes it stages, and the response is passed on with them unless a handler settles it otherwise.
      #

      class InterceptedResponse < InterceptedEvent
        Credentials = Struct.new(:username, :password)
        private_constant :Credentials

        # The event as the browser sent it, with the response unchanged by any handler in original.response and the
        # request that produced it in original.request. Its fields follow the WebDriver BiDi spec, not the
        # deprecation policy.
        # @return [BiDi::Protocol::Network::ResponseStartedParameters]
        # @see https://www.selenium.dev/documentation/warnings/bidi-implementation/
        attr_reader :original

        attr_writer :status, :reason

        # @api private
        def initialize(original)
          super
          @status = nil
          @reason = nil
        end

        # @return [String]
        def url
          original.response.url
        end

        # @return [Integer] the HTTP status code, with the change staged, if any
        def status
          @status || original.response.status
        end

        # @return [String] the HTTP reason phrase, with the change staged, if any
        def reason
          @reason || original.response.status_text
        end

        # @deprecated Use #original for the request that produced the response.
        # @return [Hash] the request that produced the response, keyed by its wire names
        def request
          WebDriver.logger.deprecate("#{self.class.name}#request", '#original for the request that produced it',
                                     id: :network_request_hash, reference: REFERENCE)
          original.request.as_json
        end

        # @deprecated Credentials answer an authentication challenge; use Network#add_authentication.
        def credentials(username: nil, password: nil)
          WebDriver.logger.deprecate("#{self.class.name}#credentials", 'Network#add_authentication',
                                     id: :network_response_credentials, reference: REFERENCE)
          @credentials ||= Credentials.new(username, password)
        end

        # Ends the request with a network error once the handler returns.
        # @raise [Error::WebDriverError] if the response was already settled
        def fail
          settle(:fail, BiDi::Protocol::Network::FailRequestParameters, failure)
        end

        # Passes the response on with the changes staged so far once the handler returns, and consults no further
        # handler.
        #
        # @param content [String, Object, nil] a body to send in place of the one from the server; as is when a
        #   String, otherwise as JSON
        # @raise [Error::WebDriverError] if the response was already settled
        # @raise [ArgumentError] if the browser would refuse a staged value
        def submit(content: nil)
          command, args = response_settlement(content)
          parameters = if command == :provide_response
                         BiDi::Protocol::Network::ProvideResponseParameters
                       else
                         BiDi::Protocol::Network::ContinueResponseParameters
                       end
          settle(:submit, parameters, [command, args])
        end

        # @deprecated Use #submit, or return without settling to let the response proceed after the other handlers.
        def continue
          WebDriver.logger.deprecate("#{self.class.name}#continue", '#submit, or return without settling',
                                     id: :network_continue, reference: REFERENCE)
          submit
        end

        # @deprecated Use #submit(content:).
        def provide_response
          WebDriver.logger.deprecate("#{self.class.name}#provide_response", '#submit(content:)',
                                     id: :network_provide_response, reference: REFERENCE)
          submit
        end

        # @api private
        def changes
          {status: @status, reason: @reason, **staged_changes}.compact
        end

        private

        def default_settlement
          response_settlement(nil)
        end

        # A body replaces the server's, which only provideResponse can do
        def response_settlement(content)
          changes = self.changes
          content = changes[:body] if content.nil?
          wire = {request: id, status_code: changes[:status], reason_phrase: changes[:reason],
                  **wire_changes(changes)}.compact
          return [:continue_response, {**wire, credentials: wire_credentials}.compact] if content.nil?

          [:provide_response, {**wire, **wire_body(content)}]
        end

        def wire_credentials
          username = @credentials&.username
          password = @credentials&.password
          return if username.nil? || password.nil?

          BiDi::Protocol::Network::AuthCredentials.new(username: username, password: password)
        end

        def original_headers
          @original_headers ||= headers_from(original.response.headers).freeze
        end

        def cookies_replacement
          '#add_header with a Set-Cookie header'
        end

        def wire_cookie(cookie)
          BiDi::Protocol::Network::SetCookieHeader.new(name: cookie[:name], value: cookie_value(cookie))
        end
      end # InterceptedResponse
    end # Network
  end # WebDriver
end # Selenium
