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
    class BiDi
      describe Dispatcher do
        subject(:dispatcher) { described_class.new }

        let(:received) { Queue.new }

        after { dispatcher.close }

        def message(channel, depth)
          data = depth.times.reduce({'type' => 'undefined'}) { |value, _| {'type' => 'array', 'value' => [value]} }
          {'channel' => channel, 'data' => data, 'source' => {'realm' => 'r'}}
        end

        it 'logs a payload nested too deeply to decode as an error and keeps dispatching' do
          dispatcher.add_listener('script.message', Protocol::Script::MessageParameters) do |payload|
            received << payload.channel
          end

          expect {
            dispatcher.receive('script.message', message('deep', 5000))
            dispatcher.receive('script.message', message('shallow', 1))
            expect(received.pop(timeout: 5)).to eq('shallow')
          }.to have_error(:bidi, /Dropped a script\.message payload nested too deeply to read/)
          expect(received.pop(timeout: 0.2)).to be_nil
        end
      end
    end
  end
end
