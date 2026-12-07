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
      describe BiDiConnection do
        let(:http) { WebDriver::Remote::Http::Default.new.tap { |client| client.server_url = 'http://localhost' } }
        let(:bridge) { Bridge.new(http_client: http) }

        def stub_new_session(web_socket_url)
          capabilities = {'browserName' => 'safari', 'webSocketUrl' => web_socket_url}.compact
          allow(http).to receive(:request)
            .and_return('value' => {'sessionId' => 'foo', 'capabilities' => capabilities})
        end

        def store_error
          expect { bridge.listener_errors.add(error) }.to have_error(:listener_error)
        end

        describe '#create_session' do
          let(:bidi_request) { {'alwaysMatch' => {'webSocketUrl' => true}} }

          it 'raises a clear error when webSocketUrl is returned as a boolean' do
            stub_new_session(true)

            expect { bridge.create_session(bidi_request) }
              .to raise_error(Error::SessionNotCreatedError, /did not return a valid webSocketUrl/)
          end

          it 'raises a clear error when webSocketUrl is not a ws(s) url' do
            stub_new_session('http://localhost:1234/session/foo')

            expect { bridge.create_session(bidi_request) }
              .to raise_error(Error::SessionNotCreatedError, /did not return a valid webSocketUrl/)
          end

          it 'warns and starts a classic session when an unrequested webSocketUrl is invalid' do
            stub_new_session('http://localhost:1234/session/foo')

            expect { bridge.create_session({}) }.to have_warning(:invalid_web_socket_url)
            expect(bridge).not_to be_bidi
          end

          context 'when the remote end does not return a webSocketUrl' do
            before { stub_new_session(nil) }

            it 'raises and quits the remote session when every candidate asks for BiDi' do
              expect { bridge.create_session(bidi_request) }
                .to raise_error(Error::SessionNotCreatedError, /did not return a valid webSocketUrl: nil\z/)
              expect(http).to have_received(:request).with(:delete, URI('http://localhost/session/foo'), any_args)
            end

            it 'raises when every firstMatch candidate asks for BiDi' do
              capabilities = {'firstMatch' => [{'webSocketUrl' => true}, {'webSocketUrl' => true}]}

              expect { bridge.create_session(capabilities) }
                .to raise_error(Error::SessionNotCreatedError, /did not return a valid webSocketUrl/)
            end

            it 'starts a classic session when a firstMatch candidate does not ask for BiDi' do
              capabilities = {'firstMatch' => [{'webSocketUrl' => true}, {}]}

              expect { bridge.create_session(capabilities) }.not_to raise_error
              expect(bridge).not_to be_bidi
            end

            it 'starts a classic session when BiDi is not requested' do
              expect { bridge.create_session({'webSocketUrl' => false}) }.not_to raise_error
              expect(bridge).not_to be_bidi
            end
          end
        end

        describe 'listener errors' do
          let(:connection) { instance_double(WebSocketConnection, before_send: []) }
          let(:session_url) { URI('http://localhost/session/foo') }
          let(:error) { ArgumentError.new('boom') }

          before do
            stub_new_session('ws://localhost/session/foo')
            allow(http).to receive(:request).with(:get, URI("#{session_url}/window"), any_args)
                                            .and_return('value' => 'window-1')
            allow(http).to receive(:request).with(:get, URI("#{session_url}/title"), any_args)
                                            .and_return('value' => 'title')
            allow(BiDi).to receive(:new).and_return(instance_double(BiDi, ws: connection, close: nil))
            bridge.create_session({})
            store_error
          end

          it 'raises a stored error at the next classic command, without sending it' do
            expect { bridge.title }.to raise_error(ArgumentError, 'boom')
            expect(http).not_to have_received(:request).with(:get, URI("#{session_url}/title"), any_args)
            expect(bridge.title).to eq('title')
          end

          it 'raises a stored error before the next BiDi command is sent' do
            expect { connection.before_send.each { |callable| callable.call(method: 'foo') } }
              .to raise_error(ArgumentError, 'boom')
          end

          it 'ends the session on quit before raising a stored error' do
            allow(http).to receive(:close)

            expect { bridge.quit }.to raise_error(ArgumentError, 'boom')
            expect(http).to have_received(:request).with(:delete, session_url, any_args)
            expect(http).to have_received(:close)
          end

          it 'raises a stored error on quit when ending the session fails on the connection' do
            allow(http).to receive(:close)
            allow(http).to receive(:request).with(:delete, session_url, any_args).and_raise(IOError)

            expect { bridge.quit }.to raise_error(ArgumentError, 'boom')
          end

          context 'when the stored error is a connection error' do
            let(:error) { IOError.new('from the handler') }

            it 'raises it on quit' do
              allow(http).to receive(:close)

              expect { bridge.quit }.to raise_error(IOError, 'from the handler')
            end
          end
        end

        describe 'browser features' do
          it 'keeps the Firefox extension commands' do
            capabilities = {'browserName' => 'firefox', 'webSocketUrl' => 'ws://localhost/session/foo'}
            allow(http).to receive(:request).and_return('value' => {'sessionId' => 'foo',
                                                                    'capabilities' => capabilities})
            connection = instance_double(WebSocketConnection, before_send: [])
            allow(BiDi).to receive(:new).and_return(instance_double(BiDi, ws: connection))

            bridge.create_session({})

            expect(bridge.method(:install_web_extension).owner).to eq(Firefox::Features)
            expect(bridge.method(:uninstall_web_extension).owner).to eq(Firefox::Features)
          end
        end

        describe 'navigation' do
          let(:connection) { instance_double(WebSocketConnection, before_send: []) }
          let(:window_url) { URI('http://localhost/session/foo/window') }

          before do
            stub_new_session('ws://localhost/session/foo')
            allow(http).to receive(:request).with(:get, window_url, any_args).and_return('value' => 'window-1')
            allow(http).to receive(:request).with(:post, window_url, any_args).and_return('value' => nil)
            allow(BiDi).to receive(:new).and_return(instance_double(BiDi, ws: connection))
            navigate_result = {'navigation' => nil, 'url' => 'about:blank'}
            allow(connection).to receive_messages(event_receiver: BiDi::Dispatcher.new,
                                                  send_cmd: {'result' => navigate_result})
            allow(connection).to receive(:send_cmd).with(hash_including(method: 'session.subscribe'))
                                                   .and_return('result' => {'subscription' => 'sub-1'})
            allow(connection).to receive(:send_cmd).with(hash_including(method: 'browsingContext.getTree'))
                                                   .and_return('result' => {'contexts' => []})
            bridge.create_session({})
          end

          it 'navigates the window it switched to' do
            bridge.switch_to_window('window-2')
            bridge.get('about:blank')

            expect(connection).to have_received(:send_cmd)
              .with(method: 'browsingContext.navigate', params: hash_including('context' => 'window-2'))
          end

          it 'requests the window handle only when the session starts' do
            bridge.get('about:blank')
            bridge.refresh

            expect(http).to have_received(:request).with(:get, window_url, any_args).once
          end
        end
      end
    end # Remote
  end # WebDriver
end # Selenium
