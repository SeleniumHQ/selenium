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
    describe Network::InterceptedEvent do
      include NetworkSpecSupport

      def events
        [request_event(headers: {'X-A' => '1'}, cookies: {'a' => '1'}),
         response_event(response: {headers: {'X-A' => '1'}})]
      end

      it 'replaces every header when they are assigned' do
        events.each do |event|
          event.headers = {'X-B' => 2}

          expect(event.changes).to eq(headers: {'X-B' => '2'})
        end
      end

      it 'replaces and removes a header whatever the case of its name' do
        events.each do |event|
          event.add_header('x-a', 2)
          expect(event.headers).to eq('x-a' => '2')

          event.remove_header('X-A')
          expect(event.headers).to be_empty
        end
      end

      it 'keeps every value of a repeated header, and sends each as its own header' do
        params = before_request_sent(headers: {'Accept' => 'a'})
        params['request']['headers'] += wire_headers('Accept' => 'b')
        request = Network::InterceptedRequest.new(typed('network.beforeRequestSent', params))

        expect(request.headers).to eq('Accept' => %w[a b])

        request.add_header('X-Values', ['c, d', 'e'])

        expect(settled_with(request)[:params]['headers'])
          .to eq(wire_headers('Accept' => 'a') + wire_headers('Accept' => 'b') +
                 wire_headers('X-Values' => 'c, d') + wire_headers('X-Values' => 'e'))
      end

      it 'sends a value of a repeated header changed in place' do
        params = before_request_sent(headers: {'Accept' => 'a'})
        params['request']['headers'] += wire_headers('Accept' => 'b')
        request = Network::InterceptedRequest.new(typed('network.beforeRequestSent', params))

        request.headers['Accept'].last << 'c'

        expect(request.changes).to eq(headers: {'Accept' => %w[a bc]})
      end

      it 'refuses a nil header value, staging nothing' do
        events.each do |event|
          expect { event.add_header('X-B', nil) }.to raise_error(ArgumentError, /X-B/)
          expect { event.headers = {'X-B' => nil} }.to raise_error(ArgumentError, /X-B/)
          expect(event.changes).to eq({})
        end
      end

      it 'deprecates passing headers to #headers, staging them' do
        events.each do |event|
          expect { event.headers('X-B' => '2') }.to have_deprecated(:network_headers)
          expect(event.changes).to eq(headers: {'X-B' => '2'})
        end
      end

      it 'deprecates #cookies, which starts empty and is sent in place of every cookie, as before' do
        events.each do |event|
          cookies = nil
          expect { cookies = event.cookies }.to have_deprecated(:network_cookies)
          expect(event.changes).to eq(cookies: [])

          cookies[:b] = 2

          expect(event.changes).to eq(cookies: [{name: 'b', value: '2'}])
        end
      end

      it 'deprecates passing cookies to #cookies, replacing them' do
        events.each do |event|
          expect { event.cookies('b' => '2') }.to have_deprecated(:network_cookies)
          expect(event.changes).to eq(cookies: [{name: 'b', value: '2'}])
        end
      end

      it 'deprecates assigning cookies, replacing them' do
        events.each do |event|
          expect { event.cookies = {'b' => false} }.to have_deprecated(:network_cookies)
          expect(event.changes).to eq(cookies: [{name: 'b', value: 'false'}])
        end
      end
    end
  end
end
