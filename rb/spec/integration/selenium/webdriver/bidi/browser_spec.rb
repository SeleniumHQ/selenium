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

require_relative '../spec_helper'

module Selenium
  module WebDriver
    class BiDi
      describe Browser, skip_unless: {bidi: true, reason: 'only executed when bidi is enabled'} do
        def browser
          return @browser if @browser

          expect { @browser = described_class.new(driver.bidi) }.to have_deprecated(%i[driver_bidi bidi_browser])
          @browser
        end

        it 'creates a user context',
           pending_if: {browser_family: :safari,
                        reason: 'Safari does not support BiDi user contexts or getClientWindows'} do
          user_context = browser.create_user_context
          expect(user_context).not_to be_nil
          expect(user_context['userContext']).to be_a String
        ensure
          browser.remove_user_context(user_context['userContext']) if user_context
        end

        it 'gets user contexts',
           pending_if: {browser_family: :safari,
                        reason: 'Safari does not support BiDi user contexts or getClientWindows'} do
          created_context_id = browser.create_user_context['userContext']
          all_context_ids = browser.user_contexts['userContexts'].map { |c| c['userContext'] }

          expect(all_context_ids).to include(created_context_id)
        ensure
          browser.remove_user_context(created_context_id) if created_context_id
        end

        it 'removes an user context',
           pending_if: {browser_family: :safari,
                        exception: {class: Error::WebDriverError, message: /User context creation is not implemented/},
                        reason: 'Safari does not support BiDi user contexts or getClientWindows'} do
          context_id_to_remove = browser.create_user_context['userContext']
          browser.remove_user_context(context_id_to_remove)
          all_ids_after_removal = browser.user_contexts['userContexts'].map { |c| c['userContext'] }

          expect(all_ids_after_removal).not_to include(context_id_to_remove)
        end

        it 'throws an error when removing the default user context' do
          expect {
            browser.remove_user_context('default')
          }.to raise_error(Error::WebDriverError, /\Ainvalid argument: /)
        end

        it 'throws an error when removing a non-existent user context',
           pending_if: {browser_family: :safari,
                        reason: 'Safari does not support BiDi user contexts or getClientWindows'} do
          expect {
            browser.remove_user_context('fake_context')
          }.to raise_error(Error::WebDriverError, /\Ano such user context: /)
        end

        it 'gets windows',
           pending_if: {browser_family: :safari,
                        reason: 'Safari does not support BiDi user contexts or getClientWindows'} do
          windows = browser.windows
          active_window = windows.first

          expect(active_window).to be_a(Selenium::WebDriver::BiDi::Browser::Window)
        end
      end
    end
  end
end
