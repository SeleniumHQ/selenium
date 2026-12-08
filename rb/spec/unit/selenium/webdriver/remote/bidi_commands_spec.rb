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

        describe '#alert_text' do
          let(:alert_endpoint) { URI('http://localhost/session/foo/alert/text') }

          before do
            allow(http).to receive(:request).with(:get, alert_endpoint, any_args).and_return('value' => 'cheese')
          end

          it 'raises without asking the remote end when it closes every alert' do
            %w[accept dismiss].each do |behavior|
              bridge.create_session(Capabilities.new(unhandled_prompt_behavior: behavior))

              expect { bridge.alert_text }.to raise_error do |error|
                expect(error).to be_an_instance_of(Error::WebDriverError)
                expect(error.message).to match(/#{behavior.inspect} closes every alert.*'ignore'/)
              end
            end
            expect(http).not_to have_received(:request)
          end

          it 'asks the remote end when alerts are left open' do
            bridge.create_session(Capabilities.new(unhandled_prompt_behavior: 'ignore'))

            expect(bridge.alert_text).to eq('cheese')
          end

          it 'asks the remote end when given a map of behaviors' do
            behavior = {'default' => 'accept', 'confirm' => 'ignore'}
            bridge.create_session(Capabilities.new(unhandled_prompt_behavior: behavior))

            expect(bridge.alert_text).to eq('cheese')
          end
        end
      end
    end # Remote
  end # WebDriver
end # Selenium
