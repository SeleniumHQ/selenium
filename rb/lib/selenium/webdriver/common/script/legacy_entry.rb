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
      # The Struct API of the log entries that ConsoleMessage and JavaScriptError replace, kept for code written
      # against them. The includer lists the members of its old entry in LEGACY_FIELDS.
      #
      # @api private
      #

      module LegacyEntry
        # @deprecated Use the readers, such as #level.
        def to_h(&block)
          deprecate("#{payload_name}#to_h", "the readers of #{payload_name}")
          legacy.to_h(&block)
        end

        # @deprecated Use the readers, such as #level.
        def [](member)
          deprecate("#{payload_name}#[]", "the readers of #{payload_name}")
          values = legacy
          member.is_a?(Integer) ? values.values.fetch(member) : values.fetch(member.to_sym)
        end

        private

        def legacy
          self.class::LEGACY_FIELDS.to_h { |key| [key.gsub(/([A-Z])/, '_\1').downcase.to_sym, @entry[key]] }
        end

        def payload_name = self.class.name.split('::').last

        def deprecate(old, new)
          WebDriver.logger.deprecate(old, new, id: :script_payload, reference: Script::REFERENCE)
        end
      end # LegacyEntry
    end # Script
  end # WebDriver
end # Selenium
