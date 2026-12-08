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
      # An error the page did not catch, given to handlers added with Script#add_javascript_error_handler.
      #

      class JavaScriptError
        include LegacyEntry

        LEGACY_FIELDS = %w[level text timestamp stackTrace type source].freeze

        # @return [String, nil]
        attr_reader :message
        # @return [String, nil] one line per frame, innermost first
        attr_reader :stacktrace
        # @return [String] always error
        attr_reader :level
        # @return [Integer] milliseconds since the epoch
        attr_reader :timestamp
        # @return [String, nil] the window the error came from, also for an error in one of its frames
        attr_reader :window_handle

        # @api private
        def initialize(entry, window_handle:)
          @entry = entry
          @message = entry['text']
          @stacktrace = self.class.format(entry['stackTrace'])
          @level = entry['level']
          @timestamp = entry['timestamp']
          @window_handle = window_handle
        end

        # @api private
        def self.format(stack_trace)
          frames = stack_trace && stack_trace['callFrames']
          return if frames.nil? || frames.empty?

          lines = frames.map do |frame|
            name = frame['functionName'].to_s.empty? ? '<anonymous>' : frame['functionName']
            "at #{name} (#{frame['url']}:#{frame['lineNumber']}:#{frame['columnNumber']})"
          end
          lines.join("\n")
        end

        # @return [String] always javascript
        def type
          'javascript'
        end

        # @deprecated Use #message.
        def text
          deprecate('JavaScriptError#text', 'JavaScriptError#message')
          @message
        end

        # @deprecated Use #stacktrace.
        def stack_trace
          deprecate('JavaScriptError#stack_trace', 'JavaScriptError#stacktrace')
          @entry['stackTrace']
        end

        # @deprecated Use #window_handle.
        def source
          deprecate('JavaScriptError#source', 'JavaScriptError#window_handle')
          @entry['source']
        end
      end # JavaScriptError
    end # Script
  end # WebDriver
end # Selenium
