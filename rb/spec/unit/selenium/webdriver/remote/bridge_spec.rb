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
require_relative '../common/network/network_spec_support'

module Selenium
  module WebDriver
    module Remote
      describe Bridge do
        let(:http) do
          WebDriver::Remote::Http::Default.new.tap { |client| client.server_url = 'http://localhost' }
        end
        let(:bridge) { described_class.new(http_client: http) }

        describe '.add_command' do
          before do
            allow(http).to receive(:request)
              .with(any_args)
              .and_return('status' => 200, 'value' => {'sessionId' => 'foo', 'capabilities' => {}})

            bridge.create_session({})
          end

          after do
            described_class.extra_commands.clear
          end

          it 'adds new command' do
            described_class.add_command(:highlight, :get, 'session/:session_id/highlight/:id') do |element|
              execute :highlight, id: element
            end

            bridge.highlight('bar')
            expect(http).to have_received(:request)
              .with(:get, URI('http://localhost/session/foo/highlight/bar'), any_args)
          end
        end

        describe '#initialize' do
          it 'uses the provided http client' do
            custom_http = Remote::Http::Default.new
            bridge = described_class.new(http_client: custom_http)
            expect(bridge.http).to eq(custom_http)
          end
        end

        describe '#create_session' do
          def stub_first_match(*first_match)
            payload = JSON.generate(capabilities: {firstMatch: first_match})
            capabilities = first_match.any? { |entry| entry[:webSocketUrl] } ? stub_bidi : {}
            allow(http).to receive(:request)
              .with(any_args, payload)
              .and_return('status' => 200, 'value' => {'sessionId' => 'foo', 'capabilities' => capabilities})
            payload
          end

          def stub_bidi
            connection = instance_double(WebSocketConnection, before_send: [])
            allow(BiDi).to receive(:new).and_return(instance_double(BiDi, ws: connection, close: nil))
            {'webSocketUrl' => 'ws://localhost/session/foo'}
          end

          it 'sends a Hash as a single firstMatch entry' do
            payload = stub_first_match({browserName: 'internet explorer'})

            bridge.create_session(browserName: 'internet explorer')
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'sends alwaysMatch as a single firstMatch entry' do
            payload = stub_first_match({browserName: 'chrome'})

            bridge.create_session('alwaysMatch' => {'browserName' => 'chrome'})
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'sends firstMatch entries as passed' do
            payload = stub_first_match({browserName: 'chrome'}, {browserName: 'firefox'})

            bridge.create_session('firstMatch' => [{'browserName' => 'chrome'}, {'browserName' => 'firefox'}])
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'merges alwaysMatch into every firstMatch entry' do
            payload = stub_first_match({acceptInsecureCerts: true, browserName: 'chrome'},
                                       {acceptInsecureCerts: true, browserName: 'firefox'})

            bridge.create_session('alwaysMatch' => {'acceptInsecureCerts' => true},
                                  'firstMatch' => [{'browserName' => 'chrome'}, {'browserName' => 'firefox'}])
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'merges capabilities beside firstMatch into every firstMatch entry' do
            payload = stub_first_match({'se:remoteUrl': 'http://grid', browserName: 'chrome'},
                                       {'se:remoteUrl': 'http://grid', browserName: 'firefox'})

            bridge.create_session('firstMatch' => [{'browserName' => 'chrome'}, {'browserName' => 'firefox'}],
                                  'se:remoteUrl' => 'http://grid')
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'keeps alwaysMatch and firstMatch values over capabilities beside them' do
            payload = stub_first_match({browserName: 'firefox', platformName: 'mac'})

            bridge.create_session('alwaysMatch' => {'browserName' => 'firefox'},
                                  'firstMatch' => [{'platformName' => 'mac'}],
                                  'browserName' => 'chrome', 'platformName' => 'windows')
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'raises ArgumentError when alwaysMatch and a firstMatch entry set the same capability' do
            capabilities = {'alwaysMatch' => {'browserName' => 'chrome'},
                            'firstMatch' => [{'acceptInsecureCerts' => true}, {'browserName' => 'firefox'}]}

            expect { bridge.create_session(capabilities) }.to raise_error(ArgumentError, /browserName/)
          end

          it 'supports responses with "value" -> "capabilities" capabilities' do
            allow(http).to receive(:request)
              .and_return('value' => {'sessionId' => '', 'capabilities' => {'browserName' => 'firefox'}})

            bridge.create_session({})
            expect(bridge.capabilities[:browser_name]).to eq('firefox')
          end

          it 'tells a Chrome remote end with BiDi not to wait on navigation' do
            payload = stub_first_match({browserName: 'chrome', pageLoadStrategy: 'none', webSocketUrl: true,
                                        unhandledPromptBehavior: 'ignore'})

            bridge.create_session('browserName' => 'chrome', 'pageLoadStrategy' => 'eager', 'webSocketUrl' => true)
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'tells an Edge remote end with BiDi not to wait on navigation' do
            payload = stub_first_match({browserName: 'MicrosoftEdge', webSocketUrl: true, pageLoadStrategy: 'none',
                                        unhandledPromptBehavior: 'ignore'})

            bridge.create_session('browserName' => 'MicrosoftEdge', 'webSocketUrl' => true)
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'keeps the page load strategy for a Chrome remote end without BiDi' do
            payload = stub_first_match({browserName: 'chrome', pageLoadStrategy: 'eager'})

            bridge.create_session('browserName' => 'chrome', 'pageLoadStrategy' => 'eager')
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'keeps none for a Chrome remote end with BiDi' do
            payload = stub_first_match({browserName: 'chrome', pageLoadStrategy: 'none', webSocketUrl: true,
                                        unhandledPromptBehavior: 'ignore'})

            bridge.create_session('browserName' => 'chrome', 'pageLoadStrategy' => 'none', 'webSocketUrl' => true)
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'leaves an unknown page load strategy for the remote end to reject' do
            payload = stub_first_match({browserName: 'chrome', pageLoadStrategy: 'eagre', webSocketUrl: true,
                                        unhandledPromptBehavior: 'ignore'})

            bridge.create_session('browserName' => 'chrome', 'pageLoadStrategy' => 'eagre', 'webSocketUrl' => true)
            expect(http).to have_received(:request).with(any_args, payload)
          end

          it 'keeps the page load strategy for a Firefox remote end with BiDi' do
            payload = stub_first_match({browserName: 'firefox', pageLoadStrategy: 'eager', webSocketUrl: true,
                                        unhandledPromptBehavior: 'ignore'})

            bridge.create_session('browserName' => 'firefox', 'pageLoadStrategy' => 'eager', 'webSocketUrl' => true)
            expect(http).to have_received(:request).with(any_args, payload)
          end

          context 'when the remote end was told not to wait on navigation' do
            let(:connection) { instance_double(WebSocketConnection, before_send: []) }

            before do
              capabilities = {'browserName' => 'chrome', 'pageLoadStrategy' => 'none',
                              'webSocketUrl' => 'ws://localhost/session/foo'}
              allow(http).to receive(:request).and_return('value' => {'sessionId' => 'foo',
                                                                      'capabilities' => capabilities})
              allow(BiDi).to receive(:new).and_return(instance_double(BiDi, ws: connection, close: nil))
            end

            it 'reports the page load strategy it was given' do
              bridge.create_session('browserName' => 'chrome', 'pageLoadStrategy' => 'eager', 'webSocketUrl' => true)
              expect(bridge.capabilities[:page_load_strategy]).to eq('eager')
            end

            it 'reports normal when it was given no page load strategy' do
              bridge.create_session('browserName' => 'chrome', 'webSocketUrl' => true)
              expect(bridge.capabilities[:page_load_strategy]).to eq('normal')
            end
          end

          context 'when a Firefox entry in firstMatch is the one that matched' do
            let(:connection) do
              NetworkSpecSupport::RecordingConnection.new.tap do |recording|
                recording.define_singleton_method(:before_send) { [] }
              end
            end

            before do
              capabilities = {'browserName' => 'firefox', 'pageLoadStrategy' => 'normal',
                              'timeouts' => {'pageLoad' => 100}, 'webSocketUrl' => 'ws://localhost/session/foo'}
              allow(http).to receive(:request).and_return('value' => {'sessionId' => 'foo',
                                                                      'capabilities' => capabilities})
              allow(BiDi).to receive(:new).and_return(instance_double(BiDi, ws: connection, close: nil))
            end

            it 'leaves waiting for navigation to the remote end' do
              bridge.create_session('firstMatch' => [{'browserName' => 'chrome', 'webSocketUrl' => true},
                                                     {'browserName' => 'firefox', 'webSocketUrl' => true}])
              bridge.get('https://example.com/')
              events = connection.sent('session.subscribe').flat_map { |payload| payload[:params]['events'] }
              expect(events).not_to include('browsingContext.navigationStarted')
            end
          end

          context 'when BiDi is requested' do
            let(:message) { /is not supported when BiDi is enabled; use 'ignore', 'accept' or 'dismiss'/ }

            it 'tells the remote end to leave prompts open' do
              payload = stub_first_match({browserName: 'firefox', webSocketUrl: true,
                                          unhandledPromptBehavior: 'ignore'})

              bridge.create_session('browserName' => 'firefox', 'webSocketUrl' => true)
              expect(http).to have_received(:request).with(any_args, payload)
            end

            it 'sends a behavior that does not notify as given' do
              %w[ignore accept dismiss].each do |behavior|
                payload = stub_first_match({browserName: 'firefox', unhandledPromptBehavior: behavior,
                                            webSocketUrl: true})

                bridge.create_session('browserName' => 'firefox', 'unhandledPromptBehavior' => behavior,
                                      'webSocketUrl' => true)
                expect(http).to have_received(:request).with(any_args, payload)
              end
            end

            it 'sends a map of behaviors as given' do
              payload = stub_first_match({browserName: 'firefox', unhandledPromptBehavior: {default: 'accept'},
                                          webSocketUrl: true})

              bridge.create_session('browserName' => 'firefox', 'unhandledPromptBehavior' => {'default' => 'accept'},
                                    'webSocketUrl' => true)
              expect(http).to have_received(:request).with(any_args, payload)
            end

            it 'raises ArgumentError for a behavior that notifies before the session is requested' do
              allow(http).to receive(:request)

              ['accept and notify', 'dismiss and notify'].each do |behavior|
                capabilities = {'browserName' => 'firefox', 'unhandledPromptBehavior' => behavior,
                                'webSocketUrl' => true}

                expect { bridge.create_session(capabilities) }.to raise_error(ArgumentError, message)
              end
              expect(http).not_to have_received(:request)
            end

            it 'raises ArgumentError for a behavior that notifies given to Options as a Symbol' do
              options = Options.firefox(web_socket_url: true, unhandled_prompt_behavior: :dismiss_and_notify)

              expect { bridge.create_session(options.as_json) }.to raise_error(ArgumentError, message)
            end

            it 'raises ArgumentError for a behavior that notifies set in alwaysMatch' do
              capabilities = {'alwaysMatch' => {'unhandledPromptBehavior' => 'dismiss and notify'},
                              'firstMatch' => [{'browserName' => 'chrome'},
                                               {'browserName' => 'firefox', 'webSocketUrl' => true}]}

              expect { bridge.create_session(capabilities) }.to raise_error(ArgumentError, message)
            end

            it 'changes only the firstMatch entries that request BiDi' do
              payload = stub_first_match({browserName: 'chrome', unhandledPromptBehavior: 'dismiss and notify'},
                                         {browserName: 'safari'},
                                         {browserName: 'firefox', webSocketUrl: true,
                                          unhandledPromptBehavior: 'ignore'})

              bridge.create_session('firstMatch' => [{'browserName' => 'chrome',
                                                      'unhandledPromptBehavior' => 'dismiss and notify'},
                                                     {'browserName' => 'safari'},
                                                     {'browserName' => 'firefox', 'webSocketUrl' => true}])
              expect(http).to have_received(:request).with(any_args, payload)
            end
          end

          it 'does not add BiDi when a subclass creates the session itself' do
            capabilities = {'webSocketUrl' => 'ws://localhost/session/foo'}
            allow(http).to receive(:request).and_return('value' => {'sessionId' => 'foo',
                                                                    'capabilities' => capabilities})
            subclass = Class.new(described_class) do
              def create_session(capabilities)
                response = execute(:new_session, {}, {capabilities: {alwaysMatch: capabilities}})
                @session_id = response['sessionId']
                @capabilities = Capabilities.json_create(response['capabilities'])
              end
            end

            bridge = subclass.new(http_client: http)
            bridge.create_session('webSocketUrl' => true)
            expect(bridge).not_to be_a(BiDiConnection)
          end
        end

        describe 'overriding a capability for BiDi' do
          def override(*first_match)
            bridge.send(:override_for_bidi, first_match, :page_load_strategy, 'none') do |candidate|
              candidate.fetch('pageLoadStrategy', 'normal')
            end
          end

          def restore(response)
            Capabilities.json_create(response).tap { |capabilities| bridge.send(:restore_bidi_overrides, capabilities) }
          end

          it 'sends the value only in entries that ask for BiDi' do
            sent = override({'browserName' => 'chrome', 'webSocketUrl' => true}, {'browserName' => 'chrome'})

            expect(sent).to eq([{'browserName' => 'chrome', 'webSocketUrl' => true, 'pageLoadStrategy' => 'none'},
                                {'browserName' => 'chrome'}])
          end

          it 'reports the value of the first entry it changed' do
            override({'browserName' => 'chrome', 'webSocketUrl' => true, 'pageLoadStrategy' => 'eager'},
                     {'browserName' => 'firefox', 'webSocketUrl' => true})
            capabilities = restore('browserName' => 'chrome', 'pageLoadStrategy' => 'none')

            expect(capabilities[:page_load_strategy]).to eq('eager')
          end

          it 'keeps the reported value when it is not the one sent' do
            override({'webSocketUrl' => true, 'pageLoadStrategy' => 'eager'})
            capabilities = restore('pageLoadStrategy' => 'normal')

            expect(capabilities[:page_load_strategy]).to eq('normal')
          end
        end

        describe '#upload_if_necessary' do
          before do
            bridge.extend(WebDriver::Remote::Features)
            bridge.file_detector = ->((file)) { file }
          end

          it 'raises WebDriverError when the detected path is not a file' do
            expect { bridge.upload_if_necessary(['NotAFile']) }
              .to raise_error(Error::WebDriverError, /isn't a file/)
          end
        end

        describe '#install_web_extension' do
          context 'when BiDi is not enabled' do
            it 'raises a helpful error telling the user to enable BiDi' do
              expect { bridge.install_web_extension('/tmp/ext') }
                .to raise_error(Error::WebDriverError, /must be enabled/)
            end

            it 'raises for a Chromium session, which has no classic install path' do
              bridge.extend(WebDriver::Chrome::Features)
              expect { bridge.install_web_extension('/tmp/ext') }
                .to raise_error(Error::WebDriverError, /must be enabled/)
            end
          end
        end

        describe '#uninstall_web_extension' do
          context 'when BiDi is not enabled' do
            it 'raises a helpful error telling the user to enable BiDi' do
              expect { bridge.uninstall_web_extension('an-id') }
                .to raise_error(Error::WebDriverError, /must be enabled/)
            end
          end
        end

        describe '#quit' do
          it 'respects quit_errors' do
            allow(bridge).to receive(:execute).with(:delete_session).and_raise(IOError)
            expect { bridge.quit }.not_to raise_error
          end
        end

        describe '#status' do
          around do |example|
            WebMock.disable!
            example.run
          ensure
            WebMock.enable!
          end

          it 'gives each thread the response to its own command' do
            with_numbering_server(first_delay: 0.3) do |url, received|
              http.server_url = URI(url)
              http.read_timeout = 2
              slow = Thread.new { bridge.status }
              received.pop(timeout: 5)
              fast = Thread.new { bridge.status }

              expect([slow.value, fast.value]).to eq([1, 2])
            end
          end

          # Yields a queue that receives the number of each request as it arrives
          def with_numbering_server(first_delay:)
            server = TCPServer.new('127.0.0.1', 0)
            received = Queue.new
            acceptor = Thread.new do
              loop { Thread.new(server.accept) { |client| answer_numbered(client, received, first_delay) } }
            end

            yield "http://127.0.0.1:#{server.addr[1]}/", received
          ensure
            http.close
            acceptor&.kill
            server&.close
          end

          # Answers the requests of a keep-alive connection in order, numbering each and delaying the first
          def answer_numbered(client, received, first_delay)
            number = 0
            while client.gets
              nil while (line = client.gets) && line != "\r\n"
              received << (number += 1)
              sleep first_delay if number == 1
              body = JSON.generate(value: number)
              client.write "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" \
                           "Content-Length: #{body.bytesize}\r\n\r\n#{body}"
            end
          ensure
            client.close
          end
        end

        describe 'finding elements' do
          before do
            allow(http).to receive(:request)
              .with(:post, URI('http://localhost/session'), any_args)
              .and_return('status' => 200, 'value' => {'sessionId' => 'foo', 'capabilities' => {}})
            bridge.create_session({})
          end

          describe '#find_element_by' do
            before do
              allow(http).to receive(:request)
                .with(:post, URI('http://localhost/session/foo/element'), any_args)
                .and_return('status' => 200, 'value' => {Element::ELEMENT_KEY => 'bar'})
            end

            it 'returns an element' do
              expect(bridge.find_element_by(:id, 'test', nil)).to be_an_instance_of(Element)
            end

            context 'when custom element class is used' do
              before do
                stub_const('MyCustomElement', Class.new(Selenium::WebDriver::Element))
                described_class.element_class = MyCustomElement
              end

              after do
                described_class.element_class = nil
              end

              it 'returns a custom element' do
                expect(bridge.find_element_by(:id, 'test', nil)).to be_an_instance_of(MyCustomElement)
              end
            end
          end

          describe '#find_elements_by' do
            before do
              allow(http).to receive(:request)
                .with(:post, URI('http://localhost/session/foo/elements'), any_args)
                .and_return('status' => 200, 'value' => [{Element::ELEMENT_KEY => 'bar'}])
            end

            it 'returns an element' do
              expect(bridge.find_elements_by(:id, 'test', nil)).to all(be_an_instance_of(Element))
            end

            context 'when custom element class is used' do
              before do
                stub_const('MyCustomElement', Class.new(Selenium::WebDriver::Element))
                described_class.element_class = MyCustomElement
              end

              after do
                described_class.element_class = nil
              end

              it 'returns a custom element' do
                expect(bridge.find_elements_by(:id, 'test', nil)).to all(be_an_instance_of(MyCustomElement))
              end
            end
          end
        end

        describe 'BiDi domain accessors' do
          it 'raise for every domain when BiDi is not enabled' do
            BiDi::Protocol::Domains.instance_methods(false).each do |accessor|
              expect { bridge.public_send(accessor) }
                .to raise_error(Error::WebDriverError, /BiDi must be enabled by setting #web_socket_url to true/)
            end
          end
        end
      end
    end # Remote
  end # WebDriver
end # Selenium
