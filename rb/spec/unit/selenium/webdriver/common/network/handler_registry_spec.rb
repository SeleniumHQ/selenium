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

require File.expand_path('../../spec_helper', __dir__)
require_relative 'network_spec_support'

module Selenium
  module WebDriver
    describe Network::HandlerRegistry do
      include NetworkSpecSupport

      subject(:registry) { described_class.new(bridge, :auth_required, Network::AuthenticationChallenge) }

      let(:connection) { NetworkSpecSupport::RecordingConnection.new }
      let(:bridge) { NetworkSpecSupport::RecordingBridge.over(connection) }
      let(:errors) { bridge.listener_errors }
      let(:log) { Queue.new }

      def logging(name)
        proc { |event| log << [name, event.url] }
      end

      def add(handler = proc {}, **)
        registry.add(handler, **)
      end

      def emit_challenge(**)
        connection.emit('network.authRequired', auth_required(**))
      end

      # The error is stored, and so logged, before the answer that follows it is sent
      def emit_failing_challenge(answers: 1, **)
        expect {
          emit_challenge(**)
          answered(count: answers)
        }.to have_error(:listener_error)
      end

      def answered(count: 1)
        connection.await('network.continueWithAuth', count: count).map { |payload| payload[:params] }
      end

      def drain(queue)
        Array.new(queue.size) { queue.pop }
      end

      describe '#add' do
        it 'subscribes when it gets its first handler, then adds an intercept for each handler' do
          add
          add(url_patterns: 'https://example.com/')

          expect(connection.sent.map { |payload| payload[:method] })
            .to eq(%w[session.subscribe network.addIntercept network.addIntercept])
          expect(connection.sent('session.subscribe').first[:params]).to eq('events' => ['network.authRequired'])
          expect(connection.sent('network.addIntercept').map { |payload| payload[:params] })
            .to eq([{'phases' => ['authRequired']},
                    {'phases' => ['authRequired'],
                     'urlPatterns' => [{'type' => 'string', 'pattern' => 'https://example.com/'}]}])
        end

        it 'limits the intercept to a window' do
          add(window_handle: 'window-2')

          expect(connection.sent('network.addIntercept').first[:params])
            .to eq('phases' => ['authRequired'], 'contexts' => ['window-2'])
        end

        it 'refuses a window and a user context together before sending anything' do
          expect { add(window_handle: 'window-2', user_context: 'context-1') }
            .to raise_error(ArgumentError, /not both/)
          expect(connection.sent).to be_empty
        end

        it 'refuses an invalid URL pattern before sending anything' do
          expect { add(url_patterns: 'https://*.example.com/') }.to raise_error(ArgumentError, /reserves/)
          expect(connection.sent).to be_empty
        end

        it 'requires a block' do
          expect { add(nil) }.to raise_error(ArgumentError, /block/)
        end

        it 'unsubscribes again when the first intercept is refused' do
          connection.errors['network.addIntercept'] = 'invalid argument'

          expect { add }.to raise_error(Error::InvalidArgumentError)
          expect(connection.sent('session.unsubscribe').first[:params]).to eq('subscriptions' => ['subscription-1'])
        end
      end

      describe '#remove' do
        it 'removes the intercept, and unsubscribes by id when no handler is left' do
          first = add
          second = add
          intercepts = [registry.intercept(first), registry.intercept(second)]

          registry.remove(first)
          expect(connection.sent('session.unsubscribe')).to be_empty

          registry.remove(second)
          expect(connection.sent('network.removeIntercept').map { |payload| payload[:params] })
            .to eq(intercepts.map { |intercept| {'intercept' => intercept} })
          expect(connection.sent('session.unsubscribe').map { |payload| payload[:params] })
            .to eq([{'subscriptions' => ['subscription-1']}])
        end

        it 'stays subscribed when the browser gave no subscription id, as Safari does' do
          connection.results['session.subscribe'] = {}

          registry.remove(add)
          add

          expect(connection.sent('session.unsubscribe')).to be_empty
          expect(connection.sent('session.subscribe').size).to eq(1)
        end

        it 'subscribes again when it gets a handler after emptying' do
          registry.remove(add)
          add

          expect(connection.sent('session.subscribe').size).to eq(2)
        end

        it 'does nothing for a handle already removed, or one it never returned' do
          handle = add
          registry.remove(handle)

          expect { registry.remove(handle) }.not_to(change { connection.sent.size })
          expect { registry.remove(Object.new) }.not_to(change { connection.sent.size })
        end
      end

      describe '#clear' do
        it 'removes every handler' do
          add
          add

          registry.clear

          expect(registry.handles).to be_empty
          expect(connection.sent('network.removeIntercept').size).to eq(2)
        end
      end

      context 'when a challenge arrives' do
        it 'consults the handler added last first' do
          first = add(logging(:first))
          second = add(logging(:second))

          emit_challenge(intercepts: [registry.intercept(first), registry.intercept(second)])
          answered

          expect(drain(log).map(&:first)).to eq(%i[second first])
        end

        it 'stops at the first handler to answer the challenge' do
          first = add(logging(:first))
          second = add(proc(&:cancel))

          emit_challenge(intercepts: [registry.intercept(first), registry.intercept(second)])

          expect(answered).to eq([{'request' => 'request-1', 'action' => 'cancel'}])
          expect(log).to be_empty
        end

        it 'answers with the credentials a handler gives' do
          handle = add(proc { |challenge| challenge.authenticate(username: 'user', password: 'pass') })

          emit_challenge(intercepts: [registry.intercept(handle)])

          expect(answered.first)
            .to eq('request' => 'request-1', 'action' => 'provideCredentials',
                   'credentials' => {'type' => 'password', 'username' => 'user', 'password' => 'pass'})
        end

        it 'leaves a challenge no handler answers to the browser' do
          handle = add(logging(:first))

          emit_challenge(intercepts: [registry.intercept(handle)])

          expect(answered).to eq([{'request' => 'request-1', 'action' => 'default'}])
          expect { errors.check }.not_to raise_error
        end

        it 'consults only the handlers whose intercepts blocked the event' do
          first = add(logging(:first))
          add(logging(:second))

          emit_challenge(intercepts: [registry.intercept(first)])
          answered

          expect(drain(log).map(&:first)).to eq([:first])
        end

        it 'ignores an event that is not blocked' do
          handle = add(logging(:first))

          emit_challenge(blocked: false, intercepts: [registry.intercept(handle)])
          emit_challenge(id: 'request-2', intercepts: [registry.intercept(handle)])
          answered

          expect(connection.sent('network.continueWithAuth').map { |payload| payload[:params]['request'] })
            .to eq(['request-2'])
        end

        it 'leaves to the browser a challenge none of its handlers applies to' do
          handle = add(logging(:first))
          intercept = registry.intercept(handle)
          add
          registry.remove(handle)

          emit_challenge(intercepts: [intercept])

          expect(answered).to eq([{'request' => 'request-1', 'action' => 'default'}])
          expect(log).to be_empty
        end

        it 'consults a handler scoped to a user context only for events in it' do
          handle = add(logging(:scoped), user_context: 'context-1')

          emit_challenge(user_context: 'default', intercepts: [registry.intercept(handle)])
          emit_challenge(id: 'request-2', user_context: 'context-1', url: 'https://example.com/in',
                         intercepts: [registry.intercept(handle)])
          answered(count: 2)

          expect(drain(log)).to eq([[:scoped, 'https://example.com/in']])
        end

        it 'cancels the challenge and stores the error when a handler raises, consulting no further handler' do
          first = add(logging(:first))
          second = add(proc { raise ArgumentError, 'boom' })

          emit_failing_challenge(intercepts: [registry.intercept(first), registry.intercept(second)])

          expect(answered).to eq([{'request' => 'request-1', 'action' => 'cancel'}])
          expect(log).to be_empty
          expect { errors.check }.to raise_error(ArgumentError, 'boom')
        end

        it 'cancels the challenge when a handler raises outside StandardError, as a failed assertion does' do
          handle = add(proc { raise Exception, 'assertion' }) # rubocop:disable Lint/RaiseException

          emit_failing_challenge(intercepts: [registry.intercept(handle)])

          expect { errors.check }.to raise_error(Exception, 'assertion')
        end

        it 'cancels the challenge and stores the error when a handler gives credentials of the wrong type' do
          handle = add(proc { |challenge| challenge.authenticate(username: 1, password: 'pass') })

          emit_failing_challenge(intercepts: [registry.intercept(handle)])

          expect(answered).to eq([{'request' => 'request-1', 'action' => 'cancel'}])
          expect { errors.check }.to raise_error(ArgumentError, /username expected string/)
        end

        it 'cancels the challenge when a handler raises after answering, discarding the answer' do
          handle = add(proc { |challenge|
            challenge.authenticate(username: 'user', password: 'pass')
            raise ArgumentError, 'boom'
          })

          emit_failing_challenge(intercepts: [registry.intercept(handle)])

          expect(answered).to eq([{'request' => 'request-1', 'action' => 'cancel'}])
          expect { errors.check }.to raise_error(ArgumentError, 'boom')
        end

        it 'stores an answer the browser refuses, then cancels' do
          connection.errors['network.continueWithAuth'] = 'unknown error'
          handle = add(proc { |challenge| challenge.authenticate(username: 'user', password: 'pass') })

          emit_failing_challenge(answers: 2, intercepts: [registry.intercept(handle)])

          expect(answered(count: 2).map { |answer| answer['action'] }).to eq(%w[provideCredentials cancel])
          expect { errors.check }.to raise_error(Error::UnknownError)
        end

        it 'warns when the request is gone before the answer of a handler reaches it' do
          logged = Queue.new
          allow(WebDriver.logger).to receive(:warn) { |message, **opts| logged << message if opts[:id] == :network }
          connection.errors['network.continueWithAuth'] = 'no such request'
          handle = add(proc(&:cancel))

          emit_challenge(intercepts: [registry.intercept(handle)])

          expect(logged.pop(timeout: 5)).to include('request for https://example.com/ is gone')
          expect(connection.sent('network.continueWithAuth').size).to eq(1)
          expect { errors.check }.not_to raise_error
        end

        it 'stores a default answer the browser refuses' do
          stored = Queue.new
          allow(errors).to(receive(:add).and_wrap_original { |add, error| stored << add.call(error) })
          connection.errors['network.continueWithAuth'] = 'unknown error'
          handle = add

          expect {
            emit_challenge(intercepts: [registry.intercept(handle)])
            stored.pop(timeout: 5)
          }.to have_error(:listener_error)

          expect { errors.check }.to raise_error(Error::UnknownError)
          expect(connection.sent('network.continueWithAuth').map { |answer| answer[:params]['action'] })
            .to eq(['default'])
        end

        it 'warns when the request is gone before the default answer reaches it' do
          logged = Queue.new
          allow(WebDriver.logger).to receive(:warn) { |message, **opts| logged << message if opts[:id] == :network }
          connection.errors['network.continueWithAuth'] = 'no such request'
          handle = add

          emit_challenge(intercepts: [registry.intercept(handle)])

          expect(logged.pop(timeout: 5)).to include('request for https://example.com/ is gone')
          expect { errors.check }.not_to raise_error
        end

        it 'keeps consulting the handlers an event started with when one is removed meanwhile' do
          started = Queue.new
          release = Queue.new
          first = add(logging(:first))
          second = add(proc {
            started << true
            release.pop
          })

          emit_challenge(intercepts: [registry.intercept(first), registry.intercept(second)])
          started.pop(timeout: 5)
          registry.remove(first)
          release << true
          answered

          expect(drain(log).map(&:first)).to eq([:first])
        end
      end
    end

    describe Network::HandlerRegistry, 'for requests' do
      include NetworkSpecSupport

      subject(:registry) { described_class.new(bridge, :before_request_sent, Network::InterceptedRequest) }

      let(:connection) { NetworkSpecSupport::RecordingConnection.new }
      let(:bridge) { NetworkSpecSupport::RecordingBridge.over(connection) }
      let(:errors) { bridge.listener_errors }
      let(:log) { Queue.new }

      def logging(name)
        proc { |event| log << [name, event.url] }
      end

      def add(handler = proc {}, **)
        registry.add(handler, **)
      end

      def emit_request(**)
        connection.emit('network.beforeRequestSent', before_request_sent(**))
      end

      def settled(method, count: 1)
        connection.await(method, count: count).map { |payload| payload[:params] }
      end

      def drain(queue)
        Array.new(queue.size) { queue.pop }
      end

      # Nothing is sent after the error is stored, so there is no command to wait for
      def stored(errors, timeout: 5)
        deadline = Process.clock_gettime(Process::CLOCK_MONOTONIC) + timeout
        until Process.clock_gettime(Process::CLOCK_MONOTONIC) > deadline
          errors.check
          Thread.pass
        end
      end

      it 'subscribes to and intercepts the requests phase' do
        add

        expect(connection.sent('session.subscribe').first[:params]).to eq('events' => ['network.beforeRequestSent'])
        expect(connection.sent('network.addIntercept').first[:params]).to eq('phases' => ['beforeRequestSent'])
      end

      it 'passes staged changes on to the next handler and sends them when none settles' do
        first = add(proc { |request| log << request.headers.to_h })
        second = add(proc { |request| request.add_header('X-Test', 'yes') })

        emit_request(headers: {}, intercepts: [registry.intercept(first), registry.intercept(second)])

        expect(settled('network.continueRequest').first['headers'])
          .to eq([{'name' => 'X-Test', 'value' => {'type' => 'string', 'value' => 'yes'}}])
        expect(log.pop).to eq('X-Test' => 'yes')
      end

      it 'continues a request blocked by the intercept of a handler removed since' do
        handle = add(logging(:first))
        intercept = registry.intercept(handle)
        registry.remove(handle)

        emit_request(intercepts: [intercept])

        expect(settled('network.continueRequest')).to eq([{'request' => 'request-1'}])
        expect(log).to be_empty
      end

      it 'fails the request and stores the error when a handler raises, consulting no further handler' do
        first = add(logging(:first))
        second = add(proc { |request|
          request.add_header('X-Test', 'yes')
          raise ArgumentError, 'boom'
        })

        emit_request(intercepts: [registry.intercept(first), registry.intercept(second)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect(log).to be_empty
        expect { errors.check }.to raise_error(ArgumentError, 'boom')
      end

      it 'fails the request and stores the error when a handler stages a value of the wrong type' do
        handle = add(proc { |request| request.respond(status: '404') })

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect { errors.check }.to raise_error(ArgumentError, /status_code expected integer/)
      end

      it 'fails the request when a handler raises after settling it, discarding how it settled' do
        handle = add(proc { |request|
          request.respond(content: 'mock')
          raise ArgumentError, 'boom'
        })

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect(connection.sent('network.provideResponse')).to be_empty
        expect { errors.check }.to raise_error(ArgumentError, 'boom')
      end

      it 'sends how a handler settled the request once it returns' do
        handle = add(proc { |request|
          request.fail
          log << connection.sent('network.failRequest').size
        })

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect(log.pop).to eq(0)
      end

      it 'stores a submit the browser refuses, then fails the request' do
        connection.errors['network.continueRequest'] = 'unsupported operation'
        handle = add(proc(&:submit))

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect { errors.check }
          .to raise_error(Error::UnsupportedOperationError,
                          %r{could not settle the network\.beforeRequestSent event for https://example\.com/: refused})
      end

      it 'fails the request and stores the error when what no handler settled cannot be sent' do
        handle = add(proc { |request| request.method = 1 })

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect { errors.check }.to raise_error(ArgumentError, /could not settle.*method_ expected string/m)
      end

      it 'fails the request and stores the error when sending how it settled raises' do
        connection.raises['network.provideResponse'] = EncodingError.new('not text')
        handle = add(proc(&:respond))

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect { errors.check }.to raise_error(EncodingError, /could not settle.*not text/m)
      end

      it 'stores a default continue the browser refuses, then fails the request' do
        connection.errors['network.continueRequest'] = 'unsupported operation'
        handle = add(proc { |request| request.url = 'https://example.com/staged' })

        emit_request(intercepts: [registry.intercept(handle)])

        expect(settled('network.failRequest')).to eq([{'request' => 'request-1'}])
        expect { errors.check }.to raise_error(Error::UnsupportedOperationError, /could not settle/)
      end

      it 'raises a browser that stopped answering at the next command, sending nothing more' do
        connection.raises['network.continueRequest'] = Error::TimeoutError.new('timed out')
        handle = add

        emit_request(intercepts: [registry.intercept(handle)])
        settled('network.continueRequest')

        expect { stored(errors) }.to raise_error(Error::TimeoutError, /could not settle/)
        expect(connection.sent('network.failRequest')).to be_empty
      end

      it 'only logs a request the browser no longer has, since a page may navigate while it is held' do
        logged = Queue.new
        allow(WebDriver.logger).to receive(:warn) { |message, **opts| logged << [message, opts[:id]] }
        connection.errors['network.continueRequest'] = 'no such request'
        handle = add

        emit_request(intercepts: [registry.intercept(handle)])

        expect(logged.pop(timeout: 5))
          .to match([%r{request for https://example\.com/ is gone}, :network])
        expect(connection.sent('network.failRequest')).to be_empty
        expect { errors.check }.not_to raise_error
      end

      context 'when a handler collects the body' do
        def collect(handler = proc {}, **)
          add(handler, collect_body: true, **)
        end

        it 'adds a collector for request bodies up to 10 MB before the intercept' do
          collect

          expect(connection.sent.map { |payload| payload[:method] })
            .to eq(%w[session.subscribe network.addDataCollector network.addIntercept])
          expect(connection.sent('network.addDataCollector').first[:params])
            .to eq('dataTypes' => ['request'], 'maxEncodedDataSize' => 10 * 1024 * 1024)
        end

        it 'scopes the collector like the handler' do
          collect(window_handle: 'window-2')
          collect(user_context: 'context-1')

          expect(connection.sent('network.addDataCollector').map { |payload| payload[:params].except('dataTypes') })
            .to eq([{'maxEncodedDataSize' => 10 * 1024 * 1024, 'contexts' => ['window-2']},
                    {'maxEncodedDataSize' => 10 * 1024 * 1024, 'userContexts' => ['context-1']}])
        end

        it 'removes the collector with the handler' do
          registry.remove(collect)

          expect(connection.sent('network.removeDataCollector').map { |payload| payload[:params] })
            .to eq([{'collector' => 'collector-2'}])
        end

        it 'removes the collector again when the intercept is refused' do
          connection.errors['network.addIntercept'] = 'invalid argument'

          expect { collect }.to raise_error(Error::InvalidArgumentError)
          expect(connection.sent('network.removeDataCollector').map { |payload| payload[:params] })
            .to eq([{'collector' => 'collector-2'}])
          expect(connection.sent('session.unsubscribe').size).to eq(1)
        end

        it 'reads the body once, for the handlers that asked for it, and disowns it from the other collectors' do
          connection.results['network.getData'] = {'bytes' => {'type' => 'string', 'value' => 'name=value'}}
          first = collect(proc { |request| log << [:first, request.body] })
          plain = add(proc { |request| log << [:plain, request.body] })
          last = collect(proc { |request| log << [:last, request.body] })

          emit_request(intercepts: [first, plain, last].map { |handle| registry.intercept(handle) })
          settled('network.continueRequest')

          expect(drain(log)).to eq([[:last, 'name=value'], [:plain, nil], [:first, 'name=value']])
          expect(connection.sent('network.getData').map { |payload| payload[:params] })
            .to eq([{'dataType' => 'request', 'collector' => 'collector-5', 'disown' => true,
                     'request' => 'request-1'}])
          expect(connection.sent('network.disownData').map { |payload| payload[:params] })
            .to eq([{'dataType' => 'request', 'collector' => 'collector-2', 'request' => 'request-1'}])
        end

        it 'gives no body when the browser has none, and still settles the request' do
          allow(WebDriver.logger).to receive(:debug)
          connection.errors['network.getData'] = 'no such network data'
          handle = collect(proc { |request| log << request.body })

          emit_request(intercepts: [registry.intercept(handle)])

          expect(settled('network.continueRequest')).to eq([{'request' => 'request-1'}])
          expect(log.pop).to be_nil
          expect(WebDriver.logger).to have_received(:debug).with(%r{No body was collected for https://example\.com/},
                                                                 id: :network)
        end

        it 'reads the body of a navigation, such as a form submission' do
          connection.results['network.getData'] = {'bytes' => {'type' => 'string', 'value' => 'name=value'}}
          handle = collect(proc { |request| log << request.body })

          emit_request(navigation: 'navigation-1', intercepts: [registry.intercept(handle)])
          settled('network.continueRequest')

          expect(log.pop).to eq('name=value')
        end

        context 'with a Chromium browser, which answers for a held navigation only once it is settled' do
          let(:bridge) { NetworkSpecSupport::RecordingBridge.over(connection, browser: :chrome) }

          it 'gives a navigation no body without asking for it, and still reads the body of other requests' do
            allow(WebDriver.logger).to receive(:debug)
            connection.results['network.getData'] = {'bytes' => {'type' => 'string', 'value' => 'name=value'}}
            handle = collect(proc { |request| log << [request.id, request.body] })

            emit_request(navigation: 'navigation-1', intercepts: [registry.intercept(handle)])
            settled('network.continueRequest')
            emit_request(id: 'request-2', intercepts: [registry.intercept(handle)])
            settled('network.continueRequest', count: 2)

            expect(drain(log)).to eq([['request-1', nil], %w[request-2 name=value]])
            expect(connection.sent('network.getData').map { |payload| payload[:params]['request'] })
              .to eq(['request-2'])
            expect(WebDriver.logger).to have_received(:debug).with(/navigation request while it is held/, id: :network)
          end
        end

        it 'reads no body for a request only handlers that do not collect apply to' do
          collect(url_patterns: 'https://example.com/other')
          handle = add

          emit_request(intercepts: [registry.intercept(handle)])
          settled('network.continueRequest')

          expect(connection.sent('network.getData')).to be_empty
        end
      end
    end

    describe Network::HandlerRegistry, 'for responses' do
      include NetworkSpecSupport

      subject(:registry) { described_class.new(bridge, :response_started, Network::InterceptedResponse) }

      let(:connection) { NetworkSpecSupport::RecordingConnection.new }
      let(:bridge) { NetworkSpecSupport::RecordingBridge.over(connection) }

      it 'subscribes to and intercepts the responses phase' do
        registry.add(proc {})

        expect(connection.sent('session.subscribe').first[:params]).to eq('events' => ['network.responseStarted'])
        expect(connection.sent('network.addIntercept').first[:params]).to eq('phases' => ['responseStarted'])
      end
    end
  end
end
