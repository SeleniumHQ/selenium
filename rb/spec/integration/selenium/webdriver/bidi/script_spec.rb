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

require_relative '../spec_helper'

module Selenium
  module WebDriver
    describe Script, skip_unless: {bidi: true, reason: 'only executed when bidi is enabled'} do
      let(:log_page) { url_for('bidi/logEntryAdded.html') }

      def in_new_user_context
        browser = BiDi::Protocol::Browser.new(driver)
        user_context = browser.create_user_context.user_context
        tab = BiDi::Protocol::BrowsingContext.new(driver).create(type: :tab, user_context: user_context).context
        original = driver.window_handle
        yield user_context, tab
      ensure
        driver.switch_to.window(original) if original
        browser.remove_user_context(user_context: user_context) if user_context
      end

      def close_other_windows(original)
        (driver.window_handles - [original]).each do |handle|
          driver.switch_to.window(handle)
          driver.close
        end
        driver.switch_to.window(original)
      end

      it 'errors when bidi not enabled' do
        driver = local_driver(web_socket_url: false)
        msg = /BiDi must be enabled by setting #web_socket_url to true in options class/
        expect { driver.script }.to raise_error(WebDriver::Error::WebDriverError, msg)
      end

      describe '#execute' do
        before { driver.navigate.to log_page }

        it 'returns the result of a function' do
          expect(driver.script.execute('(a, b) => a + b', 1, 2)).to eq(3)
        end

        it 'reads the page globals a script names, and runs a script ending in a comment' do
          driver.execute_script('window.result = 1; window.declaration = 2; window.clone = 3;')

          expect(driver.script.execute('() => [result, declaration, clone] // the globals')).to eq([1, 2, 3])
        end

        it 'passes and returns elements' do
          button = driver.find_element(id: 'consoleLog')

          expect(driver.script.execute('(el) => el.id', button)).to eq('consoleLog')
          expect(driver.script.execute('() => document.getElementById("consoleLog")')).to eq(button)
        end

        it 'returns what execute_script returns' do
          driver.navigate.to url_for('iframes.html')
          expressions = [
            'null', 'undefined', 'true', '"a"', '1.5', '2 ** 60', 'NaN', 'Infinity', '-0', '[1, [2, {a: 3}]]',
            'document.getElementById("iframe1")', '[document.body, document.body]',
            'document.querySelectorAll("iframe")', 'document.getElementsByTagName("iframe")',
            'new Map([["a", 1]])', 'new Set([1])', '10n', 'Symbol("s")', '(() => 1)', '/a/g', 'new Error("e")',
            'window', 'window.frames[0]', '(() => { const o = {a: 1}; return [o, o] })()', 'Promise.resolve(1)',
            '({then: (resolve) => resolve(4)})', '({toJSON: () => 5})', '(function () { return arguments })(1, 2)',
            'Object.create({inherited: 1})'
          ]

          expressions.each do |expression|
            expect(driver.script.execute("() => #{expression}")).to eq(driver.execute_script("return #{expression}"))
          end
        end

        it 'raises what execute_script raises for a result it cannot return' do
          errors = {
            '(() => { const o = {}; o.self = o; return o })()' => Error::JavascriptError,
            'document.createElement("div")' => Error::StaleElementReferenceError,
            'document.createElement("div").attachShadow({mode: "open"})' => Error::DetachedShadowRootError
          }

          errors.each do |expression, error|
            expect { driver.execute_script("return #{expression}") }.to raise_error(error)
            expect { driver.script.execute("() => #{expression}") }.to raise_error(error)
          end
        end

        it 'follows the JSON clone of the WebDriver spec where drivers return different results' do
          expect(driver.script.execute('() => [new Date(0), new Uint8Array([1, 2]), new String("ab")]'))
            .to eq([{}, {'0' => 1, '1' => 2}, {'0' => 'a', '1' => 'b'}])
        end

        it 'passes arguments as execute_script passes them' do
          arguments = [nil, 1, 2**60, 'a', :b, [1, {c: 'd'}], driver.find_element(id: 'consoleLog')]

          expect(driver.script.execute('(...args) => args', *arguments))
            .to eq(driver.execute_script('return Array.from(arguments)', *arguments))
        end

        it 'awaits a promise' do
          expect(driver.script.execute('() => new Promise((resolve) => setTimeout(() => resolve(7), 10))')).to eq(7)
        end

        it 'takes an execute_script body' do
          expect(driver.script.execute('return arguments[0] * 2', 21, body: true)).to eq(42)
        end

        it 'raises what the script throws' do
          expect { driver.script.execute('() => { throw new Error("boom") }') }
            .to raise_error(Error::JavascriptError, /boom/)
        end

        it 'raises a script timeout when the result does not arrive in time' do
          expect { driver.script.execute('() => new Promise(() => {})', timeout: 1) }
            .to raise_error(Error::ScriptTimeoutError)
        end

        it 'returns a result, but times out a promise, when the timeout is 0' do
          expect(driver.script.execute('() => 1', timeout: 0)).to eq(1)
          expect { driver.script.execute('async () => 1', timeout: 0) }.to raise_error(Error::ScriptTimeoutError)
        end

        it 'keeps a sandbox apart from the page globals' do
          driver.script.execute('() => { window.probe = "page" }')

          expect(driver.script.execute('() => window.probe', sandbox: 'isolated')).to be_nil
          expect(driver.script.execute('() => document.title', sandbox: 'isolated'))
            .to eq(driver.script.execute('() => document.title'))
        end

        it 'runs in the window given' do
          original = driver.window_handle
          driver.switch_to.new_window(:tab)
          driver.navigate.to url_for('blank.html')

          expect(driver.script.execute('() => location.href', window_handle: original)).to eq(log_page)
        ensure
          close_other_windows(original)
        end

        it 'runs in a cross-origin frame switched to' do
          driver.navigate.to url_for('blank.html')
          other = url_for('formPage.html').sub('localhost', '127.0.0.1')
          driver.execute_script(<<~JS, other)
            const frame = document.createElement('iframe');
            frame.id = 'other';
            frame.src = arguments[0];
            document.body.appendChild(frame);
          JS

          driver.switch_to.frame('other')
          wait.until { driver.script.execute('() => document.readyState') == 'complete' }
          expect(driver.script.execute('() => location.href')).to eq(other)
        ensure
          driver.switch_to.default_content
        end

        it 'runs in the window after a navigation from a frame' do
          driver.navigate.to url_for('blank.html')
          driver.navigate.to url_for('iframes.html')
          driver.switch_to.frame('iframe1')

          driver.navigate.refresh
          expect(driver.script.execute('() => location.href')).to eq(url_for('iframes.html'))

          driver.switch_to.frame('iframe1')
          driver.navigate.back
          expect(driver.script.execute('() => location.href')).to eq(url_for('blank.html'))
        end

        it 'runs in the frame switched to when the page replaces how frames are found' do
          driver.navigate.to url_for('iframes.html')
          driver.execute_script(<<~JS)
            Object.defineProperty(HTMLIFrameElement.prototype, 'contentWindow', {get() { return window; }});
            Object.defineProperty(window, 'frames', {value: [window]});
          JS

          driver.switch_to.frame('iframe1')
          expect(driver.script.execute('() => location.href')).to eq(url_for('formPage.html'))

          driver.switch_to.default_content
          driver.switch_to.frame(0)
          expect(driver.script.execute('() => location.href')).to eq(url_for('formPage.html'))
        ensure
          driver.switch_to.default_content
        end

        it 'runs in the frame switched to, until switched back' do
          driver.navigate.to url_for('iframes.html')

          driver.switch_to.frame('iframe1')
          expect(driver.script.execute('() => location.href')).to eq(url_for('formPage.html'))

          driver.switch_to.parent_frame
          expect(driver.script.execute('() => location.href')).to eq(url_for('iframes.html'))

          driver.switch_to.frame(0)
          driver.switch_to.default_content
          expect(driver.script.execute('() => location.href')).to eq(url_for('iframes.html'))
        ensure
          driver.switch_to.default_content
        end
      end

      describe '#pin' do
        let(:pinned) { [] }

        after { pinned.each { |script| driver.script.unpin(script) } }

        it 'invokes a pinned script on the page already loaded, and on later ones' do
          driver.navigate.to log_page
          pinned << driver.script.pin('(el) => el.id.toUpperCase()')

          expect(driver.script.execute(pinned.last, driver.find_element(id: 'consoleLog'))).to eq('CONSOLELOG')
          driver.navigate.to url_for('formPage.html')
          expect(driver.script.execute(pinned.last, driver.find_element(id: 'imageButton'))).to eq('IMAGEBUTTON')
        end

        it 'awaits what a pinned script returns, unless the timeout is 0' do
          driver.navigate.to log_page
          pinned << driver.script.pin('(n) => n + 1') << driver.script.pin('async (n) => n + 1')

          expect(driver.script.execute(pinned.last, 1)).to eq(2)
          expect { driver.script.execute(pinned.last, 1, timeout: 0) }.to raise_error(Error::ScriptTimeoutError)
          expect(driver.script.execute(pinned.first, 1, timeout: 0)).to eq(2)
        end

        it 'awaits a promise a pinned script returns from another frame' do
          driver.navigate.to url_for('iframes.html')
          pinned << driver.script.pin('() => window.frames[0].Promise.resolve(1)')

          2.times { expect(driver.script.execute(pinned.last)).to eq(1) }
        end

        it 'reads the page globals a pinned script names' do
          driver.navigate.to log_page
          driver.execute_script('window.handler = 1; window.pinned = 2;')
          pinned << driver.script.pin('(value) => [value, handler, pinned] // the globals')

          expect(driver.script.execute(pinned.last, 0)).to eq([0, 1, 2])
        end

        it 'runs a script that declares no parameter on each load, and again when executed' do
          pinned << driver.script.pin('() => (window.__pinnedRuns = (window.__pinnedRuns || 0) + 1)')
          driver.navigate.to log_page

          expect(driver.script.execute('() => window.__pinnedRuns')).to eq(1)
          expect(driver.script.execute(pinned.last)).to eq(2)
        end

        it 'keeps a pinned script in its sandbox' do
          pinned << driver.script.pin('() => { window.pinnedProbe = true }', sandbox: 'isolated')
          driver.navigate.to log_page

          expect(driver.script.execute('() => window.pinnedProbe')).to be_nil
          expect(driver.script.execute('() => window.pinnedProbe', sandbox: 'isolated')).to be(true)
        end

        it 'refuses a script that does not compile, without pinning it' do
          driver.navigate.to log_page

          expect { driver.script.pin('return document.title') }.to raise_error(Error::JavascriptError, /SyntaxError/)
        end

        it 'does not run a script while checking that it compiles' do
          driver.navigate.to log_page
          pinned << driver.script.pin('(window.pinCheckRan = true) && ((el) => el)')

          expect(driver.script.execute('() => window.pinCheckRan')).to be_nil
          expect(driver.script.execute('() => window.pinCheckRan', sandbox: 'selenium')).to be_nil
        end

        it 'reaches only the later loads of the windows of the user context given' do
          in_new_user_context do |user_context, tab|
            pinned << driver.script.pin('() => { window.userContextProbe = true }', user_context: user_context)

            driver.navigate.to log_page
            expect(driver.script.execute('() => window.userContextProbe')).to be_nil

            driver.switch_to.window(tab)
            driver.navigate.to log_page
            expect(driver.script.execute('() => window.userContextProbe')).to be(true)
          end
        end

        it 'stops reaching later pages once unpinned' do
          script = driver.script.pin('() => { window.unpinnedProbe = true }')
          driver.script.unpin(script)
          driver.navigate.to log_page

          expect(driver.script.execute('() => window.unpinnedProbe')).to be_nil
        end
      end

      describe 'console and error handlers',
               pending_if: {browser_family: :safari,
                            reason: 'Safari does not deliver BiDi log entries for console messages'} do
        let(:handles) { [] }

        before { driver.navigate.to log_page }

        after do
          handles.each do |kind, handle|
            driver.script.public_send(:"remove_#{kind}_handler", handle)
          end
        end

        it 'gives console messages to console handlers only' do
          messages = []
          handles << [:console_message, driver.script.add_console_message_handler { |m| messages << m }]

          driver.find_element(id: 'jsException').click
          driver.find_element(id: 'consoleLog').click

          wait.until { messages.any? }
          expect(messages.size).to eq(1)
          expect(messages.first).to have_attributes(level: 'info', text: 'Hello, world!', type: 'console',
                                                    arguments: ['Hello, world!'], timestamp: an_instance_of(Integer),
                                                    window_handle: driver.window_handle)
          expect(messages.first.method).to eq('log')
        end

        it 'gives uncaught errors to error handlers only' do
          errors = []
          handles << [:javascript_error, driver.script.add_javascript_error_handler { |e| errors << e }]

          driver.find_element(id: 'consoleLog').click
          driver.find_element(id: 'jsException').click

          wait.until { errors.any? }
          expect(errors.size).to eq(1)
          expect(errors.first).to have_attributes(message: 'Error: Not working', window_handle: driver.window_handle)
          expect(errors.first.stacktrace).to include('createError')
        end

        it 'stops calling a removed handler' do
          messages = []
          removed = driver.script.add_console_message_handler { |m| messages << [:removed, m.text] }
          kept = driver.script.add_console_message_handler { |m| messages << [:kept, m.text] }
          handles << [:console_message, kept]

          driver.find_element(id: 'consoleLog').click
          wait.until { messages.size > 1 }
          driver.script.remove_console_message_handler(removed)
          driver.find_element(id: 'consoleLog').click

          wait.until { messages.size > 2 }
          expect(messages.map(&:first)).to eq(%i[removed kept kept]).or eq(%i[kept removed kept])
        end

        it 'keeps another subscription to log entries when its last handler is removed' do
          log = BiDi::Protocol::Log.new(driver)
          session = BiDi::Protocol::Session.new(driver)
          entries = []
          listener = log.add_entry_added_listener { |entry| entries << entry }
          subscription = session.subscribe(events: ['log.entryAdded']).subscription

          driver.script.remove_console_message_handler(driver.script.add_console_message_handler { |_m| nil })
          driver.find_element(id: 'consoleLog').click

          expect { wait.until { entries.any? } }.not_to raise_error
        ensure
          log&.remove_listener(listener) if listener
          session&.unsubscribe(subscriptions: [subscription]) if subscription
        end

        # Handlers are called in the order they were added, so once one added last has every message, the others
        # have had theirs
        def every_message
          [].tap { |all| handles << [:console_message, driver.script.add_console_message_handler { |m| all << m }] }
        end

        it 'gives a handler limited to a user context only the messages of its windows' do
          messages = []
          in_new_user_context do |user_context, tab|
            handles << [:console_message,
                        driver.script.add_console_message_handler(user_context: user_context) { |m| messages << m }]
            all = every_message

            driver.find_element(id: 'consoleLog').click
            driver.switch_to.window(tab)
            driver.navigate.to log_page
            driver.find_element(id: 'consoleLog').click

            wait.until { all.size == 2 }
            expect(messages.map(&:window_handle)).to eq([tab])
          end
        end

        it 'gives a handler limited to a window only that window\'s messages' do
          messages = []
          original = driver.window_handle
          handles << [:console_message,
                      driver.script.add_console_message_handler(window_handle: original) { |m| messages << m }]
          all = every_message

          driver.switch_to.new_window(:tab)
          driver.navigate.to log_page
          driver.find_element(id: 'consoleLog').click
          driver.switch_to.window(original)
          driver.find_element(id: 'consoleLog').click

          wait.until { all.size == 2 }
          expect(messages.map(&:window_handle)).to eq([original])
        ensure
          close_other_windows(original)
        end
      end

      describe '#add_event_handler' do
        it 'gives the handler what the page emits, on the page loaded now and on later ones' do
          driver.navigate.to log_page
          events = Queue.new
          handle = driver.script.add_event_handler(
            "(emit) => document.addEventListener('click', (e) => emit(e.target))"
          ) { |target, window_handle| events << [target, window_handle] }

          driver.find_element(id: 'consoleLog').click
          target, window_handle = events.pop(timeout: 5)
          expect(target).to eq(driver.find_element(id: 'consoleLog'))
          expect(window_handle).to eq(driver.window_handle)

          driver.navigate.to url_for('formPage.html')
          driver.find_element(id: 'checky').click
          expect(events.pop(timeout: 5)&.first).to eq(driver.find_element(id: 'checky'))
        ensure
          driver.script.remove_event_handler(handle) if handle
        end

        it 'gives the handler what execute_script would return for an emitted value' do
          driver.navigate.to log_page
          events = Queue.new
          handle = driver.script.add_event_handler(
            '(emit) => { emit(new Uint8Array([1, 2])); emit({toJSON: () => "custom"}); }'
          ) { |value| events << value }

          expect([events.pop(timeout: 5), events.pop(timeout: 5)]).to eq([{'0' => 1, '1' => 2}, 'custom'])
        ensure
          driver.script.remove_event_handler(handle) if handle
        end
      end

      describe '#add_dom_mutation_handler' do
        it 'gives the handler attribute changes' do
          driver.navigate.to log_page
          mutations = Queue.new
          handle = driver.script.add_dom_mutation_handler(types: [:attributes]) { |m| mutations << m }

          driver.script.execute('() => document.getElementById("consoleLog").setAttribute("data-state", "on")')

          mutation = mutations.pop(timeout: 5)
          expect(mutation).to have_attributes(kind: :attributes, attribute_name: 'data-state', old_value: nil,
                                              new_value: 'on', window_handle: driver.window_handle)
          expect(mutation.element).to eq(driver.find_element(id: 'consoleLog'))
        ensure
          driver.script.remove_dom_mutation_handler(handle) if handle
        end

        it 'gives the handler the new value of a namespaced attribute' do
          driver.navigate.to log_page
          mutations = Queue.new
          handle = driver.script.add_dom_mutation_handler(types: [:attributes]) { |m| mutations << m }

          driver.script.execute(<<~JS)
            () => {
              const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
              use.setAttribute('href', '#plain');
              document.body.appendChild(use).setAttributeNS('http://www.w3.org/1999/xlink', 'xlink:href', '#linked');
            }
          JS

          expect(mutations.pop(timeout: 5)).to have_attributes(attribute_name: 'href', new_value: '#linked')
        ensure
          driver.script.remove_dom_mutation_handler(handle) if handle
        end

        it 'gives the handler the elements added' do
          driver.navigate.to log_page
          mutations = Queue.new
          handle = driver.script.add_dom_mutation_handler(types: [:child_list]) { |m| mutations << m }

          driver.script.execute('() => document.body.append(Object.assign(document.createElement("p"), {id: "added"}))')

          mutation = mutations.pop(timeout: 5)
          expect(mutation.kind).to eq(:child_list)
          expect(mutation.added_nodes).to eq([driver.find_element(id: 'added')])
        ensure
          driver.script.remove_dom_mutation_handler(handle) if handle
        end
      end
    end
  end
end
