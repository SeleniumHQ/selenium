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
require 'selenium/webdriver/bidi/protocol'

module Selenium
  module WebDriver
    describe Network, skip_if: {browser_family: :safari,
                                reason: 'Safari does not support BiDi network interception'},
                      skip_unless: {bidi: true, reason: 'only executed when bidi is enabled'} do
      let(:username) { SpecSupport::RackServer::TestApp::BASIC_AUTH_CREDENTIALS.first }
      let(:password) { SpecSupport::RackServer::TestApp::BASIC_AUTH_CREDENTIALS.last }

      it 'answers a challenge with credentials' do
        driver = local_driver(web_socket_url: true)
        driver.network.add_authentication(username: username, password: password)

        driver.navigate.to url_for('basicAuth')

        expect(driver.find_element(tag_name: 'h1').text).to eq('authorized')
      end

      it 'answers a challenge from a handler for the URLs it applies to' do
        driver = local_driver(web_socket_url: true)
        driver.network.add_authentication_handler(url_patterns: url_for('basicAuth')) do |challenge|
          challenge.authenticate(username: username, password: password)
        end

        driver.navigate.to url_for('basicAuth')

        expect(driver.find_element(tag_name: 'h1').text).to eq('authorized')
      end

      it 'cancels a challenge' do
        driver = local_driver(web_socket_url: true)
        driver.network.add_authentication_handler(&:cancel)

        driver.navigate.to url_for('basicAuth')

        expect(driver.find_element(tag_name: 'pre').text).to eq('Login please')
      end

      it 'answers a challenge again after a redirect to another protected host' do
        driver = local_driver(web_socket_url: true)
        driver.network.add_authentication(username: username, password: password)

        driver.navigate.to url_for('basicAuthRedirect')

        expect(driver.find_element(tag_name: 'h1').text).to eq('authorized')
      end

      it 'leaves a challenge a handler does not answer to the handler added before it' do
        driver = local_driver(web_socket_url: true)
        driver.network.add_authentication(username: username, password: password)
        driver.network.add_authentication_handler { |_challenge| nil }

        driver.navigate.to url_for('basicAuth')

        expect(driver.find_element(tag_name: 'h1').text).to eq('authorized')
      end

      it 'cancels a challenge whose handler raises, and raises it on the next command' do
        driver = local_driver(web_socket_url: true)
        driver.network.add_authentication_handler { raise ArgumentError, 'handler failed' }

        expect { driver.navigate.to url_for('basicAuth') }
          .to have_error(:listener_error, /ArgumentError: handler failed/)

        expect { driver.find_element(tag_name: 'pre') }.to raise_error(ArgumentError, 'handler failed')
        expect(driver.find_element(tag_name: 'pre').text).to eq('Login please')
      end

      it 'warns rather than raises when the window closes while a handler is answering',
         skip_if: {browser: :firefox, reason: 'Firefox accepts the answer after the window closes'} do
        driver = local_driver(web_socket_url: true)
        original = driver.window_handle
        started = Queue.new
        release = Queue.new
        logged = Queue.new
        allow(WebDriver.logger).to receive(:warn).and_wrap_original do |warn, message, **opts|
          logged << message if opts[:id] == :network
          warn.call(message, **opts)
        end
        driver.network.add_authentication_handler do |challenge|
          started << true
          release.pop
          challenge.authenticate(username: username, password: password)
        end

        driver.switch_to.new_window(:tab)
        driver.execute_script(<<~JS, url_for('basicAuth'))
          const frame = document.createElement('iframe');
          frame.src = arguments[0];
          document.body.appendChild(frame);
        JS
        started.pop(timeout: 10)
        driver.close
        driver.switch_to.window(original)
        release << true

        expect(logged.pop(timeout: 10)).to match(%r{request for .*/basicAuth is gone})
        expect { driver.title }.not_to raise_error
      end

      it 'answers a challenge only in the window a handler is scoped to' do
        driver = local_driver(web_socket_url: true)
        scoped = driver.window_handle
        driver.network.add_authentication_handler(&:cancel)
        driver.network.add_authentication(username: username, password: password, window_handle: scoped)

        driver.switch_to.new_window(:tab)
        driver.navigate.to url_for('basicAuth')
        expect(driver.find_element(tag_name: 'pre').text).to eq('Login please')

        driver.switch_to.window(scoped)
        driver.navigate.to url_for('basicAuth')
        expect(driver.find_element(tag_name: 'h1').text).to eq('authorized')
      end

      it 'answers a challenge only in the user context a handler is scoped to' do
        driver = local_driver(web_socket_url: true)
        user_context = BiDi::Protocol::Browser.new(driver).create_user_context.user_context
        tab = BiDi::Protocol::BrowsingContext.new(driver).create(type: :tab, user_context: user_context).context
        driver.network.add_authentication_handler(&:cancel)
        driver.network.add_authentication(username: username, password: password, user_context: user_context)

        driver.navigate.to url_for('basicAuth')
        expect(driver.find_element(tag_name: 'pre').text).to eq('Login please')

        driver.switch_to.window(tab)
        driver.navigate.to url_for('basicAuth')
        expect(driver.find_element(tag_name: 'h1').text).to eq('authorized')
      end

      context 'with request and response handlers' do
        let(:network) { driver.network }

        before { driver.navigate.to url_for('simpleTest.html') }

        after do
          network.clear_request_handlers
          network.clear_response_handlers
        end

        def mock(content)
          "<html><head><title>#{content}</title></head><body>#{content}</body></html>"
        end

        # A failed navigation raises nothing, as in classic, so a failure is seen through a fetch
        def fetched(url, read: 'reply.status')
          driver.execute_script(<<~JS, url)
            window.fetched = null;
            fetch(arguments[0]).then(reply => #{read})
              .then(value => { window.fetched = value; }, () => { window.fetched = 'failed'; });
          JS
          short_wait { driver.execute_script('return window.fetched') }
        end

        it 'lets a request no handler settles proceed with the changes staged' do
          sent = Queue.new
          url = url_for('formPage.html?request')
          network.add_request_handler(url_patterns: url) { |request| request.add_header('X-Test', 'yes') }
          network.add_response_handler(url_patterns: url) do |response|
            sent << response.original.request.headers.to_h { |header| [header.name.downcase, header.value.value] }
          end

          driver.execute_script('fetch(arguments[0])', url)

          expect(sent.pop(timeout: 5)).to include('x-test' => 'yes')
        end

        it 'fails a request' do
          network.add_request_handler(&:fail)

          expect(fetched(url_for('formPage.html'))).to eq('failed')
        end

        it 'responds to a request with a mock, so it does not reach the server' do
          network.add_request_handler do |request|
            request.respond(content: mock('Mocked'), headers: {'Content-Type' => 'text/html'})
          end

          driver.navigate.to url_for('formPage.html')

          expect(driver.title).to eq('Mocked')
        end

        it 'responds to a request with only a status, so it does not reach the server' do
          url = url_for('formPage.html')
          network.add_request_handler(url_patterns: url) { |request| request.respond(status: 404) }

          expect(fetched(url, read: 'reply.text().then(text => [reply.status, text])')).to eq([404, ''])
        end

        it 'responds to a request with binary content' do
          bytes = (0..255).to_a.pack('C*')
          url = url_for('formPage.html?binary')
          network.add_request_handler(url_patterns: url) { |request| request.respond(content: bytes) }

          driver.execute_script(<<~JS, url)
            fetch(arguments[0]).then(reply => reply.arrayBuffer())
              .then(buffer => { window.mocked = Array.from(new Uint8Array(buffer)); });
          JS

          expect(wait.until { driver.execute_script('return window.mocked') }).to eq(bytes.bytes)
        end

        it 'passes staged changes to the next handler, which can still read the original request' do
          network.add_request_handler do |request|
            original = request.original.request.headers.any? { |header| header.name.casecmp?('X-Test') }
            request.respond(content: mock("#{request.headers['X-Test']} #{original}"))
          end
          network.add_request_handler { |request| request.add_header('X-Test', 'staged') }

          driver.navigate.to url_for('formPage.html')

          expect(driver.title).to eq('staged false')
        end

        it 'fails the request when a handler raises, and raises it on the next command' do
          network.add_request_handler { |request| request.respond(content: mock('Never')) }
          network.add_request_handler { raise ArgumentError, 'handler failed' }

          # A poll sent just before the handler raised can still see the failure, so one more command is sent
          expect {
            fetched(url_for('formPage.html'))
            driver.execute_script('return window.fetched')
          }.to raise_error(ArgumentError, 'handler failed')
          expect(short_wait { driver.execute_script('return window.fetched') }).to eq('failed')
        end

        it 'applies a handler to the URLs its patterns match' do
          network.add_request_handler(url_patterns: [url_for('formPage.html'), {pathname: '/xhtmlTest.html'}],
                                      &:fail)

          statuses = %w[formPage.html xhtmlTest.html simpleTest.html].map { |page| fetched(url_for(page)) }

          expect(statuses).to eq(['failed', 'failed', 200])
        end

        it 'stops consulting a removed handler' do
          handle = network.add_request_handler(&:fail)
          network.remove_request_handler(handle)

          driver.navigate.to url_for('formPage.html')

          expect(driver.title).to eq('We Leave From Here')
        end

        it 'collects the body of a request for a handler that asks for it' do
          network.add_request_handler(url_patterns: {pathname: '/echo'}, collect_body: true) do |request|
            request.respond(content: request.body)
          end

          # Not execute_async_script: chromedriver holds BiDi commands, so the settle, while a classic command runs
          driver.execute_script(<<~JS)
            window.echoed = null;
            fetch('/echo', {method: 'POST', body: 'posted body'}).then(r => r.text()).then(t => { window.echoed = t; });
          JS

          expect(short_wait { driver.execute_script('return window.echoed') }).to eq('posted body')
        end

        it 'applies a handler to every window by default and to one window when given one' do
          original = driver.window_handle
          driver.switch_to.new_window(:tab)
          other = driver.window_handle
          network.add_request_handler(window_handle: other) { |request| request.respond(content: mock('Other')) }
          network.add_request_handler(url_patterns: {pathname: '/xhtmlTest.html'}) do |request|
            request.respond(content: mock('Every'))
          end

          driver.navigate.to url_for('formPage.html')
          expect(driver.title).to eq('Other')
          driver.navigate.to url_for('xhtmlTest.html')
          expect(driver.title).to eq('Every')

          driver.close
          driver.switch_to.window(original)
          driver.navigate.to url_for('formPage.html')
          expect(driver.title).to eq('We Leave From Here')
          driver.navigate.to url_for('xhtmlTest.html')
          expect(driver.title).to eq('Every')
        end

        context 'with user contexts' do
          let(:browser) { BiDi::Protocol::Browser.new(driver) }
          let(:user_contexts) { [] }

          after do
            driver.switch_to.window(driver.window_handles.first)
            user_contexts.each { |user_context| browser.remove_user_context(user_context: user_context) }
          end

          def create_user_context
            browser.create_user_context.user_context.tap { |user_context| user_contexts << user_context }
          end

          def title_in(user_context)
            tab = BiDi::Protocol::BrowsingContext.new(driver).create(type: :tab, user_context: user_context).context
            driver.switch_to.window(tab)
            driver.navigate.to url_for('formPage.html')
            driver.title
          end

          it 'applies a handler only to requests in its user context' do
            scoped = create_user_context
            network.add_request_handler(user_context: scoped) { |request| request.respond(content: mock('Scoped')) }

            driver.navigate.to url_for('formPage.html')

            expect(driver.title).to eq('We Leave From Here')
            expect(title_in(scoped)).to eq('Scoped')
          end

          it 'applies a handler to a tab opened in its user context after the handler was added' do
            scoped = create_user_context
            network.add_request_handler(user_context: scoped) { |request| request.respond(content: mock('Later')) }

            expect(title_in(scoped)).to eq('Later')
          end

          it 'keeps handlers scoped to different user contexts apart' do
            first = create_user_context
            second = create_user_context
            network.add_request_handler(user_context: first) { |request| request.respond(content: mock('First')) }
            network.add_request_handler(user_context: second) { |request| request.respond(content: mock('Second')) }

            expect([title_in(first), title_in(second)]).to eq(%w[First Second])
          end
        end

        it 'applies a window handler to the requests of a frame in it, with the frame as their context' do
          contexts = Queue.new
          window = driver.window_handle
          network.add_request_handler(window_handle: window, url_patterns: url_for('formPage.html')) do |request|
            contexts << request.original.context
          end

          driver.navigate.to url_for('iframes.html')

          tree = BiDi::Protocol::BrowsingContext.new(driver).get_tree(root: window)
          frame = tree.contexts.first.children.first.context
          expect(contexts.pop(timeout: 5)).to eq(frame)
          expect(frame).not_to eq(window)
        end

        it 'replaces a response body on submit',
           pending_if: {browser: :firefox, reason: 'https://github.com/w3c/webdriver-bidi/issues/747'} do
          network.add_response_handler(url_patterns: url_for('formPage.html')) do |response|
            response.submit(content: mock('Replaced'))
          end

          expect(fetched(url_for('formPage.html'), read: 'reply.text()')).to eq(mock('Replaced'))
        end

        # Chrome sends no handler's answer while a script command waits on the request, so the fetch is not awaited
        it 'lets a response no handler settles proceed with the changes staged' do
          network.add_response_handler { |response| response.add_header('X-Test', 'yes') }

          driver.execute_script('fetch(arguments[0]).then(reply => { window.staged = reply.headers.get("X-Test"); })',
                                url_for('formPage.html?staged'))

          expect(wait.until { driver.execute_script('return window.staged') }).to eq('yes')
        end

        it 'fails a response' do
          network.add_response_handler(&:fail)

          expect(fetched(url_for('formPage.html'))).to eq('failed')
        end
      end

      context 'with the request and response call shapes deprecated in favor of ADR 18279' do
        before { allow(WebDriver.logger).to receive(:deprecate) }

        it 'adds a request handler with attributes' do
          driver = local_driver(web_socket_url: true)
          network = driver.network
          network.add_request_handler do |request|
            request.method = 'GET'
            request.url = url_for('formPage.html')
            request.headers['foo'] = 'bar'
            request.headers['baz'] = 'qux'
            request.cookies({
                              name: 'test',
                              value: 'value4',
                              domain: 'example.com',
                              path: '/path',
                              size: 1234,
                              httpOnly: true,
                              secure: true,
                              sameSite: 'Strict',
                              expiry: 1234
                            })
            request.body = ({test: 'example'})
            request.continue
          end
          driver.navigate.to url_for('formPage.html')
          expect(driver.current_url).to eq(url_for('formPage.html'))
          expect(network.callbacks.count).to be 1
        end

        it 'adds a response handler with attributes' do
          driver = local_driver(web_socket_url: true)
          network = driver.network
          network.add_response_handler do |response|
            response.reason = 'OK'
            response.headers['foo'] = 'bar'
            response.credentials.username = 'foo'
            response.credentials.password = 'bar'
            response.cookies({
                               name: 'foo',
                               domain: 'localhost',
                               httpOnly: true,
                               expiry: '1_000_000',
                               maxAge: 1_000,
                               path: '/',
                               sameSite: 'none',
                               secure: false
                             })
            response.continue
          end
          driver.navigate.to url_for('formPage.html')
          expect(driver.current_url).to eq(url_for('formPage.html'))
          expect(network.callbacks.count).to be 1
        end

        it 'adds a response handler that provides a response',
           pending_if: {browser: :firefox,
                        reason: 'https://github.com/w3c/webdriver-bidi/issues/747'} do
          driver = local_driver(web_socket_url: true, timeouts: {page_load: 10_000})
          network = driver.network
          network.add_response_handler do |response|
            response.status = 200
            response.headers['foo'] = 'bar'
            response.body = '<html><head><title>Hello World!</title></head><body/></html>'
            response.provide_response
          end
          driver.navigate.to url_for('formPage.html')
          source = driver.page_source
          expect(source).not_to include('There should be a form here:')
          expect(source).to include('Hello World!')
        end
      end

      it 'runs a script that fetches through a request handler',
         pending_if: {browser: %i[chrome edge],
                      reason: 'ChromeDriver drops the reply: https://issues.chromium.org/issues/425906330'} do
        driver = local_driver(web_socket_url: true, timeouts: {script: 2000})
        driver.navigate.to url_for('formPage.html')
        driver.network.add_request_handler(&:submit)

        expect(driver.execute_script('return fetch(arguments[0]).then((response) => response.status)',
                                     url_for('xhtmlTest.html'))).to eq(200)
      end

      # https://issues.chromium.org/issues/425906330: ChromeDriver did not deliver the handler's reply while it waited
      context 'when a request handler intercepts a navigation' do
        def intercepting_driver(**opts)
          local_driver(web_socket_url: true, timeouts: {page_load: 10_000}, **opts)
        end

        it 'navigates to the page' do
          driver = intercepting_driver
          driver.navigate.to url_for('formPage.html')
          driver.network.add_request_handler(url_patterns: url_for('resultPage.html'), &:submit)
          driver.navigate.to url_for('resultPage.html')

          expect(driver.title).to eq('We Arrive Here')
        end

        it 'navigates while the previous page is still loading' do
          driver = intercepting_driver(page_load_strategy: :eager)
          driver.navigate.to url_for('slowImage?time=1')
          driver.network.add_request_handler(url_patterns: url_for('resultPage.html')) do |request|
            sleep 2
            request.submit
          end
          driver.navigate.to url_for('resultPage.html')

          expect(driver.title).to eq('We Arrive Here')
        end

        it 'lands on the page a clicked link goes to' do
          driver = intercepting_driver
          driver.navigate.to url_for('xhtmlTest.html')
          driver.network.add_request_handler(url_patterns: url_for('resultPage.html'), &:submit)
          driver.find_element(id: 'linkId').click

          expect(driver.title).to eq('We Arrive Here')
        end

        it 'navigates back and forward' do
          driver = intercepting_driver
          driver.navigate.to url_for('formPage.html')
          driver.navigate.to url_for('resultPage.html')
          driver.network.add_request_handler(&:submit)

          driver.navigate.back
          expect(driver.title).to eq('We Leave From Here')

          driver.navigate.forward
          expect(driver.title).to eq('We Arrive Here')
        end

        it 'refreshes the page' do
          driver = intercepting_driver
          driver.navigate.to url_for('resultPage.html')
          driver.network.add_request_handler(&:submit)
          driver.navigate.refresh

          expect(driver.title).to eq('We Arrive Here')
        end
      end
    end
  end
end
