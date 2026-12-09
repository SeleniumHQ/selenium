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
    describe Timeouts do
      before do
        driver.navigate.to url_for('dynamic.html')
        driver.manage.timeouts.implicit_wait = 6
        driver.manage.timeouts.page_load = 2
        driver.manage.timeouts.script = 1.5
      end

      after do
        driver.manage.timeouts.implicit_wait = 0
        driver.manage.timeouts.page_load = 300
        driver.manage.timeouts.script = 30
      end

      it 'gets all the timeouts' do
        expect(driver.manage.timeouts.implicit_wait).to eq(6)
        expect(driver.manage.timeouts.page_load).to eq(2)
        expect(driver.manage.timeouts.script).to eq(1.5)
      end

      describe 'implicit waits' do
        it 'implicitlies wait for a single element' do
          driver.find_element(id: 'adder').click
          expect { driver.find_element(id: 'box0') }.not_to raise_error
        end

        it 'stills fail to find an element with implicit waits enabled' do
          driver.manage.timeouts.implicit_wait = 0.1
          expect { driver.find_element(id: 'box0') }.to raise_error(WebDriver::Error::NoSuchElementError)
        end

        it 'returns after first attempt to find one after disabling implicit waits' do
          driver.manage.timeouts.implicit_wait = 0
          expect { driver.find_element(id: 'box0') }.to raise_error(WebDriver::Error::NoSuchElementError)
        end

        it 'implicitlies wait until at least one element is found when searching for many' do
          add = driver.find_element(id: 'adder')

          add.click
          add.click

          expect(driver.find_elements(class_name: 'redbox')).not_to be_empty
        end

        it 'stills fail to find elements when implicit waits are enabled' do
          driver.manage.timeouts.implicit_wait = 0.1
          expect(driver.find_elements(class_name: 'redbox')).to be_empty
        end

        it 'returns after first attempt to find many after disabling implicit waits' do
          add = driver.find_element(id: 'adder')

          driver.manage.timeouts.implicit_wait = 0
          add.click

          expect(driver.find_elements(class_name: 'redbox')).to be_empty
        end
      end

      describe 'page load' do
        it 'times out if page takes too long to load' do
          expect { driver.navigate.to url_for('sleep?time=3') }.to raise_error(WebDriver::Error::TimeoutError)
        end

        it 'times out at the configured value',
           flaky: {browser: :safari, reason: 'safaridriver can return before the page starts loading'} do
          driver.manage.timeouts.page_load = 4
          started = Process.clock_gettime(Process::CLOCK_MONOTONIC)

          expect { driver.navigate.to url_for('sleep?time=8') }.to raise_error(WebDriver::Error::TimeoutError)
          expect(Process.clock_gettime(Process::CLOCK_MONOTONIC) - started).to be_between(4, 7)
        end

        it 'times out at the value the session started with' do
          driver = local_driver(timeouts: {page_load: 1000})

          expect { driver.navigate.to url_for('sleep?time=3') }.to raise_error(WebDriver::Error::TimeoutError)
        ensure
          # Safari runs one session at a time, and the after hook resets timeouts on the shared driver
          driver&.quit
        end

        it 'stops loading the page when it times out',
           pending_if: [{browser: :firefox, reason: 'geckodriver does not stop a page that timed out'},
                        {browser_family: :safari, reason: 'safaridriver does not stop a page that timed out'}] do
          expect { driver.navigate.to url_for('slowImage?time=5') }.to raise_error(WebDriver::Error::TimeoutError)

          expect(driver.execute_script('return document.readyState')).to eq('complete')
        end

        it 'times out if page takes too long to load after click',
           flaky: {browser_family: :chromium, bidi: true,
                   reason: 'A click navigation starting after 50 ms times out on the next command'},
           pending_if: {browser_family: :safari} do
          driver.navigate.to url_for('page_with_link_to_slow_loading_page.html')

          expect {
            driver.find_element(id: 'link-to-slow-loading-page').click
          }.to raise_error(WebDriver::Error::TimeoutError)
        end
      end
    end
  end # WebDriver
end # Selenium
