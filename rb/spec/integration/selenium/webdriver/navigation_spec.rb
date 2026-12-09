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
module Selenium
  module WebDriver
    describe Navigation do
      it 'navigates back and forward' do
        form_title = 'We Leave From Here'
        result_title = 'We Arrive Here'
        form_url = url_for 'formPage.html'
        result_url = url_for 'resultPage.html'

        driver.navigate.to form_url
        expect(driver.title).to eq(form_title)

        driver.find_element(id: 'imageButton').click
        wait.until { driver.title != form_title }

        expect(driver.current_url).to include(result_url)
        expect(driver.title).to eq(result_title)

        driver.navigate.back

        expect(driver.current_url).to include(form_url)
        expect(driver.title).to eq(form_title)

        driver.navigate.forward
        expect(driver.current_url).to include(result_url)
        expect(driver.title).to eq(result_title)
      end

      it 'refreshes the page' do
        changed_title = 'Changed'

        driver.navigate.to url_for('javascriptPage.html')
        driver.find_element(link_text: 'Change the page title!').click
        expect(driver.title).to eq(changed_title)

        driver.navigate.refresh
        wait.until { driver.title != changed_title }

        expect(driver.title).to eq('Testing Javascript')
      end

      it 'waits for the page a clicked link goes to',
         flaky: {browser_family: :safari, reason: 'safaridriver does not always wait for it'} do
        driver.navigate.to url_for('xhtmlTest.html')
        driver.execute_script("document.getElementById('linkId').href = 'slowImage?time=2'")
        driver.find_element(id: 'linkId').click

        expect(driver.current_url).to include('slowImage')
        expect(driver.execute_script('return document.readyState')).to eq('complete')
      end

      it 'waits for the page when a clicked link turns into a download',
         flaky: {browser: :safari, reason: 'safaridriver can lose the page that started the download'} do
        driver.navigate.to url_for('xhtmlTest.html')
        driver.execute_script("document.getElementById('linkId').href = 'attachment'")
        driver.find_element(id: 'linkId').click

        expect(driver.title).to eq('XHTML Test Page')
      end

      it 'waits for the page a submitted form goes to',
         flaky: [{browser: :firefox, reason: 'geckodriver does not always wait for it'},
                 {browser_family: :safari, reason: 'safaridriver does not always wait for it'}] do
        driver.navigate.to url_for('formPage.html')
        driver.execute_script(<<~JS)
          const form = document.forms.image;
          form.action = 'slowImage';
          form.insertAdjacentHTML('beforeend', '<input type="hidden" name="time" value="2">');
        JS
        driver.find_element(id: 'imageButton').submit

        expect(driver.current_url).to include('slowImage')
        expect(driver.execute_script('return document.readyState')).to eq('complete')
      end

      it 'follows a page that replaces its navigation while it loads' do
        driver.navigate.to url_for('redirectWhileLoading.html')

        expect(driver.current_url).to eq(url_for('sleep?time=1'))
        expect(driver.find_element(tag_name: 'body').text).to eq('Slept for 1')
      end

      it 'navigates to a fragment of the current page' do
        driver.navigate.to url_for('formPage.html')
        driver.navigate.to url_for('formPage.html#checky')

        expect(driver.current_url).to eq(url_for('formPage.html#checky'))
      end

      it 'navigates to a fragment of the current page by a URL written another way' do
        driver.navigate.to url_for('formPage.html')
        driver.navigate.to url_for('xhtmlTest/../formPage.html#checky')

        expect(driver.current_url).to eq(url_for('formPage.html#checky'))
      end

      it 'navigates to a fragment of the window from inside a frame' do
        driver = local_driver(timeouts: {page_load: 5000})
        driver.navigate.to url_for('iframes.html')
        driver.switch_to.frame(0)
        driver.navigate.to url_for('iframes.html#x')

        expect(driver.current_url).to eq(url_for('iframes.html#x'))
      end

      it 'raises when the server refuses the connection',
         pending_if: {browser_family: :safari, reason: 'safaridriver does not raise for a network error'} do
        port = TCPServer.open('127.0.0.1', 0).then { |server| server.addr[1].tap { server.close } }

        expect { driver.navigate.to "http://127.0.0.1:#{port}/" }.to raise_error(Error::UnknownError)
      end

      it 'returns when the page turns into a download',
         flaky: {browser: :safari, reason: 'safaridriver does not always stay on the page'},
         skip_if: {browser: :firefox, reason: 'geckodriver waits for the page load timeout'} do
        driver.navigate.to url_for('formPage.html')
        driver.navigate.to url_for('attachment')

        expect(driver.title).to eq('We Leave From Here')
      end

      it 'waits for a page a script navigates to before the next command',
         pending_if: {browser_family: :safari, reason: 'safaridriver does not wait for a navigation in progress'},
         skip_if: {browser: :firefox, reason: 'geckodriver does not wait for a navigation in progress'} do
        driver.navigate.to url_for('formPage.html')
        driver.execute_script("location.href = 'slowImage?time=2'")
        sleep 0.2

        expect(driver.execute_script('return document.readyState')).to eq('complete')
      end

      it 'does not wait for a page a script restores from history' do
        driver = local_driver(timeouts: {page_load: 5000})
        driver.navigate.to url_for('formPage.html')
        driver.navigate.to url_for('xhtmlTest.html')
        driver.execute_script('history.back()')
        sleep 0.2

        expect(driver.title).to eq('We Leave From Here')
      end

      context 'when a page opens a prompt while it loads' do
        let(:driver) { local_driver(unhandled_prompt_behavior: :ignore, timeouts: {page_load: 5000}) }

        it 'returns with the prompt open after navigating' do
          driver.navigate.to url_for('pageWithOnLoad.html')

          expect(driver.switch_to.alert.text).to eq('onload')
        end

        it 'returns with the prompt open after a click',
           pending_if: {browser_family: :safari, reason: 'safaridriver does not wait for the page a click opens'} do
          driver.navigate.to url_for('alerts.html')
          driver.find_element(id: 'open-page-with-onload-alert').click

          expect(driver.switch_to.alert.text).to eq('onload')
        end

        it 'raises for a prompt that is open when navigating to a fragment' do
          driver.navigate.to url_for('pageWithOnLoad.html')

          expect { driver.navigate.to url_for('pageWithOnLoad.html#x') }.to raise_error(Error::UnexpectedAlertOpenError)
        end

        it 'waits for the rest of the page once the prompt is handled' do
          driver.navigate.to url_for('pageWithOnLoad.html')
          driver.switch_to.alert.accept

          expect(driver.execute_script('return document.readyState')).to eq('complete')
        end
      end

      describe 'page load strategy' do
        it 'reports normal when none was given',
           pending_if: {browser_family: :safari, reason: 'safaridriver does not return pageLoadStrategy'} do
          expect(driver.capabilities.page_load_strategy).to eq('normal')
        end

        it 'reports the one it was given' do
          driver = local_driver(page_load_strategy: :eager)

          expect(driver.capabilities.page_load_strategy).to eq('eager')
        end

        it 'does not wait for images with eager' do
          driver = local_driver(page_load_strategy: :eager)
          driver.navigate.to url_for('slowImage?time=3')

          expect(driver.execute_script('return document.readyState')).to eq('interactive')
        end
      end

      context 'with more than one window' do
        let!(:original_window) { driver.window_handle }

        after { reset_windows(keep: original_window) }

        it 'raises when the current window is closed' do
          driver.switch_to.new_window(:tab)
          driver.close

          expect { driver.navigate.to url_for('formPage.html') }.to raise_error(Error::NoSuchWindowError)
          expect { driver.navigate.back }.to raise_error(Error::NoSuchWindowError)
          expect { driver.navigate.forward }.to raise_error(Error::NoSuchWindowError)
        end

        it 'raises on refresh when the current window is closed' do
          driver.switch_to.new_window(:tab)
          driver.close

          expect { driver.navigate.refresh }.to raise_error(Error::NoSuchWindowError)
        end
      end
    end
  end # WebDriver
end # Selenium
