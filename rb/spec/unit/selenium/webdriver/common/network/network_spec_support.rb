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

require File.expand_path('../../../../../../lib/selenium/webdriver/bidi/protocol', __dir__)

module Selenium
  module WebDriver
    # What the network handler specs run the generated BiDi domains over: a recording connection, a bridge on it,
    # and the params of the network events a remote end sends
    module NetworkSpecSupport
      # Records the commands sent over it, answers them as a remote end would, and hands events to the connection's
      # dispatcher as the socket thread does
      class RecordingConnection
        RESULTS = {
          'network.addDataCollector' => ->(n) { {'collector' => "collector-#{n}"} },
          'network.addIntercept' => ->(n) { {'intercept' => "intercept-#{n}"} },
          'session.subscribe' => ->(n) { {'subscription' => "subscription-#{n}"} }
        }.freeze

        attr_reader :errors, :results, :raises, :reply_limit

        def initialize
          @sent = []
          @intercepts = []
          @errors = {}
          @results = {}
          @raises = {}
          @mutex = Mutex.new
          @arrived = ConditionVariable.new
          @last_id = 0
          @reply_limit = WebSocketConnection::RESPONSE_WAIT_TIMEOUT
        end

        def reply_within(seconds)
          previous = @reply_limit
          @reply_limit = seconds
          yield
        ensure
          @reply_limit = previous
        end

        def send_cmd(**payload)
          @mutex.synchronize do
            @sent << payload
            @arrived.broadcast
            raise raises[payload[:method]] if raises.key?(payload[:method])

            error = answer(errors[payload[:method]], payload)
            next {'error' => error, 'message' => 'refused'} if error

            @last_id += 1
            result = results.fetch(payload[:method]) { RESULTS.fetch(payload[:method], ->(_) { {} }).call(@last_id) }
            result = answer(result, payload)
            @intercepts << result['intercept'] if result.key?('intercept')
            {'result' => result}
          end
        end

        # The ids of the intercepts it has added, in order
        def intercepts
          @mutex.synchronize { @intercepts.dup }
        end

        def event_receiver(&factory)
          @mutex.synchronize { @event_receiver ||= factory&.call }
        end

        def emit(event, params)
          event_receiver.receive(event, params)
        end

        def sent(method = nil)
          @mutex.synchronize { @sent.select { |payload| method.nil? || payload[:method] == method }.dup }
        end

        # Listeners run on threads of their own, so a command they send arrives later
        def await(method, count: 1, timeout: 5)
          deadline = Process.clock_gettime(Process::CLOCK_MONOTONIC) + timeout
          @mutex.synchronize do
            loop do
              found = @sent.select { |payload| payload[:method] == method }
              return found if found.size >= count

              remaining = deadline - Process.clock_gettime(Process::CLOCK_MONOTONIC)
              raise "#{method} was not sent #{count} time(s) within #{timeout} seconds: #{@sent}" if remaining <= 0

              @arrived.wait(@mutex, remaining)
            end
          end
        end

        private

        # An error or a result can be a callable, which is given the command's params
        def answer(value, payload) = value.respond_to?(:call) ? value.call(payload[:params]) : value
      end

      # The parts of a BiDi bridge the network handlers use
      RecordingBridge = Struct.new(:bidi_network, :bidi_session, :listener_errors, :bidi, :browser) do
        def self.over(connection, bidi: nil, browser: :firefox)
          new(BiDi::Protocol::Network.new(connection), BiDi::Protocol::Session.new(connection), ListenerErrors.new,
              bidi, browser)
        end
      end

      TIMINGS = %w[timeOrigin requestTime redirectStart redirectEnd fetchStart dnsStart dnsEnd connectStart
                   connectEnd tlsStart requestStart responseStart responseEnd].to_h { |key| [key, 0] }.freeze

      def wire_headers(headers)
        headers.map { |name, value| {'name' => name, 'value' => {'type' => 'string', 'value' => value}} }
      end

      def request_data(id: 'request-1', url: 'https://example.com/', method: 'GET', headers: {'Accept' => 'text/html'},
                       cookies: {})
        {'request' => id, 'url' => url, 'method' => method, 'headers' => wire_headers(headers),
         'cookies' => cookies.map { |name, value| cookie(name, value) }, 'headersSize' => 0, 'bodySize' => nil,
         'destination' => '', 'initiatorType' => nil, 'timings' => TIMINGS}
      end

      def cookie(name, value)
        {'name' => name, 'value' => {'type' => 'string', 'value' => value}, 'domain' => 'example.com', 'path' => '/',
         'size' => 1, 'httpOnly' => false, 'secure' => false, 'sameSite' => 'lax'}
      end

      def response_data(url: 'https://example.com/', status: 200, status_text: 'OK',
                        headers: {'Content-Type' => 'text/html'}, challenges: nil)
        {'url' => url, 'protocol' => 'http/1.1', 'status' => status, 'statusText' => status_text, 'fromCache' => false,
         'headers' => wire_headers(headers), 'mimeType' => 'text/html', 'bytesReceived' => 0, 'headersSize' => 0,
         'bodySize' => nil, 'content' => {'size' => 0}}.tap { |data| data['authChallenges'] = challenges if challenges }
      end

      def event_params(intercepts:, blocked: true, user_context: 'default', navigation: nil, **request)
        {'context' => 'window-1', 'isBlocked' => blocked, 'navigation' => navigation, 'redirectCount' => 0,
         'request' => request_data(**request), 'timestamp' => 1, 'intercepts' => intercepts,
         'userContext' => user_context}
      end

      def before_request_sent(intercepts: [], **)
        event_params(intercepts: intercepts, **)
      end

      def response_started(intercepts: [], response: {}, **)
        event_params(intercepts: intercepts, **).merge('response' => response_data(**response))
      end

      def auth_required(intercepts: [], url: 'https://example.com/', **)
        response = response_data(url: url, status: 401, status_text: 'Unauthorized', headers: {},
                                 challenges: [{'scheme' => 'basic', 'realm' => 'test'}])
        event_params(intercepts: intercepts, url: url, headers: {}, **).merge('response' => response)
      end

      def typed(event, params)
        BiDi::Protocol::Network::EVENT_TYPES.fetch(event).from_json(params)
      end

      # The connection the commands of the events these helpers make are sent over
      def event_connection
        @event_connection ||= RecordingConnection.new
      end

      def request_event(body: nil, **)
        Network::InterceptedRequest.new(typed('network.beforeRequestSent', before_request_sent(**)), body: body)
                                   .tap { |request| request.collects_body = !body.nil? }
      end

      def response_event(**)
        Network::InterceptedResponse.new(typed('network.responseStarted', response_started(**)))
      end

      def auth_event(**)
        Network::AuthenticationChallenge.new(typed('network.authRequired', auth_required(**)))
      end

      # The command an event is settled with once its handlers return, as the remote end receives it
      def settled_with(event)
        sent(*event.settlement)
      end

      # The command an event is settled with when a handler raised, as the remote end receives it
      def failed_with(event)
        sent(*event.failure)
      end

      def sent(command, args)
        BiDi::Protocol::Network.new(event_connection).public_send(command, **args)
        event_connection.sent.last
      end
    end
  end
end
