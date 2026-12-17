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

require_relative 'spec_helper'
require 'selenium/webdriver/bidi/protocol'

module Selenium
  module WebDriver
    describe Alert, skip_unless: {bidi: true, reason: 'only executed when bidi is enabled'} do
      it 'leaves beforeunload for the remote end to accept' do
        prompts = Queue.new
        browsing_context = BiDi::Protocol::BrowsingContext.new(driver)
        browsing_context.add_user_prompt_opened_listener { |prompt| prompts << [:opened, prompt.type, prompt.handler] }
        browsing_context.add_user_prompt_closed_listener { |prompt| prompts << [:closed, prompt.type, prompt.accepted] }
        events = %w[browsingContext.userPromptOpened browsingContext.userPromptClosed]
        BiDi::Protocol::Session.new(driver).subscribe(events: events)
        driver.navigate.to url_for('pageWithOnBeforeUnloadMessage.html')
        driver.find_element(tag_name: 'body').send_keys('a')

        driver.navigate.to url_for('alerts.html')

        expect(prompts.pop(timeout: 5)).to eq(%i[opened beforeunload accept])
        expect(prompts.pop(timeout: 5)).to eq([:closed, :beforeunload, true])
        expect(driver.title).to eq('Testing Alerts')
      end

      it 'says why the Alert API finds no alert when the unhandled prompt behavior is accept' do
        driver = local_driver(unhandled_prompt_behavior: :accept)
        driver.navigate.to url_for('alerts.html')
        driver.find_element(id: 'alert').click

        expect { driver.switch_to.alert }.to raise_error(Error::WebDriverError, /"accept" closes every alert/)
        expect(driver.title).to eq('Testing Alerts')
      end
    end
  end # WebDriver
end # Selenium
