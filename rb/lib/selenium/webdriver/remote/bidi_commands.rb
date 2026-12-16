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

        FRAME_LOOKUP_SANDBOX = 'selenium'

        # @return [String] the browsing context commands act in: the window, or the frame switched to
        # @raise [Error::UnsupportedOperationError] in a frame the browser could not identify
        def current_context
          return @current_context ||= window_handle if frame_parents.empty?

          @current_context || raise(Error::UnsupportedOperationError, 'the browser could not identify this frame')
        end

        def current_window
          context_tree.top_level(current_context)
        rescue Error::WebDriverError
          window_handle
        end

        def switch_to_window(name)
          super.tap { enter_window(name) }
        end

        def switch_to_frame(id)
          frame = id.is_a?(String) ? find_element_by('id', id) : id
          return super.tap { enter_window(current_window) } if frame.nil?

          super(frame).tap do
            context = frame_context(frame)
            frame_parents << @current_context
            @current_context = context
          end
        end

        def switch_to_parent_frame
          super.tap { @current_context = frame_parents.pop unless frame_parents.empty? }
        end

        def get(url)
          leave_frames { super }
        end

        def go_back
          leave_frames { super }
        end

        def go_forward
          leave_frames { super }
        end

        def refresh
          leave_frames { super }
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

        # The frame's window proxy, returned by a script in its parent, names its browsing context. A sandbox keeps
        # page scripts that replace window.frames or contentWindow from changing the answer.
        def frame_context(frame)
          declaration = frame.is_a?(Integer) ? '(index) => window.frames[index]' : '(frame) => frame.contentWindow'
          target = bidi_script.context_target(context: current_context, sandbox: FRAME_LOOKUP_SANDBOX)
          result = bidi_script.call_function(function_declaration: declaration, await_promise: false, target: target,
                                             arguments: [frame_argument(frame)])
          Script.check(result).result.value.context
        rescue Error::WebDriverError => e
          # The switch itself worked. Safari drops script arguments, so it cannot answer.
          WebDriver.logger.info("Could not identify the frame over BiDi: #{e.message}", id: :script)
          nil
        end

        def frame_argument(frame)
          protocol = BiDi::Protocol::Script
          return protocol::NumberValue.new(value: frame) if frame.is_a?(Integer)

          protocol::SharedReference.new(shared_id: frame.ref.last)
        end

        # The contexts switched from, the window first, so returning to a parent needs no lookup even once a frame
        # is removed
        def frame_parents
          @frame_parents ||= []
        end

        def enter_window(window)
          frame_parents.clear
          @current_context = window
        end

        # Classic navigation returns commands to the window from any frame switched to
        def leave_frames
          window = frame_parents.first
          yield.tap { enter_window(window) if window }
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
