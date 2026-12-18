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

        it 'passes arguments as execute_script passes them' do
          arguments = [nil, 1, 2**60, 'a', :b, [1, {c: 'd'}], driver.find_element(id: 'consoleLog')]

          expect(driver.script.execute('(...args) => args', *arguments))
            .to eq(driver.execute_script('return Array.from(arguments)', *arguments))
        end

        it 'refuses an element that is no longer on the page without running the script' do
          removed = driver.execute_script('const e = document.createElement("p"); document.body.append(e); return e')
          driver.execute_script('arguments[0].remove()', removed)

          [removed, [1, {a: removed}]].each do |argument|
            expect { driver.execute_script('window.ran = true', argument) }
              .to raise_error(Error::StaleElementReferenceError)
            expect { driver.script.execute('() => { window.ran = true }', argument) }
              .to raise_error(Error::StaleElementReferenceError)
          end
          expect(driver.script.execute('() => window.ran')).to be_nil
        end

        it 'refuses an element of a page that is gone' do
          element = driver.find_element(id: 'consoleLog')

          [-> { driver.navigate.refresh }, -> { driver.navigate.to url_for('formPage.html') }].each do |leave|
            leave.call
            expect { driver.script.execute('(el) => el', element) }.to raise_error(Error::StaleElementReferenceError)
          end
        end

        it 'passes the windows a script can reach as execute_script does' do
          driver.navigate.to url_for('iframes.html')
          window, frame = driver.script.execute('() => [window, window.frames[0]]')

          expect(driver.script.execute('(w, o) => w === window && o.f === window.frames[0]', window, {f: frame}))
            .to be(true)
          expect(driver.script.execute('(w) => w.window === w', window, sandbox: 'isolated')).to be(true)

          driver.switch_to.frame('iframe1')
          expect(driver.script.execute('(w) => w === window.parent', window)).to be(true)
        ensure
          driver.switch_to.default_content
        end

        it 'raises for a window a script cannot reach, as execute_script does' do
          original = driver.window_handle
          window = driver.script.execute('() => window')
          driver.switch_to.new_window(:tab)

          expect { driver.execute_script('return 1', window) }.to raise_error(Error::NoSuchWindowError)
          expect { driver.script.execute('() => 1', window) }.to raise_error(Error::NoSuchWindowError)
        ensure
          close_other_windows(original)
        end

        it 'raises for a window that is closed' do
          original = driver.window_handle
          driver.switch_to.new_window(:tab)
          driver.close

          expect { driver.script.execute('() => 1') }.to raise_error(Error::NoSuchWindowError)
        ensure
          driver.switch_to.window(original)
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

        it 'waits longer for a script than for other commands when the timeout allows it' do
          stub_const("#{WebSocketConnection}::RESPONSE_WAIT_TIMEOUT", 0.5)
          slow = '() => new Promise((resolve) => setTimeout(() => resolve(7), 1000))'

          expect(driver.script.execute(slow, timeout: 10)).to eq(7)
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

        it 'runs in a cross-origin frame switched to, and takes the window of a page that has one' do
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

          driver.switch_to.default_content
          window = driver.script.execute('() => window')
          expect(driver.script.execute('(w) => w === window', window)).to be(true)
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

        it 'invokes a pinned script on the pages loaded after it, and raises on the page loaded before' do
          driver.navigate.to log_page
          pinned << driver.script.pin('(el) => el.id.toUpperCase()')

          expect { driver.script.execute(pinned.last, driver.find_element(id: 'consoleLog')) }
            .to raise_error(Error::InvalidArgumentError, /not on this page/)
          driver.navigate.refresh
          expect(driver.script.execute(pinned.last, driver.find_element(id: 'consoleLog'))).to eq('CONSOLELOG')
          driver.navigate.to url_for('formPage.html')
          expect(driver.script.execute(pinned.last, driver.find_element(id: 'imageButton'))).to eq('IMAGEBUTTON')
        end

        it 'awaits what a pinned script returns, unless the timeout is 0' do
          pinned << driver.script.pin('(n) => n + 1') << driver.script.pin('async (n) => n + 1')
          driver.navigate.to log_page

          expect(driver.script.execute(pinned.last, 1)).to eq(2)
          expect { driver.script.execute(pinned.last, 1, timeout: 0) }.to raise_error(Error::ScriptTimeoutError)
          expect(driver.script.execute(pinned.first, 1, timeout: 0)).to eq(2)
        end

        it 'awaits a promise a pinned script returns from another frame' do
          pinned << driver.script.pin('() => window.frames[0].Promise.resolve(1)', run_on_load: false)
          driver.navigate.to url_for('iframes.html')

          2.times { expect(driver.script.execute(pinned.last)).to eq(1) }
        end

        it 'reads the page globals a pinned script names' do
          pinned << driver.script.pin('(value) => [value, handler, pinned] // the globals')
          driver.navigate.to log_page
          driver.execute_script('window.handler = 1; window.pinned = 2;')

          expect(driver.script.execute(pinned.last, 0)).to eq([0, 1, 2])
        end

        it 'runs a script that declares no parameter on each load, and again when executed' do
          pinned << driver.script.pin('() => (window.__pinnedRuns = (window.__pinnedRuns || 0) + 1)')
          driver.navigate.to log_page

          expect(driver.script.execute('() => window.__pinnedRuns')).to eq(1)
          expect(driver.script.execute(pinned.last)).to eq(2)
        end

        it 'runs a script that declares no parameter only when executed, when run_on_load is false' do
          pinned << driver.script.pin('() => (window.__calledRuns = (window.__calledRuns || 0) + 1)',
                                      run_on_load: false)
          driver.navigate.to log_page

          expect(driver.script.execute('() => window.__calledRuns')).to be_nil
          expect(driver.script.execute(pinned.last)).to eq(1)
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

        it 'reaches only the later loads of the window given, and raises in another window' do
          original = driver.window_handle
          pinned << driver.script.pin('(n) => n + 1', window_handle: original)
          driver.navigate.to log_page
          expect(driver.script.execute(pinned.last, 1)).to eq(2)

          driver.switch_to.new_window(:tab)
          driver.navigate.to log_page
          expect { driver.script.execute(pinned.last, 1) }.to raise_error(Error::InvalidArgumentError)
        ensure
          close_other_windows(original) if original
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
                            reason: 'Safari log entries have an empty source, so they fail validation'} do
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

        it 'gives an error a pinned script throws as a page loads to error handlers' do
          errors = []
          handles << [:javascript_error, driver.script.add_javascript_error_handler { |e| errors << e }]
          pinned = driver.script.pin('() => { throw new Error("pinned boom") }')

          driver.navigate.refresh

          wait.until { errors.any? }
          expect(errors.first).to have_attributes(message: 'Error: pinned boom', window_handle: driver.window_handle)
        ensure
          driver.script.unpin(pinned) if pinned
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

        # Handlers are called in the order they were added, so once one added last has every message, the others
        # have had theirs
        def every_message
          [].tap { |all| handles << [:console_message, driver.script.add_console_message_handler { |m| all << m }] }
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

        it 'runs the script once in a page that loads while the handler is added' do
          driver.navigate.to log_page
          before_send = driver.send(:bridge).connection.before_send
          # Sent after the script is registered for later loads, and before it runs in the pages loaded now
          reload = lambda do |command|
            next unless command[:method] == 'browsingContext.getTree'

            before_send.delete(reload)
            driver.navigate.refresh
          end
          before_send << reload

          handle = driver.script.add_event_handler('() => { window.starts = (window.starts || 0) + 1 }') { nil }

          expect(driver.script.execute('() => window.starts')).to eq(1)
        ensure
          before_send&.delete(reload)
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

        it 'gives the handler the elements added' do
          driver.navigate.to log_page
          mutations = Queue.new
          handle = driver.script.add_dom_mutation_handler(types: [:child_list]) { |m| mutations << m }

          driver.script.execute('() => document.body.append(Object.assign(document.createElement("p"), {id: "added"}))')

          mutation = mutations.pop(timeout: 5)
          expect(mutation.kind).to eq(:child_list)
          expect(mutation.added_elements).to eq([driver.find_element(id: 'added')])
        ensure
          driver.script.remove_dom_mutation_handler(handle) if handle
        end
      end
    end
  end
end
