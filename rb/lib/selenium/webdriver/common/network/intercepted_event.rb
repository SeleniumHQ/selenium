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
      # What request and response events share: the changes a handler stages on headers, cookies and the body,
      # and how a handler settled the event. The first handler to settle it ends the chain, and the command that
      # settles it in the browser is sent once that handler returns.
      #
      # @api private
      #

      class InterceptedEvent
        # @return [String, Object, nil] the body staged to send in place of the original; it is sent as is when a
        #   String, otherwise as JSON
        attr_accessor :body

        def initialize(original)
          @original = original
          @settled_by = nil
          @settlement = nil
        end

        # @return [String] the id the browser gave the request
        def id
          original.request.request
        end

        # @api private
        def settled?
          !@settled_by.nil?
        end

        # @api private
        # @return [Array(Symbol, Hash)] the command to send once the handlers return, with the changes staged when
        #   no handler settled it
        def settlement
          @settlement || default_settlement
        end

        # @api private
        def failure
          [:fail_request, {request: id}]
        end

        # @return [Hash{String => String, Array<String>}] the headers with the changes staged so far; changing them
        #   stages a change. A header sent more than once has an Array of its values.
        def headers(headers = nil)
          unless headers.nil?
            WebDriver.logger.deprecate("#{self.class.name}#headers with headers", '#headers=',
                                       id: :network_headers, reference: REFERENCE)
            self.headers = headers
          end
          staged_headers
        end

        # @raise [ArgumentError] if a value is nil
        def headers=(headers)
          @staged_headers = headers.to_h { |name, value| [name.to_s, header_value(name, value)] }
        end

        # Replaces a header of the same name, whatever its case.
        # @raise [ArgumentError] if the value is nil; remove a header with #remove_header
        def add_header(name, value)
          value = header_value(name, value)
          remove_header(name)
          headers[name.to_s] = value
          nil
        end

        # Removes the headers of the name, whatever its case.
        def remove_header(name)
          headers.delete_if { |staged, _| staged.casecmp?(name.to_s) }
          nil
        end

        # @deprecated Use the cookie methods of a request, or a Set-Cookie header on a response.
        # @return [Hash] names and values that, once this is called, are sent in place of every cookie
        def cookies(cookies = {})
          deprecate_cookies('#cookies')
          legacy = @legacy_cookies || cookies.to_h.dup
          @legacy_cookies = legacy
        end

        # @deprecated Use the cookie methods of a request, or a Set-Cookie header on a response.
        def cookies=(cookies)
          deprecate_cookies('#cookies=')
          @legacy_cookies = cookies.to_h.dup
        end

        private

        def staged_headers
          @staged_headers ||= original_headers.transform_values(&:dup)
        end

        def legacy_cookies
          @legacy_cookies&.map { |name, value| {name: name.to_s, value: value.to_s} }
        end

        def deprecate_cookies(old)
          WebDriver.logger.deprecate("#{self.class.name}#{old}", cookies_replacement,
                                     id: :network_cookies, reference: REFERENCE)
        end

        # Building the parameters raises what the command would refuse while the handler can still rescue it
        def settle(name, parameters, settlement)
          if @settled_by
            raise Error::WebDriverError, "#{self.class.name.to_s.split('::').last} was already settled with " \
                                         "##{@settled_by}; a handler settles an event once"
          end

          parameters.new(**settlement.last)
          @settled_by = name
          @settlement = settlement
          nil
        end

        def staged_changes
          {body: @body,
           headers: (headers if @staged_headers && @staged_headers != original_headers),
           cookies: changed_cookies}
        end

        def changed_cookies
          legacy_cookies
        end

        # A header sent more than once has an Array of its values, since joining them could change what they mean
        def headers_from(list)
          list.each_with_object({}) do |header, headers|
            value = text(header.value)
            headers[header.name] = headers.key?(header.name) ? [*headers[header.name], value] : value
          end
        end

        def header_value(name, value)
          raise ArgumentError, "a value is required for header #{name}" if Array(value).include?(nil) || value.nil?

          value.is_a?(Array) ? value.map(&:to_s) : value.to_s
        end

        def wire_headers(headers)
          headers.flat_map do |name, values|
            values = header_value(name, values)
            (values.is_a?(Array) ? values : [values]).map do |value|
              value = BiDi::Protocol::Network::StringValue.new(value: value)
              BiDi::Protocol::Network::Header.new(name: name.to_s, value: value)
            end
          end
        end

        def text(bytes)
          bytes.is_a?(BiDi::Protocol::Network::Base64Value) ? bytes.value.unpack1('m').to_s : bytes.value
        end

        def wire_changes(changes)
          {headers: changes[:headers] && wire_headers(changes[:headers]),
           cookies: changes[:cookies]&.map { |cookie| wire_cookie(cookie) }}.compact
        end

        def cookie_value(cookie)
          BiDi::Protocol::Network::StringValue.new(value: cookie[:value])
        end

        def wire_body(content)
          return {} if content.nil?

          {body: bytes_value(content.is_a?(String) ? content : content.to_json)}
        end

        # Text is sent as it is; any other bytes, such as an image, as base64
        def bytes_value(content)
          if content.ascii_only? || (content.encoding == Encoding::UTF_8 && content.valid_encoding?)
            BiDi::Protocol::Network::StringValue.new(value: content)
          else
            BiDi::Protocol::Network::Base64Value.new(value: [content].pack('m0'))
          end
        end
      end # InterceptedEvent
    end # Network
  end # WebDriver
end # Selenium
