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

require 'rubygems'
require 'time'
require 'rspec'

require 'selenium-webdriver'
require_relative 'spec_support'
require_relative '../../../rspec_matchers'

include Selenium

GlobalTestEnv = WebDriver::SpecSupport::TestEnvironment.new

class SeleniumTestListener
  def example_finished(notification)
    exception = notification.example.exception
    return if exception.nil? || assertion_failure?(exception)

    GlobalTestEnv.quit_driver
  end

  private

  # aggregate_failures wraps an example's errors, so check each one
  def assertion_failure?(exception)
    return exception.all_exceptions.all? { |error| assertion_failure?(error) } if exception.respond_to?(:all_exceptions)

    exception.is_a?(RSpec::Expectations::ExpectationNotMetError) ||
      exception.is_a?(RSpec::Core::Pending::PendingExampleFixedError)
  end
end

def create_guards(example)
  guards = WebDriver::Support::Guards.new(example, bug_tracker: 'https://github.com/SeleniumHQ/selenium/issues')
  guards.add_condition(:driver, GlobalTestEnv.driver)
  guards.add_condition(:browser, GlobalTestEnv.browser)
  guards.add_condition(:browser_family, GlobalTestEnv.browser_family)
  guards.add_condition(:ci, WebDriver::Platform.ci)
  guards.add_condition(:platform, WebDriver::Platform.os)
  guards.add_condition(:headless, !ENV['HEADLESS'].nil?)
  guards.add_condition(:bidi, !ENV['WEBDRIVER_BIDI'].nil?)
  guards.add_condition(:rbe, GlobalTestEnv.rbe?)
  guards.add_condition(:pinned, !GlobalTestEnv.driver_path.nil?)
  guards.add_condition(:version, GlobalTestEnv.browser_version)
  guards
end

# resolves to error instead of pending if provided exception values do not match
def resolve_pending_exception(procsy, guard)
  example = procsy.example
  exception = example.exception

  if exception.nil?
    RSpec::Core::Pending.mark_pending!(example, guard.message)
    RSpec::Core::Pending.mark_fixed!(example)
    raise RSpec::Core::Pending::PendingExampleFixedError
  elsif guard.matches_exception?(exception)
    RSpec::Core::Pending.mark_pending!(example, guard.message)
    example.display_exception = exception
  else
    expected = guard.guarded[:exception]
    example.display_exception = exception.exception(
      "#{exception.message}\n\nExpected test to fail with " \
      "#{expected[:class]}: #{expected[:message]&.inspect}; #{guard.message}"
    )
  end
end

RSpec.configure do |c|
  c.define_derived_metadata do |meta|
    # Examples can opt out with `aggregate_failures: false` when a precondition must stop them early
    meta[:aggregate_failures] = true unless meta.key?(:aggregate_failures)
  end

  c.reporter.register_listener(SeleniumTestListener.new, :example_finished)

  c.include(WebDriver::SpecSupport::Helpers)

  c.before(:suite) do
    GlobalTestEnv.ensure_grid if GlobalTestEnv.driver == :remote && ENV['WD_REMOTE_URL'].nil?
    GlobalTestEnv.print_env
  end

  c.after(:suite) do
    GlobalTestEnv.quit_driver
  end

  c.after do
    GlobalTestEnv.quit_local_drivers
  end

  c.filter_run_when_matching :focus
  c.run_all_when_everything_filtered = true
  c.default_formatter = c.files_to_run.count > 1 ? 'progress' : 'doc'

  # `c.around` would run inside RSpec's own aggregate_failures hook, before it sets the example's exception
  c.hooks.register(:append, :around, :example) do |procsy|
    @guards = create_guards(procsy)

    # our `c.before` hook runs here before the example body
    procsy.run

    guard = @guards.pending_exception_guard
    resolve_pending_exception(procsy, guard) if guard
  end

  # separate c.before hook needed to support traditional skip and pending resolutions
  c.before do
    results = @guards.disposition
    send(*results) if results
  end
end

WebDriver::Platform.exit_hook { GlobalTestEnv.quit }

$stdout.sync = true
