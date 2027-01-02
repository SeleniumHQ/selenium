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
    module Chrome
      describe Driver do
        let(:service) do
          instance_double(Service, launch: service_manager, executable_path: nil, 'executable_path=': nil,
                                   class: Chrome::Service)
        end
        let(:service_manager) { instance_double(ServiceManager, uri: 'http://example.com') }
        let(:valid_response) do
          {status: 200,
           body: {value: {sessionId: 'session-id', capabilities: {browserName: 'chrome'}}}.to_json,
           headers: {content_type: 'application/json'}}
        end
        let(:finder) { instance_double(DriverFinder, browser_path?: false, driver_path: '/path/to/driver') }

        def expect_request(capabilities: nil, endpoint: nil)
          capabilities ||= {browserName: 'chrome', 'goog:chromeOptions': {}}
          body = {capabilities: {firstMatch: [capabilities]}}
          endpoint ||= "#{service_manager.uri}/session"
          stub_request(:post, endpoint).with(body: body).to_return(valid_response)
        end

        before do
          allow(Service).to receive_messages(new: service, executable_path: nil)
        end

        it 'sends the Selenium user agent when discovering the DevTools WebSocket URL' do
          allow(DriverFinder).to receive(:new).and_return(finder)
          expect_request
          driver = described_class.new
          allow(driver).to receive(:devtools_address).and_return('http://127.0.0.1:9222')
          websocket_url = 'ws://127.0.0.1:9222/devtools/browser/abc'
          stub_request(:get, 'http://127.0.0.1:9222/json/version')
            .with(headers: {'User-Agent' => ClientConfig.default_user_agent})
            .to_return(body: {webSocketDebuggerUrl: websocket_url}.to_json)

          expect(driver.send(:devtools_url)).to eq(websocket_url)
        end

        it 'uses DriverFinder when provided Service without path' do
          allow(DriverFinder).to receive(:new).and_return(finder)
          expect_request
          options = Options.new

          described_class.new(service: service, options: options)
          expect(finder).to have_received(:driver_path)
        end

        it 'does not call Selenium Manager when Service has executable_path set' do
          expect_request
          allow(service).to receive(:executable_path).and_return('path')
          allow(SeleniumManager).to receive(:binary_paths)
          allow(Platform).to receive(:assert_executable).with('path').and_return(true)

          described_class.new(service: service)
          expect(SeleniumManager).not_to have_received(:binary_paths)
        end

        it 'keeps the requested version and reuses options for a different browser version' do
          options = Options.new(browser_version: '157', args: ['--headless'])
          allow(Platform).to receive(:assert_executable)
          allow(service_manager).to receive(:stop)
          allow(SeleniumManager).to receive(:binary_paths).with('--browser', 'chrome', '--browser-version', '157')
                                                          .and_return({'driver_path' => '/driver',
                                                                       'browser_path' => '/chrome-157'})
          allow(SeleniumManager).to receive(:binary_paths).with('--browser', 'chrome', '--browser-version', '156')
                                                          .and_return({'driver_path' => '/driver',
                                                                       'browser_path' => '/chrome-156'})
          allow(WebDriver.logger).to receive(:debug).and_call_original
          stub_request(:delete, "#{service_manager.uri}/session/session-id")
            .to_return(body: {value: nil}.to_json, headers: {content_type: 'application/json'})

          %w[157 156].each do |version|
            options.browser_version = version
            caps = {browserName: 'chrome', 'goog:chromeOptions': {binary: "/chrome-#{version}", args: ['--headless']}}
            request = expect_request(capabilities: caps)

            described_class.new(options: options).quit

            expect(request).to have_been_requested.once
            expect(options.browser_version).to eq(version)
            expect(options.binary).to be_nil
            expect(options.as_json).to include('browserVersion' => version)
            expect(WebDriver.logger).to have_received(:debug).with(
              /Omitting browserVersion.*#{version}.*chrome-#{version}/, id: :driver_finder
            )
          end
        end

        it 'keeps an explicitly supplied browser binary and only omits the wire version' do
          options = Options.new(browser_version: '157', binary: '/explicit-chrome')
          allow(service).to receive(:executable_path).and_return('/driver')
          allow(Platform).to receive(:assert_executable).with('/driver').and_return(true)
          request = expect_request(capabilities: {browserName: 'chrome',
                                                  'goog:chromeOptions': {binary: '/explicit-chrome'}})

          described_class.new(options: options)

          expect(request).to have_been_requested.once
          expect(options.browser_version).to eq('157')
          expect(options.binary).to eq('/explicit-chrome')
          expect(options.as_json).to include('browserVersion' => '157')
        end

        it 'uses the manager-resolved browser path without overwriting the supplied path' do
          options = Options.new(browser_version: '157', binary: '/explicit-chrome')
          allow(Platform).to receive(:assert_executable)
          allow(SeleniumManager).to receive(:binary_paths)
            .with('--browser', 'chrome', '--browser-version', '157', '--browser-path', '/explicit-chrome')
            .and_return({'driver_path' => '/driver', 'browser_path' => '/resolved/chrome'})
          request = expect_request(capabilities: {browserName: 'chrome',
                                                  'goog:chromeOptions': {binary: '/resolved/chrome'}})

          described_class.new(options: options)

          expect(request).to have_been_requested.once
          expect(options.browser_version).to eq('157')
          expect(options.binary).to eq('/explicit-chrome')
        end

        it 'sends the requested version when no browser path is available' do
          options = Options.new(browser_version: '157')
          allow(service).to receive(:executable_path).and_return('/driver')
          allow(Platform).to receive(:assert_executable).with('/driver').and_return(true)
          request = expect_request(capabilities: {browserName: 'chrome', browserVersion: '157',
                                                  'goog:chromeOptions': {}})

          described_class.new(options: options)

          expect(request).to have_been_requested.once
          expect(options.browser_version).to eq('157')
          expect(options.binary).to be_nil
        end

        it 'does not require any parameters' do
          allow(DriverFinder).to receive(:new).and_return(finder)
          expect_request

          expect { described_class.new }.not_to raise_exception
        end

        it 'accepts provided Options as sole parameter' do
          allow(DriverFinder).to receive(:new).and_return(finder)

          opts = {args: ['-f']}
          expect_request(capabilities: {browserName: 'chrome', 'goog:chromeOptions': opts})

          expect { described_class.new(options: Options.new(**opts)) }.not_to raise_exception
        end

        it 'raises an ArgumentError if parameter is not recognized' do
          allow(DriverFinder).to receive(:new).and_return(finder)
          allow(service_manager).to receive(:stop)

          msg = 'unknown keyword: :invalid'
          expect { described_class.new(invalid: 'foo') }.to raise_error(ArgumentError, msg)
          expect(service_manager).to have_received(:stop)
        end

        it 'does not accept Options of the wrong class' do
          expect {
            described_class.new(options: Options.firefox)
          }.to raise_exception(ArgumentError, ':options must be an instance of Selenium::WebDriver::Chrome::Options')
        end

        it 'does not accept a server URL set on the client_config' do
          config = WebDriver::ClientConfig.new(server_url: 'http://example.com')
          expect {
            described_class.new(client_config: config)
          }.to raise_exception(ArgumentError, /Can't set the server URL/)
        end

        it 'rejects both http_client and client_config' do
          expect {
            described_class.new(http_client: Remote::Http::Default.new, client_config: WebDriver::ClientConfig.new)
          }.to raise_exception(ArgumentError, /cannot use both/i)
        end
      end
    end # Chrome
  end # WebDriver
end # Selenium
