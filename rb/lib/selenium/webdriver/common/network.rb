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

require 'date'
require 'uri'
require_relative 'network/url_patterns'
require_relative 'network/intercepted_event'
require_relative 'network/intercepted_request'
require_relative 'network/intercepted_response'
require_relative 'network/authentication_challenge'
require_relative 'network/handler_registry'

module Selenium
  module WebDriver
    #
    # Handlers that observe and change the network traffic of a BiDi session, reached through Driver#network.
    #
    # The handler added last is consulted first, until one settles the event. A request or response no handler
    # settles proceeds with the changes staged; a challenge no handler answers is left to the browser. A handler
    # that raises fails the request, or cancels the challenge, and what it raised is raised by the next command.
    #

    class Network
      # @api private
      REFERENCE = 'https://www.selenium.dev/documentation/warnings/bidi-implementation/'

      # @api private
      def initialize(bridge)
        @bridge = bridge
        @request_handlers = HandlerRegistry.new(bridge, :before_request_sent, InterceptedRequest)
        @response_handlers = HandlerRegistry.new(bridge, :response_started, InterceptedResponse)
        @authentication_handlers = HandlerRegistry.new(bridge, :auth_required, AuthenticationChallenge)
      end

      #
      # Adds a handler for the requests of the URLs it applies to. It may read a request, stage changes to it,
      # or settle it with InterceptedRequest#fail, #respond or #submit. Until the handler returns, a command it sends
      # to a window whose page waits for that request waits until a timeout.
      #
      # @param filter [Array<String>] deprecated; use url_patterns:
      # @param url_patterns [String, URI, Hash, Array] the URLs the handler applies to; see UrlPatterns
      # @param pattern_type [Symbol] deprecated; use url_patterns:
      # @param window_handle [String] limits the handler to one window
      # @param user_context [String] limits the handler to the windows of one user context
      # @param collect_body [Boolean] makes the body the browser sent readable as InterceptedRequest#body; bodies over
      #   10 MB are not collected, nor, in Chrome and Edge, those of navigations such as form submissions
      # @yieldparam request [InterceptedRequest]
      # @return [Object] the handle to pass to #remove_request_handler
      #

      def add_request_handler(*filter, url_patterns: nil, pattern_type: nil, window_handle: nil, user_context: nil,
                              collect_body: false, &block)
        url_patterns ||= legacy_url_patterns(filter, pattern_type)
        @request_handlers.add(block, url_patterns: url_patterns, window_handle: window_handle,
                                     user_context: user_context, collect_body: collect_body)
      end

      #
      # Removes the request handler a handle was returned for; a handle it no longer holds is ignored.
      #
      # @raise [ArgumentError] when the handle is for another kind of handler
      #
      # @param handle [Object] what #add_request_handler returned
      #

      def remove_request_handler(handle)
        remove_from(:request, handle)
      end

      #
      # Removes every request handler.
      #

      def clear_request_handlers
        @request_handlers.clear
      end

      #
      # Adds a handler for the responses of the URLs it applies to, before their bodies arrive. It may read a
      # response, stage changes to it, or settle it with InterceptedResponse#fail or #submit. Until the handler returns,
      # a command it sends to a window whose page waits for that response waits until a timeout.
      #
      # @param filter [Array<String>] deprecated; use url_patterns:
      # @param url_patterns [String, URI, Hash, Array] the URLs the handler applies to; see UrlPatterns
      # @param pattern_type [Symbol] deprecated; use url_patterns:
      # @param window_handle [String] limits the handler to one window
      # @param user_context [String] limits the handler to the windows of one user context
      # @yieldparam response [InterceptedResponse]
      # @return [Object] the handle to pass to #remove_response_handler
      #

      def add_response_handler(*filter, url_patterns: nil, pattern_type: nil, window_handle: nil, user_context: nil,
                               &block)
        url_patterns ||= legacy_url_patterns(filter, pattern_type)
        @response_handlers.add(block, url_patterns: url_patterns, window_handle: window_handle,
                                      user_context: user_context)
      end

      #
      # Removes the response handler a handle was returned for; a handle it no longer holds is ignored.
      #
      # @raise [ArgumentError] when the handle is for another kind of handler
      #
      # @param handle [Object] what #add_response_handler returned
      #

      def remove_response_handler(handle)
        remove_from(:response, handle)
      end

      #
      # Removes every response handler.
      #

      def clear_response_handlers
        @response_handlers.clear
      end

      #
      # Adds a handler for the authentication challenges of the URLs it applies to. The handler added last is
      # consulted first, until one answers the challenge; a challenge no handler answers is left to the browser, as
      # if no handler were added. A handler that raises cancels the challenge, even if it answered, and what it raised
      # is raised by the next command. The page that meets a challenge waits until the handler returns, so a command
      # the handler sends to that page's window waits until a timeout.
      #
      # @param username [String] deprecated; use #add_authentication
      # @param password [String] deprecated; use #add_authentication
      # @param filter [Array<String>] deprecated; use url_patterns:
      # @param url_patterns [String, URI, Hash, Array] the URLs the handler applies to; see UrlPatterns
      # @param pattern_type [Symbol] deprecated; use url_patterns:
      # @param window_handle [String] limits the handler to one window
      # @param user_context [String] limits the handler to the windows of one user context
      # @yieldparam challenge [AuthenticationChallenge]
      # @return [Object] the handle to pass to #remove_authentication_handler
      #

      def add_authentication_handler(username = nil, password = nil, *filter, url_patterns: nil, pattern_type: nil,
                                     window_handle: nil, user_context: nil, &block)
        scope = {url_patterns: url_patterns, window_handle: window_handle, user_context: user_context}
        if username || password || !filter.empty? || pattern_type
          return legacy_authentication_handler(username, password, filter, pattern_type, **scope, &block)
        end

        @authentication_handlers.add(block, **scope)
      end

      #
      # Answers the authentication challenges of the URLs it applies to with these credentials. It is an
      # authentication handler, consulted in turn with the others.
      #
      # @param username [String]
      # @param password [String]
      # @param url_patterns [String, URI, Hash, Array] the URLs it applies to; see UrlPatterns
      # @param window_handle [String] limits it to one window
      # @param user_context [String] limits it to the windows of one user context
      # @return [Object] the handle to pass to #remove_authentication_handler
      # @raise [ArgumentError] if the username or password is not a String
      #

      def add_authentication(username:, password:, url_patterns: nil, window_handle: nil, user_context: nil)
        BiDi::Protocol::Network::AuthCredentials.new(username: username, password: password)
        add_authentication_handler(url_patterns: url_patterns, window_handle: window_handle,
                                   user_context: user_context) do |challenge|
          challenge.authenticate(username: username, password: password)
        end
      end

      #
      # Removes the authentication handler a handle was returned for; a handle it no longer holds is ignored.
      #
      # @raise [ArgumentError] when the handle is for another kind of handler
      #
      # @param handle [Object] what #add_authentication_handler or #add_authentication returned
      #

      def remove_authentication_handler(handle)
        remove_from(:authentication, handle)
      end

      #
      # Removes every authentication handler.
      #

      def clear_authentication_handlers
        @authentication_handlers.clear
      end

      #
      # @deprecated Use #remove_request_handler, #remove_response_handler or #remove_authentication_handler.
      # @param handle [Object] what one of the add_*_handler methods returned
      #

      def remove_handler(handle)
        WebDriver.logger.deprecate('Network#remove_handler',
                                   'Network#remove_request_handler, #remove_response_handler or ' \
                                   '#remove_authentication_handler',
                                   id: :network_remove_handler, reference: REFERENCE)
        registries.each_value.find { |registry| registry.include?(handle) }&.remove(handle)
      end

      #
      # @deprecated Use #clear_request_handlers, #clear_response_handlers and #clear_authentication_handlers.
      #

      def clear_handlers
        WebDriver.logger.deprecate('Network#clear_handlers',
                                   'Network#clear_request_handlers, #clear_response_handlers and ' \
                                   '#clear_authentication_handlers',
                                   id: :network_clear_handlers, reference: REFERENCE)
        registries.each_value(&:clear)
        nil
      end

      #
      # @deprecated Keep what each add_*_handler method returns instead.
      # @return [Hash{Object => Hash}] the handle of each handler, mapped to the intercept it added
      #

      def callbacks
        WebDriver.logger.deprecate('Network#callbacks', 'what each add_*_handler method returns',
                                   id: :network_callbacks, reference: REFERENCE)
        registries.each_value.with_object({}) do |registry, callbacks|
          registry.handles.each { |handle| callbacks[handle] = {'intercept' => registry.intercept(handle)} }
        end
      end

      #
      # Answers the authentication challenge of a request with these credentials.
      #
      # @deprecated Use #add_authentication, or #add_authentication_handler to choose credentials per challenge.
      # @param request_id [String] the id the browser gave the request
      # @param username [String]
      # @param password [String]
      #

      def continue_with_auth(request_id, username, password)
        WebDriver.logger.deprecate('Network#continue_with_auth',
                                   'Network#add_authentication or Network#add_authentication_handler',
                                   id: :network_continue_with_auth, reference: REFERENCE)
        credentials = BiDi::Protocol::Network::AuthCredentials.new(username: username, password: password)
        @bridge.bidi_network.continue_with_auth(request: request_id, action: :provide_credentials,
                                                credentials: credentials)
      end

      # @deprecated Use the handler methods on this class. BiDi::Protocol::Network.new(driver) gives direct protocol
      #   access, but is internal and unsupported.
      # @see https://www.selenium.dev/documentation/warnings/bidi-implementation/
      # @return [BiDi::Network]
      def network
        deprecate_network_accessor('Network#network')
      end

      # @deprecated Use the handler methods on this class. BiDi::Protocol::Network.new(driver) gives direct protocol
      #   access, but is internal and unsupported.
      # @see https://www.selenium.dev/documentation/warnings/bidi-implementation/
      # @return [BiDi::Network]
      def bidi
        deprecate_network_accessor('Network#bidi')
      end

      private

      def registries
        {request: @request_handlers, response: @response_handlers, authentication: @authentication_handlers}
      end

      # TODO: ask the handle which handlers it belongs to once handles are typed, instead of searching every family
      def remove_from(family, handle)
        owner, = registries.find { |other, registry| other != family && registry.include?(handle) }
        raise ArgumentError, "#{handle.inspect} is a #{owner} handler; remove it with #remove_#{owner}_handler" if owner

        registries.fetch(family).remove(handle)
      end

      def deprecate_network_accessor(old)
        WebDriver.logger.deprecate(old, 'the handler methods on Network (or, for direct protocol access, the ' \
                                        'internal and unsupported BiDi::Protocol::Network.new(driver))',
                                   id: :network_bidi, reference: REFERENCE)
        legacy_network
      end

      def legacy_network
        @legacy_network ||= BiDi::Network.new(@bridge.bidi)
      end

      def legacy_authentication_handler(username, password, filter, pattern_type, url_patterns:, window_handle:,
                                        user_context:, &block)
        url_patterns ||= legacy_url_patterns(filter, pattern_type)
        scope = {url_patterns: url_patterns, window_handle: window_handle, user_context: user_context}
        return add_authentication_handler(**scope, &block) unless username && password

        WebDriver.logger.deprecate('Network#add_authentication_handler with a username and password',
                                   'Network#add_authentication(username:, password:)',
                                   id: :network_auth_credentials, reference: REFERENCE)
        add_authentication(username: username, password: password, **scope)
      end

      # Filters were only sent with a pattern_type, so without one they match every request
      def legacy_url_patterns(filter, pattern_type)
        filter = filter.flatten
        return if filter.empty? && pattern_type.nil?
        raise ArgumentError, "Unknown pattern type: #{pattern_type}" unless [nil, :string, :url].include?(pattern_type)

        WebDriver.logger.deprecate('positional URL filters and pattern_type:', 'url_patterns:',
                                   id: :network_url_filters, reference: REFERENCE)
        return if filter.empty? || pattern_type.nil?

        pattern_type == :url ? filter.map { |url| url_components(url) } : filter
      end

      def url_components(url)
        uri = URI.parse(url)
        {protocol: uri.scheme || '', hostname: uri.host || '', port: uri.port.to_s, pathname: uri.path || '',
         search: uri.query || ''}
      end
    end # Network
  end # WebDriver
end # Selenium
