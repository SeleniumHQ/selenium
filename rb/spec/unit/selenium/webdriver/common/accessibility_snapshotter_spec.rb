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

require File.expand_path('../spec_helper', __dir__)
require File.expand_path('../../../../../lib/selenium/webdriver/bidi/protocol', __dir__)
require 'json'

module Selenium
  module WebDriver
    describe AccessibilitySnapshotter do
      let(:bridge) { instance_double(Remote::Bridge) }
      let(:iframe) { instance_double(Element) }
      let(:top) do
        nodes = [{'role' => 'iframe', 'name' => '', 'element' => 0, 'frame' => 0, 'states' => {}}]
        {'json' => JSON.generate('role' => 'document', 'name' => 'Top', 'states' => {}, 'children' => nodes),
         'elements' => [iframe], 'windows' => 1}
      end

      before do
        allow(bridge).to receive(:switch_to_frame)
        allow(bridge).to receive(:switch_to_parent_frame)
      end

      def snapshotter
        described_class.new(bridge)
      end

      it 'returns to the parent frame when the frame snapshot fails' do
        # and_return(...).and_raise(...) would replace the first answer, so the two calls are sequenced.
        allow(bridge).to receive(:execute_script)
          .and_invoke(->(*) { top }, ->(*) { raise Error::JavascriptError, 'boom' })

        expect { described_class.new(bridge).classic(nil, interesting_only: true) }
          .to raise_error(Error::JavascriptError)
        expect(bridge).to have_received(:switch_to_parent_frame).once
      end

      it 'raises a WebDriverError when the script result has no json' do
        allow(bridge).to receive(:execute_script).and_return('elements' => [], 'windows' => 1)

        expect { described_class.new(bridge).classic(nil, interesting_only: true) }
          .to raise_error(Error::WebDriverError, /unexpected result/)
      end

      # The JSON of a tree +levels+ nodes deep, each with one child.
      def nested_json(levels)
        leaf = {'role' => 'text', 'name' => 'x', 'states' => {}, 'children' => []}
        wire = (levels - 1).times.reduce(leaf) do |inner, _|
          {'role' => 'generic', 'name' => '', 'states' => {}, 'children' => [inner]}
        end
        JSON.generate(wire, max_nesting: false)
      end

      describe '#classic' do
        let(:root) { instance_double(Element) }

        def leaf_result
          {'json' => JSON.generate('role' => 'document', 'name' => '', 'states' => {}, 'children' => []),
           'elements' => [], 'windows' => 0}
        end

        it 'reads a tree deeper than the HTML parser can nest' do
          allow(bridge).to receive(:execute_script)
            .and_return('json' => nested_json(800), 'elements' => [], 'windows' => 0)

          expect(snapshotter.classic(nil, interesting_only: false).each_node.count).to eq 800
        end

        {
          [true, false] => [true],
          [false, true] => [false, :root],
          [nil, true] => [false, :root]
        }.each do |(flag, with_root), sent|
          it "sends #{sent.inspect} for interesting_only #{flag.inspect}#{' with a root' if with_root}" do
            allow(bridge).to receive(:execute_script).and_return(leaf_result)

            snapshotter.classic(with_root ? root : nil, interesting_only: flag)

            expected = sent.map { |arg| arg == :root ? root : arg }
            expect(bridge).to have_received(:execute_script).with(String, *expected)
          end
        end

        it 'raises a WebDriverError when the script result has no elements' do
          json = JSON.generate('role' => 'button', 'name' => 'B', 'element' => 0, 'states' => {}, 'children' => [])
          allow(bridge).to receive(:execute_script).and_return('json' => json, 'windows' => 0)

          expect { snapshotter.classic(nil, interesting_only: true) }
            .to raise_error(Error::WebDriverError, /unexpected result/)
        end

        it 'raises a StaleElementReferenceError when the script returns nothing' do
          allow(bridge).to receive(:execute_script).and_return(nil)

          expect { snapshotter.classic(root, interesting_only: true) }.to raise_error(Error::StaleElementReferenceError)
        end

        it 'raises a StaleElementReferenceError when the script reports an error' do
          allow(bridge).to receive(:execute_script).and_return('error' => 'detached')

          expect { snapshotter.classic(root, interesting_only: true) }.to raise_error(Error::StaleElementReferenceError)
        end

        [Error::NoSuchFrameError, Error::NoSuchElementError, Error::StaleElementReferenceError].each do |error|
          it "leaves the frame childless without switching back when switching in raises #{error.name}" do
            allow(bridge).to receive(:execute_script).and_return(top)
            allow(bridge).to receive(:switch_to_frame).and_raise(error)

            tree = snapshotter.classic(nil, interesting_only: true)

            expect(tree.children.first.to_h).to include(role: 'iframe', children: [])
            expect(bridge).not_to have_received(:switch_to_parent_frame)
          end
        end

        it 'leaves the frame childless and switches back once when the frame document goes stale' do
          allow(bridge).to receive(:execute_script).and_return(top, nil)

          tree = snapshotter.classic(nil, interesting_only: true)

          expect(tree.children.first.to_h).to include(role: 'iframe', children: [])
          expect(bridge).to have_received(:switch_to_parent_frame).once
        end
      end

      describe '#bidi' do
        let(:connection) { instance_double(WebSocketConnection, send_cmd: {}) }
        let(:script) { BiDi::Protocol::Script.new(connection) }
        let(:browsing_context) { BiDi::Protocol::BrowsingContext.new(connection) }

        before do
          allow(bridge).to receive_messages(bidi_script: script, bidi_browsing_context: browsing_context,
                                            window_handle: 'top', execute_script: {'context' => 'top'})
          tree = {'contexts' => [context_info('top', [context_info('child')])]}
          allow(browsing_context).to receive(:get_tree)
            .and_return(BiDi::Protocol::BrowsingContext::GetTreeResult.from_json(tree))
        end

        def root
          Element.new(bridge, 'root-id')
        end

        def context_info(id, children = nil)
          {'context' => id, 'children' => children, 'clientWindow' => 'w', 'originalOpener' => nil,
           'url' => 'about:blank', 'userContext' => 'default'}
        end

        def evaluation(result)
          BiDi::Protocol::Script::EvaluationResult.from_json('type' => 'success', 'realm' => 'r', 'result' => result)
        end

        def snapshot_value(name)
          json_value(JSON.generate('role' => 'document', 'name' => name, 'states' => {}, 'children' => []))
        end

        def json_value(json)
          evaluation('type' => 'object', 'value' => [['json', {'type' => 'string', 'value' => json}],
                                                     ['elements', {'type' => 'array', 'value' => []}],
                                                     ['windows', {'type' => 'array', 'value' => []}]])
        end

        def null_value
          evaluation('type' => 'null')
        end

        def error_value
          evaluation('type' => 'object', 'value' => [['error', {'type' => 'string', 'value' => 'detached'}]])
        end

        def answers(*replies)
          allow(script).to receive(:call_function).and_invoke(*replies.map { |reply| ->(**) { reply.call } })
        end

        [nil, {'a' => 'x', 'b' => 'y'}, {'a' => ''}, {'a' => 1}].each do |reference|
          it "falls back to the Classic path when the window reference is #{reference.inspect}" do
            allow(bridge).to receive(:execute_script).with('return window').and_return(reference)

            expect(snapshotter.bidi(nil, interesting_only: true) { :classic }).to eq :classic
          end
        end

        it 'falls back to the Classic path when the window cannot be serialized' do
          error = Error::JavascriptError.new('cannot serialize cyclic structures.')
          allow(bridge).to receive(:execute_script).with('return window').and_raise(error)

          expect(snapshotter.bidi(nil, interesting_only: true) { :classic }).to eq :classic
        end

        it 'falls back to the Classic path for an element root too' do
          error = Error::JavascriptError.new('cannot serialize cyclic structures.')
          allow(bridge).to receive(:execute_script).with('return window').and_raise(error)

          expect(snapshotter.bidi(root, interesting_only: true) { :classic }).to eq :classic
        end

        it 'asks the current context for an element root before the others' do
          allow(bridge).to receive(:execute_script).with('return window').and_return('frame' => 'child')
          answers(-> { snapshot_value('Inner') })

          expect(snapshotter.bidi(root, interesting_only: true).name).to eq 'Inner'
          expect(script).to have_received(:call_function)
            .with(hash_including(target: script.context_target(context: 'child', sandbox: 'selenium'))).once
          expect(browsing_context).not_to have_received(:get_tree)
        end

        it 'asks each other context once when the current one does not own the root' do
          allow(bridge).to receive(:execute_script).with('return window').and_return('frame' => 'child')
          targets = []
          allow(script).to receive(:call_function) do |target:, **|
            targets << target.context
            targets.size == 1 ? null_value : snapshot_value('Top')
          end

          expect(snapshotter.bidi(root, interesting_only: true).name).to eq 'Top'
          expect(targets).to eq %w[child top]
        end

        it 'raises a WebDriverError when the tree is nested too deeply to parse' do
          answers(-> { snapshot_value('Inner') })
          allow(JSON).to receive(:parse).and_raise(SystemStackError)

          expect { snapshotter.bidi(nil, interesting_only: true) { :classic } }
            .to raise_error(Error::WebDriverError, /nested too deeply/)
        end

        it 'raises a WebDriverError when the result is neither a success nor an exception' do
          allow(script).to receive(:call_function).and_return(nil)

          expect { snapshotter.bidi(nil, interesting_only: true) { :classic } }
            .to raise_error(Error::WebDriverError, /unexpected result/)
        end

        it 'reads a tree deeper than the HTML parser can nest' do
          answers(-> { json_value(nested_json(800)) })

          expect(snapshotter.bidi(root, interesting_only: false).each_node.count).to eq 800
        end

        it 'tries the next context when one refuses the shared id' do
          answers(-> { raise Error::NoSuchNodeError }, -> { snapshot_value('Inner') })

          expect(snapshotter.bidi(root, interesting_only: true).name).to eq 'Inner'
        end

        it 'tries the next context when one answers null' do
          answers(-> { null_value }, -> { snapshot_value('Inner') })

          expect(snapshotter.bidi(root, interesting_only: true).name).to eq 'Inner'
        end

        it 'tries the next context when one is destroyed mid-search' do
          answers(-> { raise Error::NoSuchFrameError }, -> { snapshot_value('Inner') })

          expect(snapshotter.bidi(root, interesting_only: true).name).to eq 'Inner'
        end

        it 'raises a StaleElementReferenceError when no context owns the root' do
          answers(-> { raise Error::NoSuchNodeError }, -> { null_value })

          expect { snapshotter.bidi(root, interesting_only: true) }.to raise_error(Error::StaleElementReferenceError)
        end

        it 'raises a StaleElementReferenceError at once when the owning context reports an error' do
          answers(-> { error_value }, -> { snapshot_value('Inner') })

          expect { snapshotter.bidi(root, interesting_only: true) }.to raise_error(Error::StaleElementReferenceError)
          expect(script).to have_received(:call_function).once
        end

        it 'sends false for a nil interesting_only' do
          answers(-> { snapshot_value('Inner') })

          snapshotter.bidi(root, interesting_only: nil)

          expect(script).to have_received(:call_function)
            .with(hash_including(arguments: [script.boolean_value(value: false),
                                             script.shared_reference(shared_id: 'root-id')]))
        end

        it 'raises a WebDriverError when the page snapshot returns null' do
          answers(-> { null_value })

          expect { snapshotter.bidi(nil, interesting_only: true) { :classic } }
            .to raise_error(Error::WebDriverError, 'accessibility snapshot: the script returned nothing')
        end

        it 'raises a WebDriverError when the page snapshot throws' do
          exception = BiDi::Protocol::Script::EvaluationResult.from_json(
            'type' => 'exception', 'realm' => 'r',
            'exceptionDetails' => {'columnNumber' => 0, 'lineNumber' => 0, 'text' => 'TypeError: boom',
                                   'exception' => {'type' => 'error'}, 'stackTrace' => {'callFrames' => []}}
          )
          answers(-> { exception })

          expect { snapshotter.bidi(nil, interesting_only: true) { :classic } }
            .to raise_error(Error::WebDriverError, /\Aaccessibility snapshot failed in the page:/)
        end
      end
    end
  end
end
