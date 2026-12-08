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
      # What Script#pin returns: pass it to Script#execute to invoke the pinned script, and to Script#unpin to discard it.
      #

      class PinnedScript
        # @api private
        attr_reader :id, :key, :source, :sandbox

        # @api private
        def initialize(id:, key:, source:, sandbox:)
          @id = id
          @key = key
          @source = source
          @sandbox = sandbox
          @pinned = true
        end

        # @api private
        def unpin!
          @pinned = false
        end

        def pinned?
          @pinned
        end

        def inspect
          "#<#{self.class.name} #{@pinned ? 'pinned' : 'unpinned'}>"
        end
      end # PinnedScript
    end # Script
  end # WebDriver
end # Selenium
