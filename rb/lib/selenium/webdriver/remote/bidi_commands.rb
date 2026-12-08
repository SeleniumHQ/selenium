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

require 'selenium/webdriver/bidi/protocol'

module Selenium
  module WebDriver
    module Remote
      # Classic commands sent over BiDi, for a session whose socket reaches a browser.
      # The includer supplies #connection.
      # @api private
      module BiDiCommands
        DEFAULT_PAGE_LOAD_TIMEOUT = 300

        DEFAULT_SCRIPT_TIMEOUT = 30

        def current_window
          @current_window ||= window_handle
        end

        def switch_to_window(name)
          super.tap { @current_window = name }
        end

        def timeouts=(timeouts)
          super.tap do
            page_load = timeouts['pageLoad'] || timeouts[:pageLoad]
            @page_load_timeout = page_load / 1000.0 if page_load
            script = [:script, 'script'].find { |name| timeouts.key?(name) }
            @script_timeout = seconds(timeouts[script]) if script
          end
        end

        # Kept locally, since BiDi has no script timeout to ask the remote end for
        # @return [Numeric, nil] seconds; nil when scripts may run indefinitely
        def script_timeout
          return @script_timeout if defined?(@script_timeout)

          timeouts = capabilities.timeouts
          @script_timeout = timeouts.key?(:script) ? seconds(timeouts[:script]) : DEFAULT_SCRIPT_TIMEOUT
        end

        def install_web_extension(path)
          result = bidi_web_extension.install(extension_data: web_extension_data(path))
          WebExtension.new(result.extension)
        end

        def uninstall_web_extension(id)
          bidi_web_extension.uninstall(extension: id)
          nil
        end

        private

        # Negative, like nil, lets a script run indefinitely
        def seconds(milliseconds)
          milliseconds / 1000.0 if milliseconds && milliseconds >= 0
        end

        # A directory only resolves on the machine running the browser, so upload it to the remote
        # end and reference the returned path; archives and base64 bytes travel inline.
        def web_extension_data(path)
          return bidi_web_extension.extension_base64_encoded(value: encode_extension(path)) unless File.directory?(path)

          path = upload(path) if respond_to?(:upload)
          bidi_web_extension.extension_path(path: path)
        end

        def navigation_tracker
          @navigation_tracker ||= Navigation::Tracker.new(self, capabilities[:page_load_strategy])
        end

        def page_load_timeout
          @page_load_timeout ||= begin
            timeout = capabilities.page_load_timeout
            timeout ? timeout / 1000.0 : DEFAULT_PAGE_LOAD_TIMEOUT
          end
        end
      end # BiDiCommands
    end # Remote
  end # WebDriver
end # Selenium
