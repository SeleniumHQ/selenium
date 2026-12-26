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
require 'json'

module Selenium
  module WebDriver
    describe AccessibilityNode do
      let(:leaf) { described_class.new(role: 'text', name: 'hi') }

      it 'defaults the optional fields' do
        expect(leaf.to_h).to eq(role: 'text', name: 'hi', description: '', value: nil, url: nil,
                                states: {}, element: nil, children: [])
      end

      it 'is not Enumerable' do
        expect(leaf).not_to be_a(Enumerable)
      end

      it 'is immutable, without freezing what the caller passed' do
        states = {checked: true}
        children = [leaf]
        node = described_class.new(role: 'checkbox', name: 'x', states: states, children: children)

        expect { node.states[:checked] = false }.to raise_error(FrozenError)
        expect { node.children << leaf }.to raise_error(FrozenError)
        expect(states).not_to be_frozen
        expect(children).not_to be_frozen
      end

      it 'answers predicates true only for an exact true' do
        mixed = described_class.new(role: 'checkbox', name: 'x', states: {checked: :mixed, disabled: true})

        expect(mixed.checked?).to be false
        expect(mixed.disabled?).to be true
        expect(mixed.pressed?).to be false
        expect([mixed.expanded?, mixed.selected?, mixed.focused?]).to all(be false)
      end

      it 'reads the heading level' do
        expect(described_class.new(role: 'heading', name: 'T', states: {level: 2}).level).to eq 2
        expect(leaf.level).to be_nil
      end

      it 'walks self then descendants depth-first' do
        a1 = described_class.new(role: 'text', name: 'a1')
        a = described_class.new(role: 'list', name: 'a', children: [a1])
        b = described_class.new(role: 'list', name: 'b')
        root = described_class.new(role: 'document', name: 'root', children: [a, b])

        expect(root.each_node).to be_an(Enumerator)
        expect(root.each_node.map(&:name)).to eq %w[root a a1 b]
        seen = []
        expect(root.each_node { |n| seen << n.name }).to equal(root)
        expect(seen).to eq %w[root a a1 b]
      end

      describe '#inspect' do
        let(:tree) do
          button = described_class.new(role: 'button', name: 'Submit', children: [leaf])
          described_class.new(role: 'document', name: 'Page', children: [button, leaf])
        end

        it 'describes the node alone, not its tree' do
          expected = '#<Selenium::WebDriver::AccessibilityNode role="document" name="Page" children=2>'

          expect(tree.inspect).to eq expected
          expect(tree.to_s).to eq expected
          expect(tree.pretty_inspect).to eq "#{expected}\n"
        end
      end

      # A Fiber has the smallest stack, so recursion over the tree would overflow it.
      it 'handles a deep tree without exhausting the stack' do
        wire = 4999.times.reduce({'role' => 'text', 'name' => 'x'}) do |inner, _|
          {'role' => 'generic', 'name' => '', 'children' => [inner]}
        end

        nodes, lines = Fiber.new {
          tree = described_class.from_wire(wire, []) { [] }
          [tree.each_node.count, tree.to_text.lines.size, tree.inspect]
        }.resume

        expect(nodes).to eq 5000
        expect(lines).to eq 5000
      end

      def self.corpus_dir
        File.expand_path('../../../../../../common/src/web/accessibility', __dir__)
      end

      def self.corpus_pages
        JSON.parse(File.read(File.join(corpus_dir, 'index.json'), encoding: 'UTF-8'))
      end

      # Every recorded form of +page+, e.g. '' or '.full.webkit', so a new engine-specific file is tested too.
      def self.corpus_forms(page)
        prefix = "#{page}.expected"
        paths = Dir.glob(File.join(corpus_dir, "#{prefix}*.json"))
        paths.map { |path| File.basename(path, '.json').delete_prefix(prefix) }.sort
      end

      def corpus(file)
        File.read(File.join(self.class.corpus_dir, file), encoding: 'UTF-8')
      end

      # Corpus JSON as nodes. `element` there is a recorded id string; the text form never renders it.
      def node_from_json(data)
        states = data['states'].to_h { |k, v| [k.to_sym, v == 'mixed' ? :mixed : v] }
        described_class.new(role: data['role'], name: data['name'], description: data['description'],
                            value: data['value'], url: data['url'], states: states, element: data['element'],
                            children: data['children'].map { |child| node_from_json(child) })
      end

      describe '.from_wire' do
        let(:button_el) { instance_double(Element) }
        let(:frame_el) { instance_double(Element) }
        let(:frame_doc) { described_class.new(role: 'document', name: 'Inner') }
        let(:wire) do
          {'role' => 'document', 'name' => 'Page', 'states' => {}, 'children' => [
            {'role' => 'checkbox', 'name' => 'All', 'description' => 'd', 'element' => 0,
             'states' => {'checked' => 'mixed', 'future' => 3}, 'children' => []},
            {'role' => 'textbox', 'name' => 'Q', 'value' => 'v', 'states' => {}, 'children' => []},
            {'role' => 'link', 'name' => 'L', 'url' => 'https://example.com/', 'states' => {}, 'children' => []},
            {'role' => 'iframe', 'name' => 'F', 'element' => 1, 'frame' => 0, 'states' => {}}
          ]}
        end

        it 'builds the tree, resolving element indexes and asking the block for frame children' do
          asked = []
          tree = described_class.from_wire(wire, [button_el, frame_el]) { |index| asked << index and [frame_doc] }
          checkbox, textbox, link, iframe = tree.children

          expect(tree.element).to be_nil
          expect(tree.description).to eq ''
          expect(checkbox.element).to equal(button_el)
          expect(checkbox.states).to eq(checked: :mixed, future: 3)
          expect(checkbox.states).to be_frozen
          expect(textbox.value).to eq 'v'
          expect(link.url).to eq 'https://example.com/'
          expect(iframe.element).to equal(frame_el)
          expect(iframe.children).to eq [frame_doc]
          expect(asked).to eq [0]
        end

        it 'asks for the frames in document order' do
          frame = ->(index) { {'role' => 'iframe', 'name' => '', 'frame' => index, 'states' => {}} }
          nested = {'role' => 'group', 'name' => 'g', 'states' => {}, 'children' => [frame.call(1)]}
          page = {'role' => 'document', 'name' => '', 'states' => {},
                  'children' => [frame.call(0), nested, frame.call(2)]}
          asked = []

          tree = described_class.from_wire(page, []) { |index| asked << index and [frame_doc.with(name: index.to_s)] }

          expect(asked).to eq [0, 1, 2]
          expect(tree.each_node.select { |node| node.role == 'document' }.map(&:name)).to eq ['', '0', '1', '2']
        end

        it 'raises for an element index the payload does not carry' do
          expect { described_class.from_wire(wire, [button_el]) { [] } }.to raise_error(IndexError)
        end

        it 'does not modify the wire data' do
          described_class.from_wire(wire, [button_el, frame_el]) { [] }

          expect(wire['children'][0]['states']).to eq('checked' => 'mixed', 'future' => 3)
        end
      end

      describe '#to_text' do
        # A corpus the sandbox cannot see must fail, not leave the loop below with nothing to run.
        it 'finds the shared corpus' do
          pages = self.class.corpus_pages
          expect(pages).not_to be_empty
          recorded = pages.map { |page| File.exist?(File.join(self.class.corpus_dir, "#{page}.expected.json")) }
          expect(recorded).to all(be true)
        end

        corpus_pages.each do |page|
          corpus_forms(page).each do |form|
            it "renders #{page}#{form} as its recorded text" do
              tree = node_from_json(JSON.parse(corpus("#{page}.expected#{form}.json")))

              expect("#{tree.to_text}\n").to eq corpus("#{page}.expected#{form}.txt")
            end
          end
        end

        it 'writes the line grammar with its escapes' do
          node = described_class.new(
            role: 'textbox', name: 'Say "hi" \\ bye', value: "line one\r\nline two\\",
            states: {focused: true, disabled: true, level: 2, selected: false, pressed: :mixed}
          )

          expect(node.to_text).to eq(
            '- textbox "Say \\"hi\\" \\\\ bye" [pressed=mixed] [level=2] [disabled] [focused]: ' \
            'line one\\r\\nline two\\\\'
          )
        end

        it 'leaves out an empty name, an empty value, the description and the url' do
          node = described_class.new(role: 'link', name: '', description: 'd', value: '', url: 'https://example.com')

          expect(node.to_text).to eq '- link'
        end

        it 'writes a text leaf as its content only' do
          node = described_class.new(role: 'text', name: 'a "b"', states: {focused: true})

          expect(node.to_text).to eq '- text: a "b"'
        end

        it 'ignores a state key it does not know' do
          node = described_class.new(role: 'button', name: 'B', states: {future: 'x', disabled: true})

          expect(node.states[:future]).to eq 'x'
          expect(node.to_text).to eq '- button "B" [disabled]'
        end

        it 'indents children by two spaces' do
          child = described_class.new(role: 'text', name: 'c')

          expect(described_class.new(role: 'list', name: '', children: [child]).to_text).to eq "- list\n  - text: c"
        end

        it 'is not what to_s answers' do
          expect(leaf.to_s).not_to eq leaf.to_text
        end
      end
    end
  end
end
