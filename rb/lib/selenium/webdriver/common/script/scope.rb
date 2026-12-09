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
      # Where a pinned script or a handler applies: one window and its frames, the windows of one user context, or
      # every window.
      #
      # @api private
      #

      Scope = Data.define(:window_handle, :user_context)

      class Scope
        def self.of(window_handle, user_context)
          raise ArgumentError, 'a window_handle or a user_context narrows it, not both' if window_handle && user_context

          new(window_handle: window_handle, user_context: user_context)
        end

        def contexts = window_handle ? [window_handle] : BiDi::Serialization::UNSET

        def user_contexts = user_context ? [user_context] : BiDi::Serialization::UNSET

        # @param tree [Array<BiDi::Protocol::BrowsingContext::Info>] the windows of the session, or of the one window
        def windows(tree)
          user_context ? tree.select { |info| info.user_context == user_context } : tree
        end

        # @yieldreturn [String, nil] the user context of the window, looked up only when it is needed
        def include?(window)
          return false if window_handle && window_handle != window

          user_context.nil? || user_context == yield
        end
      end
    end # Script
  end # WebDriver
end # Selenium
