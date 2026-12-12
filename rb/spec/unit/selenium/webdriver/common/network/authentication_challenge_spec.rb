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
    describe Network::AuthenticationChallenge do
      include NetworkSpecSupport

      let(:challenge) do
        described_class.new(typed('network.authRequired', auth_required(url: 'https://example.com/secure')))
      end

      it 'reads the request that was challenged' do
        expect(challenge).to have_attributes(id: 'request-1', url: 'https://example.com/secure')
      end

      it 'keeps the event as the browser sent it readable' do
        expect(challenge.original.request).to have_attributes(request: 'request-1', url: 'https://example.com/secure')
      end

      it 'deprecates the request hash, which still reads as it did' do
        request = nil

        expect { request = challenge.request }.to have_deprecated(:network_request_hash)
        expect(request).to include('request' => 'request-1', 'url' => 'https://example.com/secure', 'method' => 'GET')
      end

      it 'deprecates a positional username and password, still answering with them' do
        expect { challenge.authenticate('user', 'pass') }.to have_deprecated(:network_auth_authenticate)
        expect(challenge.answer).to include(action: :provide_credentials)
        expect(challenge.answer[:credentials]).to have_attributes(username: 'user', password: 'pass')
      end

      it 'raises credentials of the wrong type when given, leaving the challenge unanswered' do
        expect { challenge.authenticate(username: 1, password: 'pass') }
          .to raise_error(ArgumentError, /username expected string/)
        expect(challenge.answer).to be_nil
      end

      it 'deprecates skip, which leaves the challenge unanswered as returning does' do
        expect { challenge.skip }.to have_deprecated(:network_auth_skip)
        expect(challenge.answer).to be_nil
      end

      it 'raises when answered a second time, keeping the first answer' do
        challenge.cancel

        expect { challenge.authenticate(username: 'user', password: 'pass') }
          .to raise_error(Error::WebDriverError, /already answered/)
        expect(challenge.answer).to eq(action: :cancel)
      end

      describe 'what it sends' do
        it 'sends the credentials it is answered with' do
          challenge.authenticate(username: 'user', password: 'pass')

          expect(settled_with(challenge))
            .to eq(method: 'network.continueWithAuth',
                   params: {'request' => 'request-1', 'action' => 'provideCredentials',
                            'credentials' => {'type' => 'password', 'username' => 'user', 'password' => 'pass'}})
        end

        it 'leaves the challenge to the browser when no handler answers it' do
          expect(settled_with(challenge))
            .to eq(method: 'network.continueWithAuth', params: {'request' => 'request-1', 'action' => 'default'})
        end

        it 'cancels when a handler raised, since a challenge cannot be failed' do
          challenge.authenticate(username: 'user', password: 'pass')

          expect(failed_with(challenge))
            .to eq(method: 'network.continueWithAuth', params: {'request' => 'request-1', 'action' => 'cancel'})
        end
      end
    end
  end
end
