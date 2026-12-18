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

module Selenium
  module WebDriver
    module Remote
      describe BiDiCommands do
        let(:http) { WebDriver::Remote::Http::Default.new.tap { |client| client.server_url = 'http://localhost' } }
        let(:socket) { instance_double(WebSocketConnection) }
        let(:bridge_class) do
          Class.new(Bridge) do
            include BiDiCommands

            attr_accessor :connection, :context_tree

            def create_session(capabilities)
              @session_id = 'foo'
              @capabilities = capabilities
            end
          end
        end
        let(:bridge) do
          bridge_class.new(http_client: http).tap do |bridge|
            bridge.create_session({})
            bridge.connection = socket
          end
        end
        let(:url_endpoint) { URI('http://localhost/session/foo/url') }

        before do
          allow(http).to receive(:request).and_return('value' => nil)
          allow(socket).to receive(:send_cmd)
        end

        describe 'navigation' do
          it 'uses the classic commands' do
            bridge.get('about:blank')
            bridge.go_back
            bridge.go_forward
            bridge.refresh

            expect(http).to have_received(:request).with(:post, url_endpoint, any_args)
            expect(socket).not_to have_received(:send_cmd)
          end
        end

        describe '#current_context' do
          let(:remote_end) { Struct.new(:replies, :commands).new({}, []) }

          def context_tree(windows)
            Struct.new(:windows) { def top_level(context) = windows.fetch(context) }.new(windows)
          end

          def window_proxy(context)
            {'type' => 'success', 'realm' => 'realm-1',
             'result' => {'type' => 'window', 'value' => {'context' => context}}}
          end

          def replies
            remote_end.replies
          end

          def sent(method)
            remote_end.commands.select { |command, _| command == method }.map(&:last)
          end

          before do
            allow(http).to receive(:request).and_return('value' => nil)
            allow(http).to receive(:request).with(:get, URI('http://localhost/session/foo/window'), any_args)
                                            .and_return('value' => 'win-1')
            allow(socket).to receive(:send_cmd) do |method:, params:|
              remote_end.commands << [method, params]
              {'result' => replies.fetch(method)}
            end
            bridge.context_tree = context_tree({'win-1' => 'win-1', 'frame-1' => 'win-1', 'win-2' => 'win-2'})
          end

          it 'starts in the current window' do
            expect(bridge.current_context).to eq('win-1')
            expect(bridge.current_window).to eq('win-1')
          end

          it 'follows a switch to another window' do
            bridge.switch_to_window('win-2')

            expect(bridge.current_context).to eq('win-2')
          end

          it 'follows a switch to a frame by index, resolved in the frame that holds it' do
            replies['script.callFunction'] = window_proxy('frame-1')

            bridge.switch_to_frame(0)

            expect(bridge.current_context).to eq('frame-1')
            expect(bridge.current_window).to eq('win-1')
            expect(sent('script.callFunction').first).to include(
              'functionDeclaration' => '(index) => window.frames[index]',
              'target' => {'context' => 'win-1', 'sandbox' => 'selenium'},
              'arguments' => [{'type' => 'number', 'value' => 0}]
            )
          end

          it 'follows a switch to a frame element' do
            replies['script.callFunction'] = window_proxy('frame-1')

            bridge.switch_to_frame(Element.new(bridge, 'el-1'))

            expect(bridge.current_context).to eq('frame-1')
            expect(sent('script.callFunction').first['arguments']).to eq([{'sharedId' => 'el-1'}])
          end

          it 'switches to a frame the browser cannot identify, but has no context for it until switched back' do
            replies['script.callFunction'] = {'type' => 'exception', 'realm' => 'realm-1',
                                              'exceptionDetails' => {'text' => 'frame is undefined', 'lineNumber' => 0,
                                                                     'columnNumber' => 0,
                                                                     'exception' => {'type' => 'error'},
                                                                     'stackTrace' => {'callFrames' => []}}}

            expect { bridge.switch_to_frame(0) }.to have_info(:script, /frame is undefined/)
            expect { bridge.current_context }.to raise_error(Error::UnsupportedOperationError, /frame/)
            expect(bridge.current_window).to eq('win-1')

            bridge.switch_to_frame(0)
            bridge.switch_to_parent_frame
            expect { bridge.current_context }.to raise_error(Error::UnsupportedOperationError)

            bridge.switch_to_parent_frame
            expect(bridge.current_context).to eq('win-1')
          end

          it 'returns to the window when switched to the default content' do
            replies['script.callFunction'] = window_proxy('frame-1')
            bridge.switch_to_frame(0)

            bridge.switch_to_default_content

            expect(bridge.current_context).to eq('win-1')
          end

          it 'follows a switch to the parent frame without asking the remote end, and stays in a window' do
            replies['script.callFunction'] = window_proxy('frame-1')
            bridge.switch_to_frame(0)
            replies['script.callFunction'] = window_proxy('frame-2')
            bridge.switch_to_frame(0)

            bridge.switch_to_parent_frame
            expect(bridge.current_context).to eq('frame-1')

            bridge.switch_to_parent_frame
            bridge.switch_to_parent_frame
            expect(bridge.current_context).to eq('win-1')
            expect(sent('browsingContext.getTree')).to be_empty
          end

          it 'returns to the window after a navigation from a frame' do
            replies['script.callFunction'] = window_proxy('frame-1')

            [[:get, 'about:blank'], :go_back, :go_forward, :refresh].each do |navigation|
              bridge.switch_to_frame(0)
              bridge.public_send(*navigation)

              expect(bridge.current_context).to eq('win-1')
            end
          end

          it 'asks the remote end for the window when browsing contexts are not tracked' do
            bridge.context_tree = Object.new.tap do |tree|
              def tree.top_level(_) = raise(Error::WebDriverError, 'Browsing contexts are not tracked')
            end

            expect(bridge.current_window).to eq('win-1')
          end
        end

        describe '#script_timeout' do
          def bridge_with(capabilities)
            bridge_class.new(http_client: http).tap { |bridge| bridge.create_session(capabilities) }
          end

          it 'reads the script timeout the session started with, in seconds' do
            expect(bridge_with(Capabilities.new(timeouts: {script: 5000})).script_timeout).to eq(5)
          end

          it 'lets scripts run indefinitely when the session script timeout is null or negative' do
            expect(bridge_with(Capabilities.new(timeouts: {script: nil})).script_timeout).to be_nil
            expect(bridge_with(Capabilities.new(timeouts: {script: -1})).script_timeout).to be_nil
          end

          it 'waits 30 seconds when the session reported no script timeout' do
            expect(bridge_with(Capabilities.new).script_timeout).to eq(30)
          end

          it 'follows the script timeout set during the session, without asking the remote end' do
            bridge = bridge_with(Capabilities.new(timeouts: {script: 5000}))

            bridge.timeouts = {'script' => 2500}
            bridge.timeouts = {'implicit' => 0}

            expect(bridge.script_timeout).to eq(2.5)
            expect(http).not_to have_received(:request).with(:get, URI('http://localhost/session/foo/timeouts'),
                                                             any_args)
          end
        end
      end
    end # Remote
  end # WebDriver
end # Selenium
