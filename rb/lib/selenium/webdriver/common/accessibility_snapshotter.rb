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
    #
    # Takes accessibility snapshots by running the snapshot atom in the page: over BiDi in a sandbox
    # realm when the session has a socket, else through Execute Script.
    #
    # @api private
    #
    class AccessibilitySnapshotter
      include Atoms

      STALE_MESSAGE = 'the snapshot root is no longer attached to a document'

      # The sandbox realm the atom runs in over BiDi: page scripts cannot reach its prototypes.
      SANDBOX = 'selenium'

      UNEXPECTED_RESULT = 'accessibility snapshot: the script returned an unexpected result'

      # Each tree level costs two nesting levels (node and children); above twice the HTML parser's 512.
      MAX_JSON_NESTING = 1100

      def initialize(bridge)
        @bridge = bridge
      end

      #
      # Snapshots the document the driver is in, or the subtree under +root+.
      #
      # Each frame node gets the snapshot of its document as its only child, taken by switching into
      # the frame and back; a frame that cannot be reached is left childless.
      #
      # @param [Element, nil] root
      # @param [Boolean] interesting_only
      # @return [AccessibilityNode]
      #

      def classic(root, interesting_only:)
        result = @bridge.execute_script(script, *classic_arguments(root, interesting_only))
        raise Error::StaleElementReferenceError, STALE_MESSAGE if !result.is_a?(Hash) || result.key?('error')

        unless result['json'].is_a?(String) && result['elements'].is_a?(Array)
          raise Error::WebDriverError, UNEXPECTED_RESULT
        end

        data = JSON.parse(result['json'], max_nesting: MAX_JSON_NESTING)
        iframes = frame_elements(data, result['elements'])
        AccessibilityNode.from_wire(data, result['elements']) do |index|
          frame_children(iframes[index], interesting_only)
        end
      end

      #
      # Snapshots the document of the driver's current browsing context over BiDi.
      #
      # Each frame node gets the snapshot of its document as its only child, taken in the frame's own
      # browsing context without switching to it; a frame that cannot be reached is left childless.
      #
      # An element root may live in any browsing context of the window, not only the current one: each
      # context is asked in turn until one accepts the element's shared id.
      #
      # @param [Element, nil] root
      # @param [Boolean] interesting_only
      # @yieldreturn [AccessibilityNode] the Classic snapshot, used when BiDi cannot name the context
      # @return [AccessibilityNode]
      #

      def bidi(root, interesting_only:)
        return element_root(root, interesting_only) if root

        context = current_context
        return yield unless context

        node = snapshot_context(context, nil, interesting_only)
        raise Error::WebDriverError, 'accessibility snapshot: the script returned nothing' unless node

        node
      end

      private

      # The snapshot of +root+ from whichever context of the window owns it.
      def element_root(root, interesting_only)
        root_id = root.ref.last
        contexts(@bridge.window_handle).each do |context|
          node = snapshot_context(context, root_id, interesting_only)
          return node if node
        rescue Error::NoSuchNodeError, Error::NoSuchFrameError
          # Chrome refuses a shared id from another document (Firefox answers null, handled above),
          # and a frame can be destroyed after get_tree listed it.
          next
        end
        raise Error::StaleElementReferenceError, STALE_MESSAGE
      end

      # +top+ first, then its descendants depth-first.
      def contexts(top)
        tree = @bridge.bidi_browsing_context.get_tree(root: top)
        tree.contexts.flat_map { |info| descendants(info) }
      end

      def descendants(info)
        children = info.children
        nested = children.nil? || BiDi::Serialization::UNSET.equal?(children) ? [] : children.flat_map { |c| descendants(c) }
        [info.context, *nested]
      end

      # Classic serializes a window as a reference whose id is the browsing context id BiDi uses; nil when
      # the remote end answers in another shape or, like Safari, cannot serialize a window at all.
      def current_context
        reference = @bridge.execute_script('return window')
        return unless reference.is_a?(Hash) && reference.size == 1

        context = reference.values.first
        context if context.is_a?(String) && !context.empty?
      rescue Error::JavascriptError
        nil
      end

      # The snapshot of +context+, or nil when another document owns the root.
      def snapshot_context(context, root_id, interesting_only)
        value = call_atom(context, root_id, interesting_only)
        return if value.is_a?(BiDi::Protocol::Script::NullValue)

        fields = object_fields(value)
        raise Error::StaleElementReferenceError, STALE_MESSAGE if fields.key?('error')

        json = fields['json']
        raise Error::WebDriverError, UNEXPECTED_RESULT unless json.is_a?(BiDi::Protocol::Script::StringValue)

        elements = array_items(fields['elements']).map { |node| element_for(node) }
        windows = array_items(fields['windows']).map { |window| context_of(window) }
        AccessibilityNode.from_wire(JSON.parse(json.value, max_nesting: MAX_JSON_NESTING), elements) do |index|
          frame_documents(windows[index], interesting_only)
        end
      end

      def call_atom(context, root_id, interesting_only)
        script = @bridge.bidi_script
        result = script.call_function(
          function_declaration: "(interestingOnly, root) => (#{atom})(root, {interestingOnly})",
          await_promise: false,
          target: script.context_target(context: context, sandbox: SANDBOX),
          arguments: atom_arguments(script, root_id, interesting_only),
          result_ownership: :none,
          serialization_options: script.serialization_options(max_dom_depth: 0)
        )
        return result.result if result.is_a?(BiDi::Protocol::Script::EvaluationResultSuccess)

        text = result.exception_details.text if result.is_a?(BiDi::Protocol::Script::EvaluationResultException)
        raise Error::WebDriverError, "accessibility snapshot failed in the page: #{text}"
      end

      # The flag goes first, so a whole-document call sends no placeholder for the root.
      def atom_arguments(script, root_id, interesting_only)
        flag = script.boolean_value(value: interesting_only ? true : false)
        root_id ? [flag, script.shared_reference(shared_id: root_id)] : [flag]
      end

      # The document of a frame as the frame node's one child, or no children when it cannot be reached.
      def frame_documents(context, interesting_only)
        return log_unreachable('the frame has no browsing context') unless context

        document = snapshot_context(context, nil, interesting_only)
        return [document] if document

        log_unreachable('the frame returned nothing', context)
      rescue Error::NoSuchFrameError, Error::NoSuchNodeError => e
        # Gone between the parent's snapshot and this call, or mid-navigation.
        log_unreachable(e.message, context)
      end

      def object_fields(value)
        raise Error::WebDriverError, UNEXPECTED_RESULT unless value.is_a?(BiDi::Protocol::Script::ObjectRemoteValue)

        entries = value.value
        BiDi::Serialization::UNSET.equal?(entries) ? {} : entries.to_h
      end

      def array_items(value)
        raise Error::WebDriverError, UNEXPECTED_RESULT unless value.is_a?(BiDi::Protocol::Script::ArrayRemoteValue)

        items = value.value
        BiDi::Serialization::UNSET.equal?(items) ? [] : items
      end

      def element_for(node)
        shared_id = node.shared_id if node.is_a?(BiDi::Protocol::Script::NodeRemoteValue)
        raise Error::WebDriverError, UNEXPECTED_RESULT unless shared_id.is_a?(String)

        Remote::Bridge.element_class.new(@bridge, shared_id)
      end

      # A frame without a reachable browsing context serializes as something other than a window.
      def context_of(window)
        window.value.context if window.is_a?(BiDi::Protocol::Script::WindowProxyRemoteValue)
      end

      # The flag always goes first, so a nil flag cannot shift the root into its place.
      def classic_arguments(root, interesting_only)
        flag = interesting_only ? true : false
        root ? [flag, root] : [flag]
      end

      # Maps each frame index to the iframe element that holds it.
      def frame_elements(data, elements, found = {})
        found[data['frame']] = elements.fetch(data['element']) if data.key?('frame') && data.key?('element')
        data.fetch('children', []).each { |child| frame_elements(child, elements, found) }
        found
      end

      def frame_children(iframe, interesting_only)
        return log_unreachable('no iframe element holds the frame') unless iframe

        begin
          @bridge.switch_to_frame(iframe)
        rescue Error::NoSuchFrameError, Error::NoSuchElementError, Error::StaleElementReferenceError => e
          return log_unreachable(e.message)
        end

        begin
          [classic(nil, interesting_only: interesting_only)]
        rescue Error::StaleElementReferenceError, Error::NoSuchFrameError => e
          log_unreachable(e.message)
        ensure
          @bridge.switch_to_parent_frame
        end
      end

      # Logs why a frame is left childless and returns its (empty) children.
      def log_unreachable(reason, context = nil)
        frame = context ? "frame #{context}" : 'frame'
        WebDriver.logger.debug("accessibility snapshot: #{frame} not reachable: #{reason}", id: :accessibility_snapshot)
        []
      end

      # The atom returns the windows it found as live objects; only their count crosses the wire here.
      def script
        @script ||= "var r = (#{atom})(arguments[1], {interestingOnly: arguments[0]}); " \
                    'if (r && r.windows) { r.windows = r.windows.length; } ' \
                    'return r;'
      end

      def atom
        @atom ||= read_atom(:accessibilitySnapshot)
      end
    end
  end
end
