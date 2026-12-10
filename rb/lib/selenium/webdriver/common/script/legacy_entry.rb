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
        STRUCT_METHODS = %i[to_h [] each each_pair members values to_a values_at size length dig select filter
                            deconstruct deconstruct_keys].freeze

        # steep:ignore:start
        STRUCT_METHODS.each do |name|
          # @deprecated Use the readers, such as #level.
          define_method(name) do |*args, &block|
            deprecate("#{payload_name}##{name}", "the readers of #{payload_name}")
            legacy.public_send(name, *args, &block)
          end
        end
        # steep:ignore:end

        private

        def legacy
          @legacy ||= begin
            members = self.class::LEGACY_FIELDS.map { |key| key.gsub(/([A-Z])/, '_\1').downcase.to_sym }
            ::Struct.new(*members).new(*self.class::LEGACY_FIELDS.map { |key| @entry[key] })
          end
        end

        def payload_name = self.class.name.split('::').last

        def deprecate(old, new)
          WebDriver.logger.deprecate(old, new, id: :script_payload, reference: Script::REFERENCE)
        end
      end # LegacyEntry
    end # Script
  end # WebDriver
end # Selenium
