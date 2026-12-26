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

require_relative 'spec_helper'
require 'json'

module Selenium
  module WebDriver
    describe 'Accessibility snapshot' do
      def self.corpus_dir
        File.expand_path('../../../../../common/src/web/accessibility', __dir__)
      end

      # The atom records frames as leaves and the binding fills them in, so 014-iframe has its own tests.
      def self.pages
        JSON.parse(File.read(File.join(corpus_dir, 'index.json'), encoding: 'UTF-8')) - ['014-iframe']
      end

      # Safari's script.callFunction sends objects as maps instead of lists, so an element root, which
      # always goes through BiDi, cannot be read back; a page snapshot falls back to the Classic path.
      def self.safari_bidi(reason = 'Safari script.callFunction serializes objects as maps, not lists')
        {browser_family: :safari, bidi: true, reason: reason}
      end

      def engine
        return 'firefox' if GlobalTestEnv.browser == :firefox

        %i[safari safari_preview].include?(GlobalTestEnv.browser) ? 'webkit' : 'chromium'
      end

      # The engine-specific expectation when one is recorded, else the shared one.
      def expected(page, suffix, form = '')
        specific = File.join(self.class.corpus_dir, "#{page}.expected#{form}.#{engine}.#{suffix}")
        shared = File.join(self.class.corpus_dir, "#{page}.expected#{form}.#{suffix}")
        File.read(File.exist?(specific) ? specific : shared, encoding: 'UTF-8')
      end

      # The corpus JSON form: every field written, `element` as the element's id attribute.
      def serialize(node)
        out = {'role' => node.role, 'name' => node.name, 'description' => node.description}
        out['value'] = node.value unless node.value.nil?
        out['url'] = node.url unless node.url.nil?
        out['states'] = node.states.to_h { |k, v| [k.to_s, v == :mixed ? 'mixed' : v] }
        out['element'] = node.element.attribute('id') unless node.element.nil?
        out['children'] = node.children.map { |child| serialize(child) }
        out
      end

      def open_page(page) = driver.navigate.to(url_for("accessibility/#{page}.html"))

      def find_node(tree, role)
        tree.each_node.find { |node| node.role == role }
      end

      pages.each do |page|
        it "matches the corpus for #{page}" do
          open_page(page)
          tree = driver.accessibility_snapshot

          expect(serialize(tree)).to eq(JSON.parse(expected(page, 'json')))
          expect("#{tree.to_text}\n").to eq(expected(page, 'txt'))
        end

        it "matches the unpruned corpus for #{page}" do
          open_page(page)
          tree = driver.accessibility_snapshot(interesting_only: false)

          expect(serialize(tree)).to eq(JSON.parse(expected(page, 'json', '.full')))
          expect("#{tree.to_text}\n").to eq(expected(page, 'txt', '.full'))
        end
      end

      it 'carries a link\'s resolved url' do
        open_page('003-links-and-buttons')
        tree = driver.accessibility_snapshot
        link = find_node(tree, 'link')

        expect(link.url).to eq 'https://example.com/link'
        expect(link.element.attribute('href')).to eq link.url
        expect(find_node(tree, 'button').url).to be_nil
      end

      it 'unprunes a subtree too', pending_if: safari_bidi do
        open_page('010-generic-and-presentation')
        wrap = driver.find_element(id: 'wrap-1')
        pruned = wrap.accessibility_snapshot
        full = wrap.accessibility_snapshot(interesting_only: false)

        expect(pruned.children.map(&:role)).to eq %w[heading text]
        expect(full.children.map(&:role)).to eq %w[generic]
        expect(full.children[0].element.attribute('id')).to eq 'wrap-2'
      end

      it 'roots the page snapshot at the document' do
        open_page('001-headings-and-landmarks')
        tree = driver.accessibility_snapshot

        expect(tree).to be_a(AccessibilityNode)
        expect(tree.role).to eq 'document'
        expect(tree.element).to be_a(Element)
        expect(tree.element.tag_name.downcase).to eq 'html'
      end

      it 'gives usable element references' do
        open_page('003-links-and-buttons')
        button = find_node(driver.accessibility_snapshot, 'button')

        expect(button.element.tag_name.downcase).to match(/\A(button|input|a)\z/)
      end

      it 'always produces a node for a subtree root', pending_if: safari_bidi do
        open_page('005-lists')
        tree = driver.find_element(tag_name: 'body').accessibility_snapshot

        expect(tree.role).to eq 'generic'
        expect(tree.element.tag_name.downcase).to eq 'body'
        expect(find_node(tree, 'list')).not_to be_nil
      end

      it 'snapshots a node from an earlier snapshot', pending_if: safari_bidi do
        open_page('005-lists')
        list = find_node(driver.accessibility_snapshot, 'list')
        again = list.element.accessibility_snapshot

        expect(again.role).to eq 'list'
        expect(again.children.map(&:role)).to eq list.children.map(&:role)
      end

      it 'raises for a stale root', pending_if: safari_bidi do
        open_page('005-lists')
        body = driver.find_element(tag_name: 'body')
        open_page('001-headings-and-landmarks')

        expect { body.accessibility_snapshot }.to raise_error(Error::StaleElementReferenceError)
      end

      it 'raises for a detached root', pending_if: safari_bidi do
        open_page('005-lists')
        item = driver.find_element(tag_name: 'li')
        driver.execute_script('arguments[0].remove()', item)

        expect { item.accessibility_snapshot }.to raise_error(Error::StaleElementReferenceError)
      end

      it 'reads a page nested deeper than the HTML parser allows' do
        open_page('005-lists')
        driver.execute_script(<<~JS)
          let parent = document.body;
          for (let i = 0; i < 800; i++) {
            parent = parent.appendChild(document.createElement('div'));
          }
        JS

        tree = driver.accessibility_snapshot(interesting_only: false)

        expect(tree.each_node.count { |node| node.role == 'generic' }).to be >= 800
      end

      it 'is a copy' do
        open_page('005-lists')
        first = driver.accessibility_snapshot
        driver.execute_script("document.querySelector('li').textContent = 'changed'")
        second = driver.accessibility_snapshot

        expect(first.to_text).not_to eq second.to_text
        expect(second.to_text).to include('changed')
      end

      def iframe_nodes(tree)
        tree.each_node.select { |node| node.role == 'iframe' }
      end

      context 'with frames' do
        before { open_page('014-iframe') }

        after { driver.switch_to.default_content }

        it 'stitches frames in' do
          tree = driver.accessibility_snapshot
          frames = iframe_nodes(tree)

          expect(frames.map(&:name)).to eq ['Embedded content', '']
          frames.each do |frame|
            expect(frame.children.map(&:role)).to eq %w[document]
            expect(frame.children[0].element).to be_a(Element)
          end
          expect(tree.to_text.scan('- document').size).to eq 3

          driver.switch_to.frame(frames[0].element)
          expect(frames[0].children[0].element.tag_name.downcase).to eq 'html'
        end

        it 'carries the document under an iframe element root', pending_if: safari_bidi do
          tree = driver.find_element(id: 'frame').accessibility_snapshot

          expect(tree.role).to eq 'iframe'
          expect(tree.name).to eq 'Embedded content'
          expect(tree.children.map(&:role)).to eq %w[document]
        end

        it 'snapshots a subtree inside a frame', pending_if: safari_bidi do
          driver.switch_to.frame('frame')
          tree = driver.find_element(tag_name: 'body').accessibility_snapshot

          expect(tree.role).to eq 'generic'
          expect(tree.name).to eq ''
          expect(tree.element.tag_name.downcase).to eq 'body'
        end

        it 'roots the page snapshot at the frame the driver switched to' do
          driver.switch_to.frame('frame')
          tree = driver.accessibility_snapshot

          expect(tree.role).to eq 'document'
          expect(tree.element.tag_name.downcase).to eq 'html'
          expect(driver.execute_script('return window !== window.top')).to be true
          expect(tree.name).not_to eq 'Frames'
        end

        it 'leaves the current browsing context unchanged' do
          driver.accessibility_snapshot

          expect(driver.execute_script('return window === window.top')).to be true
          expect(driver.find_element(id: 'before').text).to eq 'Before the frame'
        end

        it 'raises no deprecation', pending_if: safari_bidi do
          frame = driver.find_element(id: 'frame')

          expect {
            driver.accessibility_snapshot
            frame.accessibility_snapshot
          }.to have_deprecated([])
        end

        it 'snapshots the page without switching frames',
           pending_if: safari_bidi('Safari cannot serialize a window, so the page snapshot takes the Classic path'),
           skip_unless: {bidi: true, reason: 'the Classic path switches frames'} do
          bridge = driver.send(:bridge)
          allow(bridge).to receive(:switch_to_frame).and_call_original

          driver.accessibility_snapshot

          expect(bridge).not_to have_received(:switch_to_frame)
        end

        it 'snapshots the page from inside a frame over BiDi alone',
           pending_if: safari_bidi('Safari cannot serialize a window, so the page snapshot takes the Classic path'),
           skip_unless: {bidi: true, reason: 'the Classic path runs the atom through execute_script'} do
          bridge = driver.send(:bridge)
          scripts = []
          allow(bridge).to receive(:execute_script).and_wrap_original do |original, script, *args|
            scripts << script
            original.call(script, *args)
          end
          driver.switch_to.frame('frame')
          scripts.clear

          tree = driver.accessibility_snapshot

          expect(tree.role).to eq 'document'
          expect(scripts).to eq ['return window']
        end

        it 'snapshots a root in a frame the driver has not switched into',
           pending_if: safari_bidi,
           skip_unless: {bidi: true, reason: 'Classic resolves a root in the current browsing context only'} do
          driver.switch_to.frame('frame')
          # The frame is about:blank, so give its body something only the frame's document can answer with.
          driver.execute_script("document.body.innerHTML = '<button>Inside</button>'")
          body = driver.find_element(tag_name: 'body')
          driver.switch_to.default_content

          tree = body.accessibility_snapshot

          expect(tree.role).to eq 'generic'
          expect(tree.children.map(&:role)).to eq %w[button]
          expect(driver.execute_script('return window === window.top')).to be true
        end

        it 'raises for a root in a frame that is not current',
           skip_unless: {bidi: false, reason: 'BiDi resolves a root in any frame of the window'} do
          driver.switch_to.frame('frame')
          body = driver.find_element(tag_name: 'body')
          driver.switch_to.default_content

          expect { body.accessibility_snapshot }.to raise_error(Error::WebDriverError)
        end
      end
    end
  end
end
