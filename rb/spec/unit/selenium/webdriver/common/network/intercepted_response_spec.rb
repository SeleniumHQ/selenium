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
    describe Network::InterceptedResponse do
      include NetworkSpecSupport

      it 'reads the response' do
        response = response_event(response: {status: 404, headers: {'X-A' => '1'}})

        expect(response).to have_attributes(id: 'request-1', url: 'https://example.com/', status: 404,
                                            reason: 'OK')
        expect(response.headers).to eq('X-A' => '1')
      end

      it 'stages header changes and keeps the original readable' do
        response = response_event(response: {headers: {'X-A' => '1'}})

        response.add_header('X-B', '2')

        expect(response.headers).to eq('X-A' => '1', 'X-B' => '2')
        expect(response.original.response.headers.map(&:name)).to eq(['X-A'])
      end

      it 'stages a status, reason and body, reading back the staged values' do
        response = response_event

        response.status = 201
        response.reason = 'Created'
        response.body = 'text'

        expect(response).to have_attributes(status: 201, reason: 'Created', body: 'text')
        expect(response.original.response).to have_attributes(status: 200, status_text: 'OK')
        expect(response.changes).to eq(status: 201, reason: 'Created', body: 'text')
      end

      it 'deprecates credentials' do
        expect { response_event.credentials }.to have_deprecated(:network_response_credentials)
      end

      it 'deprecates the hash of the request that produced it, which still reads as it did' do
        request = nil

        expect { request = response_event(method: 'POST').request }.to have_deprecated(:network_request_hash)
        expect(request).to include('request' => 'request-1', 'url' => 'https://example.com/', 'method' => 'POST')
      end

      it 'deprecates #continue for #submit, and #provide_response for #submit(content:)' do
        continued = response_event
        provided = response_event

        expect { continued.continue }.to have_deprecated(:network_continue)
        expect { provided.provide_response }.to have_deprecated(:network_provide_response)
        expect([continued, provided].map { |response| response.settlement.first })
          .to eq(%i[continue_response continue_response])
      end

      describe 'what it sends' do
        it 'continues unchanged when no handler settles it' do
          expect(settled_with(response_event))
            .to eq(method: 'network.continueResponse', params: {'request' => 'request-1'})
        end

        it 'continues with the credentials once both are given' do
          response = response_event
          allow(WebDriver.logger).to receive(:deprecate)
          response.credentials(username: 'user').password = 'pass'

          expect(settled_with(response))
            .to eq(method: 'network.continueResponse',
                   params: {'request' => 'request-1',
                            'credentials' => {'type' => 'password', 'username' => 'user', 'password' => 'pass'}})
        end

        it 'continues without credentials when only one is given' do
          response = response_event
          allow(WebDriver.logger).to receive(:deprecate)
          response.credentials(username: 'user')

          expect(settled_with(response))
            .to eq(method: 'network.continueResponse', params: {'request' => 'request-1'})
        end

        it 'continues with the staged headers on submit without content' do
          response = response_event(response: {headers: {}})
          response.add_header('X-Test', 'yes')
          response.submit

          expect(settled_with(response))
            .to eq(method: 'network.continueResponse',
                   params: {'request' => 'request-1', 'headers' => wire_headers('X-Test' => 'yes')})
        end

        it 'provides a response on submit with content, keeping the staged headers' do
          response = response_event(response: {headers: {}})
          response.add_header('X-Test', 'yes')
          response.submit(content: 'mock')

          expect(settled_with(response))
            .to eq(method: 'network.provideResponse',
                   params: {'request' => 'request-1', 'body' => {'type' => 'string', 'value' => 'mock'},
                            'headers' => wire_headers('X-Test' => 'yes')})
        end

        it 'continues with a staged status and reason' do
          response = response_event
          response.status = 201
          response.reason = 'Created'

          expect(settled_with(response))
            .to eq(method: 'network.continueResponse',
                   params: {'request' => 'request-1', 'statusCode' => 201, 'reasonPhrase' => 'Created'})
        end

        it 'still sends the names and values of the deprecated cookies' do
          response = response_event

          expect { response.cookies = {'a' => '1'} }.to have_deprecated(:network_cookies)
          expect(settled_with(response)[:params]['cookies'])
            .to eq([{'name' => 'a', 'value' => {'type' => 'string', 'value' => '1'}}])
        end

        it 'provides the staged body when no handler settles the response' do
          response = response_event
          response.status = 200
          response.body = 'replaced'

          expect(settled_with(response))
            .to eq(method: 'network.provideResponse',
                   params: {'request' => 'request-1', 'statusCode' => 200,
                            'body' => {'type' => 'string', 'value' => 'replaced'}})
        end

        it 'fails' do
          response = response_event
          response.fail

          expect(settled_with(response))
            .to eq(method: 'network.failRequest', params: {'request' => 'request-1'})
        end
      end
    end
  end
end
