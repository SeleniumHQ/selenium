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
    class Script
      #
      # A message the page wrote to the console, given to handlers added with Script#add_console_message_handler.
      #

      class ConsoleMessage
        include LegacyEntry

        LEGACY_FIELDS = %w[level text timestamp stackTrace type source method args].freeze

        # @return [String] debug, info, warn or error
        attr_reader :level
        # @return [String, nil]
        attr_reader :text
        # @return [Array] what was passed to the console method, converted as Driver#execute_script converts results
        attr_reader :arguments
        # @return [Integer] milliseconds since the epoch
        attr_reader :timestamp
        # @return [String, nil] the window the message came from, also for a message from one of its frames
        attr_reader :window_handle

        # @api private
        def initialize(entry, arguments:, window_handle:)
          @entry = entry
          @level = entry['level']
          @text = entry['text']
          @arguments = arguments
          @timestamp = entry['timestamp']
          @window_handle = window_handle
        end

        # @return [String] always console
        def type
          'console'
        end

        # Object#method still answers for a name, since this has long answered the console method without one
        # @return [String] the console method, such as log or warn
        def method(name = nil)
          name ? super : @entry['method']
        end

        # @deprecated Use #arguments, which converts them as Driver#execute_script converts results.
        def args
          deprecate('ConsoleMessage#args', 'ConsoleMessage#arguments')
          @entry['args']
        end

        # @deprecated Use #window_handle.
        def source
          deprecate('ConsoleMessage#source', 'ConsoleMessage#window_handle')
          @entry['source']
        end

        # @deprecated A console message has no stack trace; Script#add_javascript_error_handler gives one for errors.
        def stack_trace
          deprecate('ConsoleMessage#stack_trace', 'JavaScriptError#stacktrace')
          @entry['stackTrace']
        end
      end # ConsoleMessage
    end # Script
  end # WebDriver
end # Selenium
