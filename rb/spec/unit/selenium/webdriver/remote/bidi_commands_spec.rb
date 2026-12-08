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

            attr_accessor :connection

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
