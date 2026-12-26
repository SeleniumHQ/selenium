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
      # The request a request handler is given. Handlers consulted after this one see the changes it stages,
      # and the request is sent with them unless a handler settles it otherwise.
      #

      class InterceptedRequest < InterceptedEvent
        # The event as the browser sent it, with the request unchanged by any handler in original.request. Its fields
        # follow the WebDriver BiDi spec, not the deprecation policy.
        # @return [BiDi::Protocol::Network::BeforeRequestSentParameters]
        # @see https://www.selenium.dev/documentation/warnings/bidi-implementation/
        attr_reader :original

        attr_writer :url, :method

        # @api private
        # Whether the handler being consulted asked for the body with collect_body:
        attr_writer :collects_body

        # @api private
        def initialize(original, body: nil)
          super(original)
          @collected_body = body
          @collects_body = false
          @url = nil
          @method = nil
        end

        # @return [String] the URL with the change staged, if any
        def url
          @url || original.request.url
        end

        # @return [String] the HTTP method, such as 'GET', with the change staged, if any
        def method
          @method || original.request.method_
        end

        # @return [Array<Hash>] the cookies to send with the changes staged so far, as Manager#all_cookies gives them
        def all_cookies
          staged_cookies.map(&:dup)
        end

        # @return [Hash] the cookie with the name, as Manager#cookie_named gives it
        # @raise [Error::NoSuchCookieError] when no cookie has the name
        def cookie_named(name)
          cookie = staged_cookies.find { |staged| staged[:name] == name.to_s }
          raise Error::NoSuchCookieError, "no cookie named #{name}" unless cookie

          cookie.dup
        end

        # Stages a cookie to send with the request, replacing any with its name. A Cookie header carries only a name
        # and a value.
        # @raise [ArgumentError] if the name or the value is nil
        def add_cookie(name:, value:)
          raise ArgumentError, 'name is required' unless name
          raise ArgumentError, 'value is required' unless value

          delete_cookie(name)
          staged_cookies << {name: name.to_s, value: value.to_s}
          nil
        end

        def delete_cookie(name)
          staged_cookies.reject! { |cookie| cookie[:name] == name.to_s }
          nil
        end

        def delete_all_cookies
          staged_cookies.clear
          nil
        end

        # @return [String, Object, nil] the body staged to send, if any; otherwise the body the browser sent, when the
        #   handler was added with collect_body: true and the browser had one. That one is frozen: stage a change
        #   with #body=
        def body
          return @body unless @body.nil?
          return unless @collects_body

          @original_body ||= text(@collected_body).dup.freeze if @collected_body
        end

        # @deprecated Use #url, or #original for the rest of the request.
        # @return [Hash] the request as the browser sent it, keyed by its wire names
        def request
          WebDriver.logger.deprecate("#{self.class.name}#request", '#url, or #original for the rest of the request',
                                     id: :network_request_hash, reference: REFERENCE)
          original.request.as_json
        end

        # Ends the request with a network error once the handler returns; it does not reach the server.
        # @raise [Error::WebDriverError] if the request was already settled
        def fail
          settle(:fail, BiDi::Protocol::Network::FailRequestParameters, failure)
        end

        # Replies to the request with a response made here once the handler returns; it does not reach the server.
        #
        # @param content [String, Object, nil] the response body, sent as is when a String, otherwise as JSON
        # @param status [Integer]
        # @param headers [Hash{String => String}] the response headers
        # @raise [Error::WebDriverError] if the request was already settled
        # @raise [ArgumentError] if the browser would refuse a value
        def respond(content: nil, status: 200, headers: {})
          settle(:respond, BiDi::Protocol::Network::ProvideResponseParameters,
                 [:provide_response, {request: id, **mock(content, status, headers)}])
        end

        # Sends the request with the changes staged so far once the handler returns, and consults no further handler.
        # @raise [Error::WebDriverError] if the request was already settled
        # @raise [ArgumentError] if the browser would refuse a staged value
        def submit
          settle(:submit, BiDi::Protocol::Network::ContinueRequestParameters, default_settlement)
        end

        # @deprecated Use #submit, or return without settling to let the request proceed after the other handlers.
        def continue
          WebDriver.logger.deprecate("#{self.class.name}#continue", '#submit, or return without settling',
                                     id: :network_continue, reference: REFERENCE)
          submit
        end

        # @api private
        def changes
          {url: @url, method: @method, **staged_changes}.compact
        end

        private

        def default_settlement
          [:continue_request, {request: id, **wire_request_changes}]
        end

        def original_headers
          @original_headers ||= headers_from(original.request.headers).freeze
        end

        def original_cookies
          @original_cookies ||= original.request.cookies.map { |cookie|
            {name: cookie.name, value: text(cookie.value), path: cookie.path, domain: cookie.domain,
             expires: (Time.at(cookie.expiry).utc.to_datetime if cookie.expiry.is_a?(Integer)),
             same_site: (cookie.same_site.to_s.capitalize unless cookie.same_site.to_s == 'default'),
             http_only: cookie.http_only, secure: cookie.secure}.freeze
          }.freeze
        end

        def staged_cookies
          @staged_cookies ||= original_cookies.map(&:dup)
        end

        def changed_cookies
          super || (@staged_cookies if @staged_cookies && @staged_cookies != original_cookies)
        end

        def cookies_replacement
          '#all_cookies, #add_cookie, #cookie_named or #delete_cookie'
        end

        def wire_cookie(cookie)
          BiDi::Protocol::Network::CookieHeader.new(name: cookie[:name], value: cookie_value(cookie))
        end

        # Chromium before 158 continues to the server a response given neither a body nor headers
        def mock(content, status, headers)
          {status_code: status, **wire_body(content.nil? ? '' : content),
           **(headers.empty? ? {} : {headers: wire_headers(headers)})}
        end

        def wire_request_changes
          changes = self.changes
          {url: changes[:url], method_: changes[:method], **wire_body(changes[:body]),
           **wire_changes(changes)}.compact
        end
      end # InterceptedRequest
    end # Network
  end # WebDriver
end # Selenium
