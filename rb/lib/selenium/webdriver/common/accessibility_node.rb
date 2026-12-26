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
    AccessibilityNode = Data.define(:role, :name, :description, :value, :url, :states, :element, :children)

    #
    # One node of an accessibility snapshot.
    #
    # The tree is computed from the page by Selenium; it is not the browser's own accessibility tree.
    # Nodes are immutable: +states+ and +children+ are frozen, a collection that arrives unfrozen
    # being duplicated first so the caller's own is left alone.
    #
    # +inspect+ and +to_s+ describe the node alone, so a node in an error message does not print its
    # whole tree; +to_text+ renders the tree. +==+ and +hash+ compare the whole subtree recursively,
    # which a tree thousands of levels deep can be too deep for.
    #
    # @!attribute [r] role
    #   @return [String] the node's role, e.g. +"button"+ or +"heading"+
    # @!attribute [r] name
    #   @return [String] the accessible name
    # @!attribute [r] description
    #   @return [String] the accessible description, empty when there is none
    # @!attribute [r] value
    #   @return [String, nil] the current value, for example of a text input
    # @!attribute [r] url
    #   @return [String, nil] the link target, for links
    # @!attribute [r] states
    #   @return [Hash{Symbol => Object}] state flags such as +:checked+, +:disabled+ or +:level+
    # @!attribute [r] element
    #   @return [Element, nil] the element this node was computed from, when there is one. An element
    #     inside a child frame can be used for further commands only after the driver switches into
    #     that frame; the snapshot never switches implicitly.
    # @!attribute [r] children
    #   @return [Array<AccessibilityNode>] child nodes in document order
    #
    class AccessibilityNode
      # The states the text form writes, in the order it writes them.
      STATE_ORDER = %i[checked pressed expanded selected level disabled focused].freeze

      def initialize(role:, name:, description: '', value: nil, url: nil, states: {}, element: nil, children: [])
        states = states.dup.freeze unless states.frozen?
        children = children.dup.freeze unless children.frozen?
        super
      end

      #
      # Builds a node from the accessibility atom's parsed JSON, leaving +data+ untouched.
      #
      # Each node is a Hash with String keys: +role+, +name+, optional +description+, +value+, +url+,
      # +states+ (String keys, the String +"mixed"+ for a tri-state), optional +element+ (an index into
      # +elements+), and either +children+ (an Array of nodes) or +frame+ (an Integer). A node with
      # +frame+ takes its children from the block, which receives that Integer.
      #
      # @api private
      # @param [Hash] data parsed atom JSON for one node
      # @param [Array<Element>] elements the elements the +element+ indexes refer to
      # @yieldparam [Integer] frame_index
      # @yieldreturn [Array<AccessibilityNode>] the children of the frame's document
      # @return [AccessibilityNode]
      #

      def self.from_wire(data, elements)
        # Parents come before their children, so building in reverse has the children ready.
        order = [data]
        order.each { |node| order.concat(node.fetch('children', [])) unless node.key?('frame') }

        # Frame indexes count up in document order, so the frames are asked for in that order.
        frames = {}.compare_by_identity
        order.select { |node| node.key?('frame') }.sort_by { |node| node['frame'] }.each do |node|
          frames[node] = yield node['frame']
        end

        built = {}.compare_by_identity
        order.reverse_each do |node|
          children = frames.fetch(node) { node.fetch('children', []).map { |child| built.fetch(child) } }
          built[node] = build(node, elements, children)
        end
        built[data]
      end

      def self.build(data, elements, children)
        states = data.fetch('states', {}).to_h { |key, value| [key.to_sym, value == 'mixed' ? :mixed : value] }
        index = data['element']

        new(role: data['role'], name: data['name'], description: data['description'] || '',
            value: data['value'], url: data['url'], states: states,
            element: index && elements.fetch(index), children: children)
      end
      private_class_method :build

      #
      # Yields this node, then each descendant, depth-first.
      #
      # @yieldparam [AccessibilityNode] node
      # @return [AccessibilityNode, Enumerator] self when a block is given, otherwise an Enumerator
      #

      def each_node
        return enum_for(:each_node) unless block_given?

        # @type var pending: Array[AccessibilityNode]
        pending = [self]
        while (node = pending.pop)
          yield node
          pending.concat(node.children.reverse)
        end
        self
      end

      #
      # @return [Boolean] true only when +states[:checked]+ is +true+; +:mixed+ answers false,
      #   read +states[:checked]+ for the tri-state
      #

      def checked?
        states[:checked] == true
      end

      #
      # @return [Boolean] true only when +states[:pressed]+ is +true+; +:mixed+ answers false,
      #   read +states[:pressed]+ for the tri-state
      #

      def pressed?
        states[:pressed] == true
      end

      #
      # @return [Boolean] true only when +states[:expanded]+ is +true+
      #

      def expanded?
        states[:expanded] == true
      end

      #
      # @return [Boolean] true only when +states[:selected]+ is +true+
      #

      def selected?
        states[:selected] == true
      end

      #
      # @return [Boolean] true only when +states[:disabled]+ is +true+
      #

      def disabled?
        states[:disabled] == true
      end

      #
      # @return [Boolean] true only when +states[:focused]+ is +true+
      #

      def focused?
        states[:focused] == true
      end

      #
      # @return [Integer, nil] the heading level, when the node has one
      #

      def level
        states[:level]
      end

      #
      # Renders the tree in the accessibility snapshot text form: one line per node,
      # +- role "name" [state] [state=value]: value+, children indented two spaces more.
      # The tree is computed by Selenium, not the browser's own accessibility tree.
      #
      # @return [String] the text form, without a trailing newline
      #

      def to_text
        lines = []
        # @type var pending: Array[[AccessibilityNode, String]]
        pending = [[self, '']]
        while (entry = pending.pop)
          node, indent = entry
          lines << "#{indent}#{node.line}"
          pending.concat(node.children.reverse.map { |child| [child, "#{indent}  "] })
        end
        lines.join("\n")
      end

      #
      # Describes this node alone: its role, name and number of children. Use +to_text+ for the tree.
      #
      # @return [String]
      #

      def inspect
        "#<#{self.class.name} role=#{role.inspect} name=#{name.inspect} children=#{children.size}>"
      end
      alias to_s inspect

      # @api private
      def pretty_print(printer)
        printer.text(inspect)
      end

      protected

      # Protected so the root can render its descendants.
      def line
        return "- text: #{name}" if role == 'text'

        out = "- #{role}"
        out += " #{quote(name)}" unless name.empty?
        out += state_tokens
        out += ": #{escape_value(value)}" if value && !value.empty?
        out
      end

      private

      # A true state bare, a false one left out, any other value spelled.
      def state_tokens
        STATE_ORDER.filter_map { |key|
          next unless states.key?(key)

          state = states[key]
          next if state == false

          state == true ? " [#{key}]" : " [#{key}=#{state}]"
        }.join
      end

      # A name escapes only the backslash and the quote; it may span lines as written.
      def quote(text)
        "\"#{text.gsub('\\') { '\\\\' }.gsub('"') { '\\"' }}\""
      end

      # A value sits on one line, so line breaks are escaped too.
      def escape_value(text)
        text.gsub('\\') { '\\\\' }.gsub("\r") { '\\r' }.gsub("\n") { '\\n' }
      end
    end
  end
end
