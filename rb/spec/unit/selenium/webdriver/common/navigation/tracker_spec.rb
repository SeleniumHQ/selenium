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
require_relative '../network/network_spec_support'

module Selenium
  module WebDriver
    class Navigation
      describe Tracker do
        subject!(:tracker) { described_class.new(bridge, strategy) }

        let(:strategy) { 'normal' }
        let(:connection) { NetworkSpecSupport::RecordingConnection.new }
        let(:context_tree) { Struct.new(:windows) { def top_level(context) = windows.fetch(context, context) } }
        let(:bridge) do
          Struct.new(:bidi_browsing_context, :bidi_session, :bidi_script, :context_tree)
                .new(BiDi::Protocol::BrowsingContext.new(connection), BiDi::Protocol::Session.new(connection),
                     BiDi::Protocol::Script.new(connection), context_tree.new({'frame-1' => 'window-1'}))
        end

        def emit(event, navigation, context: 'window-1', timestamp: 1)
          params = {'context' => context, 'navigation' => navigation, 'timestamp' => timestamp,
                    'url' => 'https://example.com/'}
          connection.emit("browsingContext.#{event}", params)
        end

        def in_background(&block)
          Thread.new(&block).tap { |thread| thread.report_on_exception = false }
        end

        def document(time_origin, ready_state = 'complete')
          connection.results['script.evaluate'] = {
            'type' => 'success', 'realm' => 'realm-1',
            'result' => {'type' => 'string',
                         'value' => JSON.generate([time_origin, 'https://example.com/', ready_state])}
          }
        end

        it 'subscribes to the events of its page load strategy' do
          events = connection.sent('session.subscribe').flat_map { |payload| payload[:params]['events'] }
          expect(events).to contain_exactly('browsingContext.navigationStarted', 'browsingContext.load',
                                            'browsingContext.navigationFailed', 'browsingContext.navigationAborted')
        end

        describe '#await' do
          it 'returns once the navigation the command started has loaded' do
            thread = in_background { tracker.await('window-1', 2) { emit('navigationStarted', 'navigation-1') } }
            sleep 0.2

            expect(thread).to be_alive
            emit('load', 'navigation-1')
            expect(thread.join(5)).to be_truthy
          end

          context 'with eager' do
            let(:strategy) { 'eager' }

            it 'returns once the document has loaded' do
              thread = in_background { tracker.await('window-1', 2) { emit('navigationStarted', 'navigation-1') } }
              sleep 0.2

              expect(thread).to be_alive
              emit('domContentLoaded', 'navigation-1')
              expect(thread.join(5)).to be_truthy
            end
          end

          it 'waits for a navigation in a frame of the window' do
            thread = in_background do
              tracker.await('window-1', 2) { emit('navigationStarted', 'navigation-1', context: 'frame-1') }
            end
            sleep 0.2

            expect(thread).to be_alive
            emit('load', 'navigation-1', context: 'frame-1')
            expect(thread.join(5)).to be_truthy
          end

          it 'returns when the command starts no navigation' do
            expect(tracker.await('window-1', 2) { nil }).to be_nil
          end

          it 'waits for a navigation that starts within the time it is given' do
            thread = in_background do
              tracker.await('window-1', 2, start_within: 0.5) do
                in_background do
                  sleep 0.2
                  emit('navigationStarted', 'navigation-1')
                end
              end
            end
            sleep 0.4

            expect(thread).to be_alive
            emit('load', 'navigation-1')
            expect(thread.join(5)).to be_truthy
          end

          it 'does not wait for a navigation in another window' do
            expect(tracker.await('window-1', 2) { emit('navigationStarted', 'navigation-1', context: 'window-2') })
              .to be_nil
          end

          it 'does not wait for a navigation started before the command' do
            emit('navigationStarted', 'navigation-1')
            sleep 0.1

            expect(tracker.await('window-1', 2) { nil }).to be_nil
          end

          it 'waits for a command that always navigates to start one' do
            thread = in_background { tracker.await('window-1', 2, always_navigates: true) { nil } }
            sleep 0.2

            expect(thread).to be_alive
            emit('navigationStarted', 'navigation-1')
            emit('load', 'navigation-1')
            expect(thread.join(5)).to be_truthy
          end

          it 'raises when a command that always navigates starts none' do
            expect { tracker.await('window-1', 0.3, always_navigates: true) { nil } }
              .to raise_error(Error::TimeoutError)
          end

          it 'waits for the window when a command that always navigates also starts a frame navigation' do
            thread = in_background do
              tracker.await('window-1', 2, always_navigates: true) do
                emit('navigationStarted', 'navigation-1', context: 'frame-1')
                emit('navigationStarted', 'navigation-2', timestamp: 2)
              end
            end
            emit('load', 'navigation-1', context: 'frame-1')
            sleep 0.2

            expect(thread).to be_alive
            emit('load', 'navigation-2')
            expect(thread.join(5)).to be_truthy
          end

          it 'follows the navigation that replaced it' do
            thread = in_background do
              tracker.await('window-1', 2) do
                emit('navigationStarted', 'navigation-1')
                emit('navigationStarted', 'navigation-2', timestamp: 2)
                emit('navigationAborted', 'navigation-1', timestamp: 3)
              end
            end
            sleep 0.3

            expect(thread).to be_alive
            emit('load', 'navigation-2', timestamp: 4)
            expect(thread.join(5)).to be_truthy
          end

          it 'follows a replacement recorded after the failure in the same millisecond' do
            thread = in_background do
              tracker.await('window-1', 2) do
                emit('navigationStarted', 'navigation-1')
                emit('navigationAborted', 'navigation-1')
                in_background do
                  sleep 0.02
                  emit('navigationStarted', 'navigation-2')
                end
              end
            end
            sleep 0.3

            expect(thread).to be_alive
            emit('load', 'navigation-2')
            expect(thread.join(5)).to be_truthy
          end

          it 'returns when the navigation fails and nothing replaces it' do
            thread = in_background do
              tracker.await('window-1', 2) do
                emit('navigationStarted', 'navigation-1')
                emit('navigationFailed', 'navigation-1')
              end
            end

            expect(thread.join(5)).to be_truthy
          end

          it 'raises when the page does not load within the timeout' do
            expect { tracker.await('window-1', 0.3) { emit('navigationStarted', 'navigation-1') } }
              .to raise_error(Error::TimeoutError, 'timed out waiting for the page to load after 0.3 seconds')
          end
        end

        describe '#await_traversal' do
          it 'returns once the new document is ready' do
            document(1)
            thread = in_background do
              tracker.await_traversal('window-1', 2) do
                document(2, 'loading')
                emit('navigationStarted', 'navigation-1')
              end
            end
            sleep 0.2

            expect(thread).to be_alive
            document(2)
            expect(thread.join(5)).to be_truthy
          end

          it 'returns when the command starts no navigation' do
            document(1)

            expect(tracker.await_traversal('window-1', 2) { nil }).to be_nil
          end

          it 'raises when the window is closed' do
            connection.errors['script.evaluate'] = 'no such frame'

            expect { tracker.await_traversal('window-1', 2) { nil } }.to raise_error(Error::NoSuchWindowError)
          end
        end
      end
    end # Navigation
  end # WebDriver
end # Selenium
