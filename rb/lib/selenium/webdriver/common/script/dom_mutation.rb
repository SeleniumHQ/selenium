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
      # A change to the DOM, given to handlers added with Script#add_dom_mutation_handler. A field the kind of change
      # has no counterpart for, such as the old value of an attribute that was just added, is nil.
      #
      # @!attribute [r] kind
      #   @return [Symbol] :attributes, :child_list or :character_data
      # @!attribute [r] element
      #   @return [Element, nil] the element changed; for character data, the element holding the text
      # @!attribute [r] attribute_name
      #   @return [String, nil]
      # @!attribute [r] old_value
      #   @return [String, nil] the attribute's value, or the text, before the change
      # @!attribute [r] new_value
      #   @return [String, nil] the attribute's value, or the text, when the change was observed
      # @!attribute [r] added_nodes
      #   @return [Array<Element>, nil] the elements added
      # @!attribute [r] removed_nodes
      #   @return [Array<Element>, nil] the elements removed
      # @!attribute [r] window_handle
      #   @return [String, nil] the window the change happened in, also for a change in one of its frames
      #

      DomMutation = Data.define(:kind, :element, :attribute_name, :old_value, :new_value, :added_nodes, :removed_nodes,
                                :window_handle) do
        # @api private
        def self.from(value, window_handle)
          element = value['element']
          new(kind: value['kind'].to_sym, element: (element if element.is_a?(Element)),
              attribute_name: value['attributeName'], old_value: value['oldValue'], new_value: value['newValue'],
              added_nodes: elements(value['addedNodes']), removed_nodes: elements(value['removedNodes']),
              window_handle: window_handle)
        end

        # @api private
        # Text and comment nodes have no WebDriver reference
        def self.elements(nodes)
          nodes&.grep(Element)
        end
      end
    end # Script
  end # WebDriver
end # Selenium
