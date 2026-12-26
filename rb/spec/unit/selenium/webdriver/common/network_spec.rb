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
require_relative 'network/network_spec_support'

module Selenium
  module WebDriver
    describe Network do
      include NetworkSpecSupport

      let(:connection) { NetworkSpecSupport::RecordingConnection.new }
      let(:network) { described_class.new(NetworkSpecSupport::RecordingBridge.over(connection, bidi: Object.new)) }
      let(:noop) { proc {} }

      def intercepts
        connection.sent('network.addIntercept').map { |payload| payload[:params] }
      end

      def challenge(intercept)
        connection.emit('network.authRequired', auth_required(intercepts: [intercept]))
        connection.await('network.continueWithAuth').first[:params]
      end

      describe '#add_authentication' do
        it 'answers the challenges of the URLs it applies to with the credentials' do
          network.add_authentication(username: 'user', password: 'pass', url_patterns: 'https://example.com/')

          expect(intercepts.first['urlPatterns']).to eq([{'type' => 'string', 'pattern' => 'https://example.com/'}])
          expect(challenge(connection.intercepts.last))
            .to include('action' => 'provideCredentials',
                        'credentials' => {'type' => 'password', 'username' => 'user', 'password' => 'pass'})
        end

        it 'refuses a missing password before sending anything' do
          expect { network.add_authentication(username: 'user', password: nil) }
            .to raise_error(ArgumentError, /password cannot be nil/)
          expect(connection.sent).to be_empty
        end
      end

      describe '#add_authentication_handler' do
        it 'deprecates a username and password for #add_authentication' do
          expect { network.add_authentication_handler('user', 'pass') }.to have_deprecated(:network_auth_credentials)
          expect(challenge(connection.intercepts.last)['action']).to eq('provideCredentials')
        end

        it 'deprecates positional filters without a pattern type, which still match every challenge' do
          expect { network.add_authentication_handler('user', 'pass', 'https://*.example.com/', '/login') }
            .to have_deprecated(%i[network_url_filters network_auth_credentials])
          expect(intercepts).to eq([{'phases' => ['authRequired']}])
        end

        it 'sends positional filters with the string pattern type as pattern strings, a list among them' do
          urls = ['https://example.com/a', 'https://example.com/b']

          expect { network.add_authentication_handler('user', 'pass', urls, pattern_type: :string) }
            .to have_deprecated(%i[network_url_filters network_auth_credentials])
          expect(intercepts.first['urlPatterns'])
            .to eq(urls.map { |url| {'type' => 'string', 'pattern' => url} })
        end

        it 'sends positional filters with the url pattern type as URL components' do
          url = 'https://example.com:8443/a?b=c'

          expect { network.add_authentication_handler('user', 'pass', url, pattern_type: :url) }
            .to have_deprecated(%i[network_url_filters network_auth_credentials])
          expect(intercepts.first['urlPatterns'])
            .to eq([{'type' => 'pattern', 'protocol' => 'https', 'hostname' => 'example.com', 'port' => '8443',
                     'pathname' => '/a', 'search' => 'b=c'}])
        end

        it 'refuses an unknown pattern type, with or without filters, as before' do
          expect { network.add_authentication_handler('user', 'pass', 'https://example.com/', pattern_type: :glob) }
            .to raise_error(ArgumentError, /Unknown pattern type/)
          expect { network.add_authentication_handler('user', 'pass', pattern_type: :glob) }
            .to raise_error(ArgumentError, /Unknown pattern type/)
          expect(connection.sent).to be_empty
        end

        it 'ignores the deprecated filters and pattern type when given url patterns' do
          url = 'https://example.com/'

          expect {
            network.add_authentication_handler(nil, nil, 'https://other.test/', url_patterns: url, pattern_type: :url,
                                               &:cancel)
          }.to have_deprecated([])
          expect(intercepts.first['urlPatterns']).to eq([{'type' => 'string', 'pattern' => 'https://example.com/'}])
        end

        it 'matches every request when given a pattern type with no filters' do
          expect { network.add_authentication_handler(pattern_type: :string, &:cancel) }
            .to have_deprecated(:network_url_filters)
          expect(intercepts).to eq([{'phases' => ['authRequired']}])
        end
      end

      describe '#remove_authentication_handler' do
        it 'removes the handler without deprecations' do
          expect {
            handle = network.add_authentication_handler(&:cancel)
            network.remove_authentication_handler(handle)
          }.to have_deprecated([])

          expect(connection.sent('network.removeIntercept').size).to eq(1)
          expect(connection.sent('session.unsubscribe').size).to eq(1)
        end
      end

      describe '#clear_authentication_handlers' do
        it 'removes every authentication handler without deprecations' do
          expect {
            network.add_authentication_handler(&:cancel)
            network.add_authentication(username: 'user', password: 'pass')
            network.clear_authentication_handlers
          }.to have_deprecated([])

          expect(connection.sent('network.removeIntercept').size).to eq(2)
          expect(connection.sent('session.unsubscribe').size).to eq(1)
        end
      end

      describe '#add_request_handler and #add_response_handler' do
        let(:url) { 'https://example.com:8443/a?b=c' }

        def add_both(*filter, **, &block)
          block ||= proc {}
          [network.add_request_handler(*filter, **, &block), network.add_response_handler(*filter, **, &block)]
        end

        it 'add an intercept for their patterns and window in their own phase' do
          add_both(url_patterns: url, window_handle: 'window-2')

          scope = {'contexts' => ['window-2'], 'urlPatterns' => [{'type' => 'string', 'pattern' => url}]}
          expect(intercepts).to eq([{'phases' => ['beforeRequestSent'], **scope},
                                    {'phases' => ['responseStarted'], **scope}])
        end

        it 'take the deprecated positional filters as authentication handlers do' do
          expect { add_both(url) }.to have_deprecated(:network_url_filters)

          expect(intercepts.map(&:keys)).to all(eq(['phases']))
        end
      end

      describe 'the remove and clear methods of each family' do
        it 'remove the handlers of their own family without deprecations' do
          expect {
            request = network.add_request_handler(&noop)
            network.add_request_handler(&noop)
            response = network.add_response_handler(&noop)
            network.add_response_handler(&noop)
            network.add_authentication(username: 'user', password: 'pass')

            network.remove_request_handler(request)
            network.remove_response_handler(response)
            network.clear_request_handlers
            network.clear_response_handlers
          }.to have_deprecated([])

          expect(connection.sent('network.removeIntercept').size).to eq(4)
          expect(connection.sent('session.unsubscribe').size).to eq(2)
        end

        it 'ignore a handle already removed' do
          handle = network.add_request_handler(&noop)
          network.remove_request_handler(handle)

          expect { network.remove_request_handler(handle) }.not_to(change { connection.sent.size })
        end

        it 'refuse a handle of another family, naming the method that removes it' do
          request = network.add_request_handler(&noop)
          auth = network.add_authentication(username: 'user', password: 'pass')

          expect { network.remove_response_handler(request) }
            .to raise_error(ArgumentError, /request handler; remove it with #remove_request_handler/)
          expect { network.remove_request_handler(auth) }
            .to raise_error(ArgumentError, /#remove_authentication_handler/)
          expect(connection.sent('network.removeIntercept')).to be_empty
        end
      end

      describe '#remove_handler' do
        it 'is deprecated, and removes a handler of any family' do
          handles = [network.add_request_handler(&noop), network.add_response_handler(&noop),
                     network.add_authentication(username: 'user', password: 'pass')]

          expect { handles.each { |handle| network.remove_handler(handle) } }
            .to have_deprecated(:network_remove_handler)
          expect(connection.sent('network.removeIntercept').size).to eq(3)
        end
      end

      describe '#clear_handlers' do
        it 'is deprecated, and removes the handlers of every family' do
          network.add_request_handler(&noop)
          network.add_response_handler(&noop)
          network.add_authentication_handler(&:cancel)

          expect { network.clear_handlers }.to have_deprecated(:network_clear_handlers)
          expect(connection.sent('network.removeIntercept').size).to eq(3)
        end
      end

      describe '#callbacks' do
        it 'is deprecated, and lists every handler with the intercept it added' do
          request = network.add_request_handler(&noop)
          auth = network.add_authentication(username: 'user', password: 'pass')

          expect {
            expect(network.callbacks).to eq(request => {'intercept' => connection.intercepts.first},
                                            auth => {'intercept' => connection.intercepts.last})
          }.to have_deprecated(:network_callbacks)
        end
      end

      describe '#continue_with_auth' do
        it 'is deprecated, and still answers the challenge it names' do
          expect { network.continue_with_auth('request-1', 'user', 'pass') }
            .to have_deprecated(:network_continue_with_auth)
          expect(connection.sent('network.continueWithAuth').first[:params])
            .to eq('request' => 'request-1', 'action' => 'provideCredentials',
                   'credentials' => {'type' => 'password', 'username' => 'user', 'password' => 'pass'})
        end
      end

      describe '#network' do
        it 'is deprecated for BiDi::Protocol::Network, and returns the old implementation' do
          expect { expect(network.network).to be_a BiDi::Network }.to have_deprecated(:network_bidi)
        end
      end

      describe '#bidi' do
        it 'is deprecated for BiDi::Protocol::Network, and returns the old implementation' do
          expect { expect(network.bidi).to be_a BiDi::Network }.to have_deprecated(:network_bidi)
        end
      end
    end
  end
end
