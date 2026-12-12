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
    class Navigation
      #
      # Reads and stops the document of a browsing context through BiDi script.
      #
      # @api private
      #

      class Document
        def initialize(script)
          @script = script
        end

        def ready_state(context)
          result = evaluate(context, 'document.readyState')
          result.result.value if result.type == 'success'
        rescue Error::TimeoutError, Error::NoSuchFrameError
          raise
        rescue Error::WebDriverError
          nil
        end

        def stop(context)
          evaluate(context, 'window.stop()')
          nil
        rescue Error::WebDriverError
          nil
        end

        private

        def evaluate(context, expression)
          target = @script.context_target(context: context)
          @script.evaluate(expression: expression, target: target, await_promise: false)
        end
      end # Document
    end # Navigation
  end # WebDriver
end # Selenium
