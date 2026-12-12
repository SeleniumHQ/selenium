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
require File.expand_path('../../../../../lib/selenium/webdriver/bidi/protocol', __dir__)

module Selenium
  module WebDriver
    describe Script do
      let(:connection_class) do
        Class.new do
          attr_reader :sent, :replies

          def initialize
            @sent = []
            @replies = {}
            @ids = Hash.new(0)
          end

          def send_cmd(method:, params:)
            @sent << [method, params]
            reply = @replies.fetch(method) { default_reply(method) }
            reply = reply.call(params) if reply.respond_to?(:call)
            reply.key?('error') ? reply : {'result' => reply}
          end

          def event_receiver(&factory)
            @event_receiver ||= factory&.call
          end

          def emit(event, params)
            event_receiver.receive(event, params)
          end

          private

          def default_reply(method)
            case method
            when 'session.subscribe' then {'subscription' => "sub-#{@ids[method] += 1}"}
            when 'script.addPreloadScript' then {'script' => "preload-#{@ids[method] += 1}"}
            when 'script.callFunction'
              success('type' => 'array',
                      'value' => [{'type' => 'string', 'value' => 'success'}, {'type' => 'undefined'}])
            when 'browsingContext.getTree' then {'contexts' => [info('win-1', [info('frame-1', [])])]}
            else {}
            end
          end

          def success(result)
            {'type' => 'success', 'realm' => 'realm-1', 'result' => result}
          end

          def info(context, children)
            {'context' => context, 'children' => children, 'clientWindow' => 'cw', 'originalOpener' => nil,
             'url' => 'about:blank', 'userContext' => 'default'}
          end
        end
      end

      let(:bridge_class) do
        Class.new(Remote::Bridge) do
          include BiDi::Protocol::Domains

          attr_reader :connection, :context_tree
          attr_accessor :script_timeout, :current_context

          def initialize(connection)
            super(http_client: nil)
            @connection = connection
            @script_timeout = 30
            @current_context = 'win-1'
            windows = {'win-1' => 'win-1', 'frame-1' => 'win-1', 'win-2' => 'win-2'}
            user_contexts = {'win-1' => 'default', 'frame-1' => 'default', 'win-2' => 'uc-2'}
            tree = Struct.new(:windows, :user_contexts) do
              def top_level(context) = windows.fetch(context)
              def user_context(context) = user_contexts.fetch(context)
            end
            @context_tree = tree.new(windows, user_contexts)
          end
        end
      end

      let(:connection) { connection_class.new }
      let(:bridge) { bridge_class.new(connection) }
      let(:script) { described_class.new(bridge) }
      let(:received) { Queue.new }

      def take
        received.pop(timeout: 5) || raise('nothing arrived within 5 seconds')
      end

      def commands
        connection.sent.map(&:first)
      end

      def sent(method)
        connection.sent.select { |command, _| command == method }.map { |_, params, _| params }
      end

      def success(result)
        {'type' => 'success', 'realm' => 'realm-1', 'result' => result}
      end

      # What a declaration wrapped by Values#cloning returns
      def cloned_value(value, status = 'success')
        {'type' => 'array', 'value' => [{'type' => 'string', 'value' => status}, value]}
      end

      def cloned(result, status = 'success')
        success('type' => 'array', 'value' => [{'type' => 'string', 'value' => status}, result])
      end

      def exception(text)
        {'type' => 'exception', 'realm' => 'realm-1',
         'exceptionDetails' => {'columnNumber' => 0, 'lineNumber' => 0, 'text' => text,
                                'exception' => {'type' => 'error'}, 'stackTrace' => {'callFrames' => []}}}
      end

      it 'raises when the bridge has no BiDi connection' do
        expect { described_class.new(bridge_class.new(nil)) }.to raise_error(Error::WebDriverError)
      end

      describe '#execute' do
        it 'calls the function in the current window and awaits its result' do
          connection.replies['script.callFunction'] = cloned('type' => 'string', 'value' => 'Title')

          expect(script.execute('() => document.title')).to eq('Title')
          declaration = Script::Values.new(bridge).cloning('() => document.title')
          expect(sent('script.callFunction')).to eq(
            [{'functionDeclaration' => declaration, 'awaitPromise' => true,
              'target' => {'context' => 'win-1'}, 'arguments' => []}]
          )
        end

        it 'converts arguments and results as execute_script does' do
          connection.replies['script.callFunction'] =
            cloned('type' => 'node', 'sharedId' => 'el-2', 'value' => {'nodeType' => 1, 'childNodeCount' => 0})

          result = script.execute('(el, n) => el', Element.new(bridge, 'el-1'), 2)

          expect(result).to be_an(Element).and(have_attributes(ref: [:element, 'el-2']))
          expect(sent('script.callFunction').first['arguments']).to eq(
            [{'sharedId' => 'el-1'}, {'type' => 'number', 'value' => 2}]
          )
        end

        it 'runs in the frame switched to' do
          bridge.current_context = 'frame-1'

          script.execute('() => 1')

          expect(sent('script.callFunction').first['target']).to eq('context' => 'frame-1')
        end

        it 'runs in the window and sandbox given' do
          script.execute('() => 1', window_handle: 'win-2', sandbox: 'isolated')

          expect(sent('script.callFunction').first['target']).to eq('context' => 'win-2', 'sandbox' => 'isolated')
        end

        it 'wraps a function body so return and arguments work as in execute_script' do
          script.execute('return arguments[0]', 1, body: true)

          expect(sent('script.callFunction').first['functionDeclaration'])
            .to eq(Script::Values.new(bridge).cloning("function () {\nreturn arguments[0]\n}"))
        end

        it 'clones the result in the page, and raises the error execute_script raises for one it cannot clone' do
          errors = {'stale element reference' => Error::StaleElementReferenceError,
                    'detached shadow root' => Error::DetachedShadowRootError,
                    'javascript error' => Error::JavascriptError}

          errors.each do |status, error|
            connection.replies['script.callFunction'] = cloned({'type' => 'string', 'value' => 'gone'}, status)

            expect { script.execute('() => 1') }.to raise_error(error, /gone/)
          end
          expect(sent('script.callFunction').first['functionDeclaration']).to include('const clone =')
        end

        it 'raises what the script throws' do
          connection.replies['script.callFunction'] = exception('Error: boom')

          expect { script.execute('() => { throw new Error("boom") }') }
            .to raise_error(Error::JavascriptError, /Error: boom/)
        end

        def reply_after(seconds)
          lambda do |_|
            sleep seconds
            cloned('type' => 'number', 'value' => 1)
          end
        end

        it 'raises a script timeout when the result does not arrive within the session script timeout' do
          bridge.script_timeout = 0.1
          connection.replies['script.callFunction'] = reply_after(1)

          expect { script.execute('() => new Promise(() => {})') }
            .to raise_error(Error::ScriptTimeoutError, /within 0.1 seconds/)
        end

        it 'waits indefinitely when the session script timeout is null' do
          bridge.script_timeout = nil
          connection.replies['script.callFunction'] = reply_after(0.3)

          expect(script.execute('() => 1')).to eq(1)
        end

        it 'returns a result without awaiting a promise when the script timeout is 0' do
          bridge.script_timeout = 0
          connection.replies['script.callFunction'] = cloned('type' => 'number', 'value' => 1)

          expect(script.execute('() => 1')).to eq(1)
          expect(sent('script.callFunction').first['awaitPromise']).to be(false)
        end

        it 'raises a script timeout for a promise when the script timeout is 0' do
          connection.replies['script.callFunction'] = success('type' => 'promise')

          expect { script.execute('async () => 1', timeout: 0) }.to raise_error(Error::ScriptTimeoutError)
        end

        it 'waits for the timeout given instead of the session one' do
          bridge.script_timeout = 0.1
          connection.replies['script.callFunction'] = reply_after(0.3)

          expect(script.execute('() => 1', timeout: 2)).to eq(1)
          expect { script.execute('() => 1', timeout: 0.1) }.to raise_error(Error::ScriptTimeoutError)
        end
      end

      describe '#pin' do
        it 'adds a preload script that keeps the function, and runs it when it declares no parameter' do
          pinned = script.pin('(el) => el.offsetParent !== null')

          preload = sent('script.addPreloadScript').first
          expect(pinned).to be_a(Script::PinnedScript).and(be_pinned)
          expect(preload.keys).to eq(['functionDeclaration'])
          expect(preload['functionDeclaration']).to include('(el) => el.offsetParent !== null', pinned.key.to_json,
                                                            'if (pinned.length === 0) pinned();')
        end

        it 'compiles the script in the current window without running it, before pinning it' do
          script.pin('(el) => el.offsetParent !== null')

          check = sent('script.callFunction').first
          expect(commands.first(2)).to eq(%w[script.callFunction script.addPreloadScript])
          expect(check['functionDeclaration'])
            .to eq("function () { return; (\n(el) => el.offsetParent !== null\n); }")
          expect(check['target']).to eq('context' => 'win-1', 'sandbox' => 'selenium')
        end

        it 'compiles the script in the window it is limited to' do
          script.pin('() => 1', window_handle: 'win-2')

          expect(sent('script.callFunction').first['target']).to eq('context' => 'win-2', 'sandbox' => 'selenium')
        end

        it 'raises and pins nothing when the script does not compile' do
          connection.replies['script.callFunction'] = exception("SyntaxError: Unexpected token 'return'")

          expect { script.pin('return document.title') }.to raise_error(Error::JavascriptError, /SyntaxError/)
          expect(commands).not_to include('script.addPreloadScript')
        end

        it 'limits it to a window and keeps it in a sandbox' do
          script.pin('() => 1', window_handle: 'win-2', sandbox: 'isolated')

          expect(sent('script.addPreloadScript').first).to include('contexts' => ['win-2'], 'sandbox' => 'isolated')
        end

        it 'limits it to the windows of a user context' do
          script.pin('() => 1', user_context: 'uc-2')

          expect(sent('script.addPreloadScript').first).to include('userContexts' => ['uc-2'])
          expect(sent('script.addPreloadScript').first).not_to have_key('contexts')
        end

        it 'refuses a window handle and a user context together' do
          expect { script.pin('() => 1', window_handle: 'win-1', user_context: 'uc-2') }
            .to raise_error(ArgumentError, /not both/)
          expect(commands).to be_empty
        end

        it 'invokes a pinned script by handle without resending its source' do
          pinned = script.pin('(el) => el.offsetParent !== null')
          connection.replies['script.callFunction'] =
            cloned('type' => 'array', 'value' => [{'type' => 'boolean', 'value' => true},
                                                  {'type' => 'boolean', 'value' => false}])

          expect(script.execute(pinned, 1)).to be(false)

          invocation = sent('script.callFunction').last
          expect(invocation['functionDeclaration']).not_to include('offsetParent')
          expect(invocation['functionDeclaration']).to include(pinned.key.to_json)
          expect(invocation['arguments']).to eq([{'type' => 'number', 'value' => 1}])
        end

        it 'sends the source to a page the pinned script has not reached, then invokes it' do
          pinned = script.pin('(a) => a * 2', sandbox: 'isolated')
          replies = [cloned('type' => 'array', 'value' => [{'type' => 'boolean', 'value' => false}]),
                     cloned('type' => 'number', 'value' => 6)]
          connection.replies['script.callFunction'] = ->(_) { replies.shift }

          expect(script.execute(pinned, 3)).to eq(6)

          install = sent('script.callFunction').last
          expect(install['functionDeclaration']).to include('(a) => a * 2', 'return pinned(...args);')
          expect(install['functionDeclaration']).not_to include('pinned.length')
          expect(install['target']).to eq('context' => 'win-1', 'sandbox' => 'isolated')
        end

        it 'refuses body: and another sandbox for a pinned script' do
          pinned = script.pin('(a) => a', sandbox: 'isolated')

          expect { script.execute(pinned, body: true) }.to raise_error(ArgumentError, /body:/)
          expect { script.execute(pinned, sandbox: 'other') }.to raise_error(ArgumentError, /sandbox/)
        end

        it 'removes the preload script once when unpinned, and refuses to execute it after' do
          pinned = script.pin('(a) => a')

          script.unpin(pinned)
          script.unpin(pinned)

          expect(sent('script.removePreloadScript')).to eq([{'script' => 'preload-1'}])
          expect { script.execute(pinned) }.to raise_error(ArgumentError, /cannot be executed/)
        end
      end

      describe 'console and error handlers' do
        def source
          {'context' => 'frame-1', 'realm' => 'realm-1'}
        end

        def stack_trace
          {'callFrames' => [{'columnNumber' => 4, 'functionName' => 'createError', 'lineNumber' => 7,
                             'url' => 'http://a/page'}]}
        end

        def console_params
          {'type' => 'console', 'level' => 'info', 'text' => 'Hello', 'timestamp' => 1, 'source' => source,
           'stackTrace' => stack_trace, 'method' => 'log', 'args' => [{'type' => 'string', 'value' => 'Hello'}]}
        end

        def javascript_params
          {'type' => 'javascript', 'level' => 'error', 'text' => 'Error: Not working', 'timestamp' => 2,
           'source' => source, 'stackTrace' => stack_trace}
        end

        it 'subscribes each handler, limited to its window' do
          script.add_console_message_handler { nil }
          script.add_javascript_error_handler(window_handle: 'win-2') { nil }

          expect(sent('session.subscribe')).to eq([{'events' => ['log.entryAdded']},
                                                   {'events' => ['log.entryAdded'], 'contexts' => ['win-2']}])
        end

        it 'returns a distinct handle for each handler' do
          handles = [script.add_console_message_handler { nil }, script.add_javascript_error_handler { nil }]

          expect(handles.uniq.size).to eq(2)
        end

        it 'gives console handlers a console message naming the window of the frame it came from' do
          script.add_javascript_error_handler { |error| received << error }
          script.add_console_message_handler { |message| received << message }

          connection.emit('log.entryAdded', console_params)

          message = take
          expect(message).to be_a(Script::ConsoleMessage)
          expect(message).to have_attributes(level: 'info', text: 'Hello', type: 'console', arguments: ['Hello'],
                                             timestamp: 1, window_handle: 'win-1')
          expect(message.method).to eq('log')
          expect(message.method(:text)).to be_a(Method)
          expect(received.pop(timeout: 0.2)).to be_nil
        end

        it 'gives error handlers the message and stack trace' do
          script.add_console_message_handler { |message| received << message }
          script.add_javascript_error_handler { |error| received << error }

          connection.emit('log.entryAdded', javascript_params)

          error = take
          expect(error).to be_a(Script::JavaScriptError)
          expect(error).to have_attributes(message: 'Error: Not working', window_handle: 'win-1',
                                           stacktrace: 'at createError (http://a/page:7:4)')
          expect(received.pop(timeout: 0.2)).to be_nil
        end

        it 'keeps the fields of the old payloads, deprecated' do
          script.add_console_message_handler { |message| received << message }
          connection.emit('log.entryAdded', console_params)
          message = take

          expect { expect(message.args).to eq(console_params['args']) }.to have_deprecated(:script_payload)
          expect { expect(message.source).to eq(source) }.to have_deprecated(:script_payload)
          expect { expect(message.stack_trace).to eq(stack_trace) }.to have_deprecated(:script_payload)
        end

        it 'keeps the Struct readers of the old payloads, deprecated' do
          script.add_javascript_error_handler { |error| received << error }
          connection.emit('log.entryAdded', javascript_params)
          error = take

          old_entry = {level: 'error', text: 'Error: Not working', timestamp: 2, stack_trace: stack_trace,
                       type: 'javascript', source: source}
          expect { expect(error.to_h).to eq(old_entry) }.to have_deprecated(:script_payload)
          expect { expect(error.to_h { |key, value| [key.to_s, value] }).to include('text' => 'Error: Not working') }
            .to have_deprecated(:script_payload)
          expect { expect([error[:text], error['level'], error[2]]).to eq(['Error: Not working', 'error', 2]) }
            .to have_deprecated(:script_payload)
          expect { expect(error.each_pair.to_a).to eq(old_entry.to_a) }.to have_deprecated(:script_payload)
          expect { expect(error.values_at(0, 2)).to eq(['error', 2]) }.to have_deprecated(:script_payload)
          expect { expect((error in {level: 'error', type: 'javascript'})).to be(true) }
            .to have_deprecated(:script_payload)
        end

        it 'passes only the events of its window to a handler limited to one' do
          script.add_console_message_handler(window_handle: 'win-2') { |message| received << [:other, message.text] }
          script.add_console_message_handler(window_handle: 'win-1') { |message| received << [:own, message.text] }

          connection.emit('log.entryAdded', console_params)

          expect(take).to eq([:own, 'Hello'])
          expect(received.pop(timeout: 0.2)).to be_nil
        end

        it 'subscribes a handler limited to a user context, and passes it only the events of that user context' do
          script.add_console_message_handler(user_context: 'uc-2') { |message| received << [:other, message.text] }
          script.add_console_message_handler(user_context: 'default') { |message| received << [:own, message.text] }

          connection.emit('log.entryAdded', console_params)

          expect(sent('session.subscribe').first).to eq('events' => ['log.entryAdded'], 'userContexts' => ['uc-2'])
          expect(take).to eq([:own, 'Hello'])
          expect(received.pop(timeout: 0.2)).to be_nil
        end

        it 'cancels the subscription of a removed handler by id, and ignores it after' do
          handle = script.add_console_message_handler { |message| received << message }

          script.remove_console_message_handler(handle)
          script.remove_console_message_handler(handle)
          connection.emit('log.entryAdded', console_params)

          expect(sent('session.unsubscribe')).to eq([{'subscriptions' => ['sub-1']}])
          expect(received.pop(timeout: 0.2)).to be_nil
        end

        it 'removes a handler of the other log kind, deprecated, as the one remover it once was' do
          handle = script.add_javascript_error_handler { nil }

          expect { script.remove_console_message_handler(handle) }.to have_deprecated(:script_handler)
          expect(sent('session.unsubscribe')).to eq([{'subscriptions' => ['sub-1']}])
        end

        it 'refuses to remove a handler of another kind' do
          handle = script.add_event_handler('(emit) => emit(1)') { nil }

          expect { script.remove_console_message_handler(handle) }
            .to raise_error(ArgumentError, /remove it with Script#remove_event_handler/)
        end

        it 'logs what a handler raises, and still calls the others' do
          script.add_console_message_handler { raise Error::WebDriverError, 'boom' }
          script.add_console_message_handler { |message| expect(message.text).to eq('something else') }
          script.add_console_message_handler { |message| received << message.text }

          expect {
            connection.emit('log.entryAdded', console_params)
            expect(take).to eq('Hello')
          }.to have_error(:script, /console_message handler raised Selenium::WebDriver::Error::WebDriverError: boom/)
        end
      end

      describe '#add_event_handler' do
        def emitter
          '(emit) => emit(1)'
        end

        def channel
          sent('script.addPreloadScript').first['arguments'].first['value']['channel']
        end

        def message(data, context: 'frame-1')
          {'channel' => channel, 'data' => data, 'source' => {'realm' => 'realm-1', 'context' => context}}
        end

        it 'subscribes, re-arms the script on later loads, and runs it now in every window and frame' do
          script.add_event_handler(emitter) { nil }

          expect(commands).to eq(%w[session.subscribe script.addPreloadScript browsingContext.getTree
                                    script.callFunction script.callFunction])
          expect(sent('session.subscribe')).to eq([{'events' => ['script.message']}])
          argument = {'type' => 'channel', 'value' => {'channel' => channel}}
          expect(sent('script.addPreloadScript').first['arguments']).to eq([argument])
          expect(sent('browsingContext.getTree')).to eq([{}])
          expect(sent('script.callFunction').map { |call| call['target'] })
            .to eq([{'context' => 'win-1'}, {'context' => 'frame-1'}])
          expect(sent('script.callFunction').map { |call| call['arguments'] }).to all(eq([argument]))
        end

        it 'limits everything to the window and sandbox given' do
          script.add_event_handler(emitter, window_handle: 'win-1', sandbox: 'isolated') { nil }

          expect(sent('session.subscribe')).to eq([{'events' => ['script.message'], 'contexts' => ['win-1']}])
          expect(sent('script.addPreloadScript').first).to include('contexts' => ['win-1'], 'sandbox' => 'isolated')
          expect(sent('browsingContext.getTree')).to eq([{'root' => 'win-1'}])
          expect(sent('script.callFunction').map { |call| call['target'] })
            .to eq([{'context' => 'win-1', 'sandbox' => 'isolated'},
                    {'context' => 'frame-1', 'sandbox' => 'isolated'}])
        end

        it 'limits everything to the windows of the user context given' do
          window = lambda do |context, user_context, children = []|
            {'context' => context, 'children' => children, 'clientWindow' => 'cw', 'originalOpener' => nil,
             'url' => 'about:blank', 'userContext' => user_context}
          end
          connection.replies['browsingContext.getTree'] =
            {'contexts' => [window.call('win-1', 'default', [window.call('frame-1', 'default')]),
                            window.call('win-2', 'uc-2')]}

          script.add_event_handler(emitter, user_context: 'uc-2') { nil }

          expect(sent('session.subscribe')).to eq([{'events' => ['script.message'], 'userContexts' => ['uc-2']}])
          expect(sent('script.addPreloadScript').first).to include('userContexts' => ['uc-2'])
          expect(sent('script.callFunction').map { |call| call['target'] }).to eq([{'context' => 'win-2'}])
        end

        it 'starts the script once in a document that both the preload script and the run now reach' do
          script.add_event_handler(emitter) { nil }

          declaration = sent('script.addPreloadScript').first['functionDeclaration']
          expect(declaration).to include(emitter, "if (started.has(#{channel.to_json})) return;")
          expect(sent('script.callFunction').map { |call| call['functionDeclaration'] }).to all(eq(declaration))
        end

        it 'skips a frame that goes away before the script runs in it' do
          connection.replies['script.callFunction'] = lambda do |params|
            next success('type' => 'undefined') unless params['target']['context'] == 'frame-1'

            {'error' => 'no such frame', 'message' => 'frame-1 is gone'}
          end

          expect { script.add_event_handler(emitter) { nil } }.not_to raise_error
          expect(commands).not_to include('script.removePreloadScript', 'session.unsubscribe')
        end

        it 'runs only in the documents loaded now when not persistent' do
          script.add_event_handler(emitter, persistent: false) { nil }

          expect(commands).not_to include('script.addPreloadScript')
        end

        it 'gives the handler what was emitted, converted, and the window it came from' do
          script.add_event_handler(emitter) { |value, window_handle| received << [value, window_handle] }

          emitted = cloned_value({'type' => 'array', 'value' => [{'type' => 'number', 'value' => 1}]})
          connection.emit('script.message', message(emitted))

          expect(take).to eq([[1], 'win-1'])
        end

        it 'logs an emitted value execute_script could not return, without calling the handler' do
          script.add_event_handler(emitter) { |value| received << value }

          expect {
            refusal = cloned_value({'type' => 'string', 'value' => 'cyclic object value'}, 'javascript error')
            connection.emit('script.message', message(refusal))
            expect(received.pop(timeout: 0.5)).to be_nil
          }.to have_error(:script, /event handler raised Selenium::WebDriver::Error::JavascriptError: cyclic/)
        end

        it 'ignores the messages of other channels' do
          script.add_event_handler(emitter) { |value| received << value }

          connection.emit('script.message', message({'type' => 'number', 'value' => 1}).merge('channel' => 'other'))

          expect(received.pop(timeout: 0.2)).to be_nil
        end

        it 'unsubscribes, without running the script, when the browser refuses the preload script' do
          connection.replies['script.addPreloadScript'] = {'error' => 'invalid argument', 'message' => 'refused'}

          expect { script.add_event_handler(emitter) { nil } }.to raise_error(Error::InvalidArgumentError, /refused/)
          expect(sent('session.unsubscribe')).to eq([{'subscriptions' => ['sub-1']}])
          expect(commands).not_to include('script.callFunction')
        end

        it 'removes what it added when the script throws now' do
          connection.replies['script.callFunction'] = exception('Error: boom')

          expect { script.add_event_handler(emitter) { nil } }.to raise_error(Error::JavascriptError, /boom/)
          expect(sent('script.removePreloadScript')).to eq([{'script' => 'preload-1'}])
          expect(sent('session.unsubscribe')).to eq([{'subscriptions' => ['sub-1']}])
        end

        it 'stops later loads and the subscription when removed' do
          handle = script.add_event_handler(emitter) { |value| received << value }

          script.remove_event_handler(handle)
          connection.emit('script.message', message({'type' => 'number', 'value' => 1}))

          expect(sent('script.removePreloadScript')).to eq([{'script' => 'preload-1'}])
          expect(sent('session.unsubscribe')).to eq([{'subscriptions' => ['sub-1']}])
          expect(received.pop(timeout: 0.2)).to be_nil
        end
      end

      describe '#add_dom_mutation_handler' do
        def channel
          sent('script.addPreloadScript').first['arguments'].first['value']['channel']
        end

        def object(**fields)
          {'type' => 'object', 'value' => fields.map { |key, value| [key.to_s, value] }}
        end

        def element(id)
          {'type' => 'node', 'sharedId' => id, 'value' => {'nodeType' => 1, 'childNodeCount' => 0}}
        end

        def string(value)
          value.nil? ? {'type' => 'null'} : {'type' => 'string', 'value' => value}
        end

        def emit(data)
          connection.emit('script.message', 'channel' => channel, 'data' => data,
                                            'source' => {'realm' => 'realm-1', 'context' => 'win-1'})
        end

        it 'observes every kind of change by default, in the Selenium sandbox' do
          script.add_dom_mutation_handler { nil }

          preload = sent('script.addPreloadScript').first
          expect(preload['sandbox']).to eq('selenium')
          expect(preload['functionDeclaration'])
            .to include('function observeDomMutations', '(emit, ["attributes","child_list","character_data"])')
        end

        it 'observes only the kinds of change given' do
          script.add_dom_mutation_handler(types: [:attributes]) { nil }

          expect(sent('script.addPreloadScript').first['functionDeclaration'])
            .to include('(emit, ["attributes"])')
        end

        it 'refuses an unknown kind of change' do
          expect { script.add_dom_mutation_handler(types: [:style]) { nil } }.to raise_error(ArgumentError, /style/)
        end

        it 'gives the handler an attribute change' do
          script.add_dom_mutation_handler { |mutation| received << mutation }

          emit(object(kind: string('attributes'), element: element('el-1'), attributeName: string('class'),
                      oldValue: string(nil), newValue: string('shown')))

          mutation = take
          expect(mutation).to have_attributes(kind: :attributes, attribute_name: 'class', old_value: nil,
                                              new_value: 'shown', added_nodes: nil, window_handle: 'win-1')
          expect(mutation.element).to have_attributes(ref: [:element, 'el-1'])
        end

        it 'gives the handler no element for a change to the document itself' do
          script.add_dom_mutation_handler { |mutation| received << mutation }

          document = {'type' => 'node', 'sharedId' => 'doc-1', 'value' => {'nodeType' => 9, 'childNodeCount' => 1}}
          emit(object(kind: string('child_list'), element: document,
                      addedNodes: {'type' => 'array', 'value' => [element('el-2')]},
                      removedNodes: {'type' => 'array', 'value' => []}))

          expect(take).to have_attributes(kind: :child_list, element: nil)
        end

        it 'gives the handler the elements a child list change added and removed, leaving out other nodes' do
          script.add_dom_mutation_handler { |mutation| received << mutation }

          text = {'type' => 'node', 'sharedId' => 'text-1',
                  'value' => {'nodeType' => 3, 'childNodeCount' => 0, 'nodeValue' => 'hi'}}
          emit(object(kind: string('child_list'), element: element('el-1'),
                      addedNodes: {'type' => 'array', 'value' => [text, element('el-2')]},
                      removedNodes: {'type' => 'array', 'value' => [text]}))

          mutation = take
          expect(mutation).to have_attributes(kind: :child_list, attribute_name: nil, removed_nodes: [])
          expect(mutation.added_nodes.map { |node| node.ref.last }).to eq(['el-2'])
        end

        it 'is removed only as a DOM mutation handler' do
          handle = script.add_dom_mutation_handler { nil }

          expect { script.remove_event_handler(handle) }.to raise_error(ArgumentError, /dom_mutation/)
          script.remove_dom_mutation_handler(handle)
          expect(sent('script.removePreloadScript')).to eq([{'script' => 'preload-1'}])
        end
      end
    end
  end
end
