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
    describe Network::InterceptedRequest do
      include NetworkSpecSupport

      it 'reads the request' do
        request = request_event(url: 'https://example.com/a', method: 'POST', headers: {'X-A' => '1'},
                                cookies: {'session' => 'abc'})

        expect(request).to have_attributes(id: 'request-1', url: 'https://example.com/a', method: 'POST')
        expect(request.all_cookies)
          .to eq([{name: 'session', value: 'abc', path: '/', domain: 'example.com', expires: nil, same_site: 'Lax',
                   http_only: false, secure: false}])
        expect(request.headers).to eq('X-A' => '1')
      end

      it 'reads a collected body, decoding base64' do
        body = BiDi::Protocol::Network::Base64Value.new(value: ['bin'].pack('m0'))

        expect(request_event(body: body).body).to eq('bin')
      end

      it 'refuses a change made in place to a collected body, which would not be sent' do
        request = request_event(body: BiDi::Protocol::Network::StringValue.new(value: 'original'))

        expect { request.body << ' changed' }.to raise_error(FrozenError)
        expect(request.changes).to eq({})
      end

      it 'stages header changes and keeps the original readable' do
        request = request_event(headers: {'X-A' => '1'})

        request.add_header('X-Test', true)
        request.remove_header('x-a')

        expect(request.headers).to eq('X-Test' => 'true')
        expect(request.original.request.headers.map(&:name)).to eq(['X-A'])
        expect(request.changes).to eq(headers: {'X-Test' => 'true'})
      end

      it 'stages a change made through the headers' do
        request = request_event(headers: {'X-A' => '1'})

        request.headers['foo'] = 'bar'

        expect(request.changes).to eq(headers: {'X-A' => '1', 'foo' => 'bar'})
      end

      it 'does not count reading what can be changed as a change' do
        request = request_event
        request.headers
        request.all_cookies

        expect(request.changes).to eq({})
      end

      it 'stages a url, method, body and cookies, reading back the staged values' do
        request = request_event(cookies: {'a' => '1'})

        request.url = 'https://example.com/b'
        request.method = 'POST'
        request.body = 'text'
        request.add_cookie(name: 'b', value: '2')

        expect(request).to have_attributes(url: 'https://example.com/b', method: 'POST', body: 'text')
        expect(request.all_cookies.map { |cookie| cookie[:name] }).to eq(%w[a b])
        expect(request.original.request).to have_attributes(url: 'https://example.com/', method_: 'GET')
        expect(request.original.request.cookies.map(&:name)).to eq(['a'])
        expect(request.changes.keys).to contain_exactly(:url, :method, :body, :cookies)
      end

      it 'stages cookies as Manager does, replacing one of the same name' do
        request = request_event(cookies: {'a' => '1'})
        request.delete_all_cookies
        request.add_cookie(name: 'b', value: 2)
        request.add_cookie(name: 'c', value: 3)
        request.add_cookie(name: 'c', value: 4)

        expect(request.cookie_named('b')).to eq(name: 'b', value: '2')
        expect(request.all_cookies.map { |cookie| cookie[:value] }).to eq(%w[2 4])
      end

      it 'deletes a cookie by name' do
        request = request_event(cookies: {'a' => '1'})
        request.delete_cookie('a')

        expect(request.all_cookies).to be_empty
        expect(request.changes).to eq(cookies: [])
        expect { request.cookie_named('a') }.to raise_error(Error::NoSuchCookieError)
      end

      it 'does not stage a change made to what #all_cookies returns' do
        request = request_event(cookies: {'a' => '1'})
        request.all_cookies.first[:value] = 'changed'
        request.all_cookies << {name: 'b', value: '2'}

        expect(request.changes).to eq({})
      end

      it 'takes only a name and a value for a cookie, which is all a Cookie header carries' do
        request = request_event

        expect { request.add_cookie(name: 'b', value: '2', path: '/') }.to raise_error(ArgumentError, /path/)
        expect { request.add_cookie(name: 'b') }.to raise_error(ArgumentError, /value/)
        expect { request.add_cookie(name: nil, value: 'b') }.to raise_error(ArgumentError, 'name is required')
        expect(request.changes).to eq({})
      end

      it 'raises when settled a second time, keeping the first' do
        request = request_event
        request.fail

        expect { request.submit }.to raise_error(Error::WebDriverError, /already settled with #fail/)
        expect(request.settlement.first).to eq(:fail_request)
      end

      it 'raises a staged value the browser would refuse when submitted, leaving the request open to another settle' do
        request = request_event
        request.method = 1

        expect { request.submit }.to raise_error(ArgumentError, /method_ expected string/)
        expect(request).not_to be_settled

        request.fail

        expect(request.settlement.first).to eq(:fail_request)
      end

      it 'deprecates the request hash, which still reads as it did' do
        request = nil

        expect { request = request_event(url: 'https://example.com/a').request }
          .to have_deprecated(:network_request_hash)
        expect(request).to include('request' => 'request-1', 'url' => 'https://example.com/a', 'method' => 'GET')
      end

      it 'deprecates #continue for #submit' do
        request = request_event

        expect { request.continue }.to have_deprecated(:network_continue)
        expect(request).to be_settled
        expect(request.settlement.first).to eq(:continue_request)
      end

      describe 'what it sends' do
        it 'continues unchanged when no handler settles it or changes it' do
          expect(settled_with(request_event))
            .to eq(method: 'network.continueRequest', params: {'request' => 'request-1'})
        end

        it 'continues with the staged headers when no handler settles it' do
          request = request_event(headers: {'Accept' => 'text/html'})
          request.add_header('X-Test', true)

          expect(settled_with(request))
            .to eq(method: 'network.continueRequest',
                   params: {'request' => 'request-1',
                            'headers' => wire_headers('Accept' => 'text/html', 'X-Test' => 'true')})
        end

        it 'continues with the staged headers on submit' do
          request = request_event
          request.remove_header('accept')
          request.submit

          expect(settled_with(request))
            .to eq(method: 'network.continueRequest', params: {'request' => 'request-1', 'headers' => []})
        end

        it 'fails without the staged changes' do
          request = request_event
          request.add_header('X-Test', true)
          request.fail

          expect(settled_with(request))
            .to eq(method: 'network.failRequest', params: {'request' => 'request-1'})
        end

        it 'continues with a staged url, method, body and cookies' do
          request = request_event(cookies: {'a' => '1'})
          request.url = 'https://example.com/b'
          request.method = 'POST'
          request.body = {a: 1}
          request.add_cookie(name: 'b', value: '2')

          expect(settled_with(request)[:params])
            .to eq('request' => 'request-1', 'url' => 'https://example.com/b', 'method' => 'POST',
                   'body' => {'type' => 'string', 'value' => '{"a":1}'},
                   'cookies' => [{'name' => 'a', 'value' => {'type' => 'string', 'value' => '1'}},
                                 {'name' => 'b', 'value' => {'type' => 'string', 'value' => '2'}}])
        end

        it 'continues with a staged body over a collected one, and never sends a collected one' do
          collected = BiDi::Protocol::Network::StringValue.new(value: 'original')
          request = request_event(body: collected)
          request.body = 'staged'

          expect(settled_with(request)[:params]['body']).to eq('type' => 'string', 'value' => 'staged')
          expect(settled_with(request_event(body: collected))[:params]).to eq('request' => 'request-1')
        end

        it 'provides a response with the content, status and headers' do
          request = request_event
          request.respond(content: 'mock', status: 404, headers: {'Content-Type' => 'text/plain'})

          expect(settled_with(request))
            .to eq(method: 'network.provideResponse',
                   params: {'request' => 'request-1', 'body' => {'type' => 'string', 'value' => 'mock'},
                            'statusCode' => 404, 'headers' => wire_headers('Content-Type' => 'text/plain')})
        end

        it 'provides a 200 response with an empty body and no headers by default' do
          request = request_event
          request.respond

          expect(settled_with(request))
            .to eq(method: 'network.provideResponse',
                   params: {'request' => 'request-1', 'statusCode' => 200,
                            'body' => {'type' => 'string', 'value' => ''}})
        end

        it 'resends header and cookie values that are not text as base64' do
          binary = {'type' => 'base64', 'value' => ["\xFF".b].pack('m0')}
          params = before_request_sent(headers: {})
          params['request']['headers'] << {'name' => 'X-Binary', 'value' => binary}
          params['request']['cookies'] << cookie('binary', nil).merge('value' => binary)
          request = described_class.new(typed('network.beforeRequestSent', params))
          request.add_header('X-Test', 'yes')
          request.add_cookie(name: 'b', value: '2')

          expect(settled_with(request)[:params])
            .to include('headers' => [{'name' => 'X-Binary', 'value' => binary}, *wire_headers('X-Test' => 'yes')],
                        'cookies' => [{'name' => 'binary', 'value' => binary},
                                      {'name' => 'b', 'value' => {'type' => 'string', 'value' => '2'}}])
        end

        it 'sends content that is not text as base64' do
          bytes = "\xFF\xD8\x00".b
          request = request_event
          request.respond(content: bytes)

          expect(settled_with(request)[:params]['body']).to eq('type' => 'base64', 'value' => [bytes].pack('m0'))
        end

        it 'sends content that is not a String as JSON' do
          request = request_event
          request.respond(content: {a: 1})

          expect(settled_with(request)[:params]['body'])
            .to eq('type' => 'string', 'value' => '{"a":1}')
        end
      end

      describe 'when a handler raised' do
        it 'fails when a handler raised' do
          expect(failed_with(request_event))
            .to eq(method: 'network.failRequest', params: {'request' => 'request-1'})
        end
      end
    end
  end
end
