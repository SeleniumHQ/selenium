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

module Selenium
  module WebDriver
    module SpecSupport
      class TestEnvironment
        REMOTE_DRIVER_ERRORS = [
          Net::ReadTimeout,
          Net::OpenTimeout,
          Errno::ECONNRESET,
          Errno::ECONNREFUSED
        ].freeze

        attr_reader :driver

        def initialize
          @create_driver_error = nil
          @create_driver_error_count = 0

          $LOAD_PATH.insert(0, root.join('bazel-bin/rb/lib').to_s) if File.exist?(root.join('bazel-bin/rb/lib'))
          WebDriver.logger.ignore(:logger_info)
          SeleniumManager.bin_path = root.join('bazel-bin/rb/bin').to_s if File.exist?(root.join('bazel-bin/rb/bin'))

          @driver = ENV.fetch('WD_SPEC_DRIVER', 'chrome').tr('-', '_').to_sym
          @driver_instance = nil
          @local_drivers = []
          @local_drivers_lock = Mutex.new
          @safari_pids = {}.compare_by_identity
          @remote_server = nil
          pin_driver_path
          ENV['SE_MANAGER_PATH'] = runfiles_path('SE_MANAGER_PATH') if ENV.key?('SE_MANAGER_PATH')
        end

        def print_env
          puts "\nRunning Ruby specs:\n\n"

          env = current_env.merge(ruby: RUBY_DESCRIPTION)

          just = current_env.keys.map { |e| e.to_s.size }.max
          env.each do |key, value|
            puts "#{key.to_s.rjust(just)}: #{value}"
          end

          puts "\n"
        end

        def browser
          if driver == :remote
            ENV.fetch('WD_REMOTE_BROWSER', 'chrome').tr('-', '_').to_sym
          else
            driver
          end
        end

        def browser_family
          case browser
          when :chrome, :edge
            :chromium
          when :safari, :safari_preview
            :safari
          else
            browser
          end
        end

        def browser_version
          ENV.fetch('WD_BROWSER_VERSION', 'stable')
        end

        def driver_instance
          @driver_instance ||= create_driver
        end

        def local_driver(...)
          # Only one browser session runs at a time; Safari cannot run two at all
          quit_driver
          instance = create_driver(...)
          @local_drivers_lock.synchronize { @local_drivers << instance }
          instance
        end

        def quit_driver
          @driver_instance&.quit
        rescue StandardError
          # good riddance
        ensure
          stop_safari(@safari_pids.delete(@driver_instance))
          @driver_instance = nil
        end

        def quit_local_drivers
          @local_drivers.each do |instance|
            instance.quit
          rescue StandardError
            # good riddance
          ensure
            stop_safari(@safari_pids.delete(instance))
          end
          @local_drivers.clear
        end

        def app_server
          @app_server ||= begin
            app_server = RackServer.new(root.join('common/src/web').to_s,
                                        certificates: root.join('common/certificates').to_s)
            app_server.start

            app_server
          end
        end

        def remote_server
          @remote_server ||= Selenium::Server.new(
            remote_server_jar,
            java: bazel_java,
            port: random_port,
            log_level: WebDriver.logger.debug? && 'FINE',
            background: true,
            timeout: 120,
            env: safari_diagnose_env,
            args: %w[--enable-managed-downloads true --detect-drivers false] + driver_configuration
          )
        end

        def driver_configuration
          options = build_options
          stereotype = {browserName: options.browser_name}
          stereotype[options.class::KEY] = {binary: browser_path} if browser_path

          config = ['--driver-configuration',
                    "display-name=#{browser} #{browser_version}",
                    'max-sessions=5']
          config << "webdriver-executable=#{driver_path}" if driver_path
          config << "stereotype=#{stereotype.to_json}"
          config
        end

        def driver_path
          env = {chrome: 'CHROMEDRIVER_BINARY', edge: 'MSEDGEDRIVER_BINARY', firefox: 'GECKODRIVER_BINARY'}[browser]
          runfiles_path(env) if env
        end

        def browser_path
          runfiles_path("#{browser.to_s.upcase}_BINARY")
        end

        def bazel_java
          return unless ENV.key?('WD_BAZEL_JAVA_LOCATION')

          # $(JAVA) is an exec path (external/<repo>/...); strip the prefix to a canonical rlocation
          # path, and fall back to the raw path on a lookup miss so we never realpath nil.
          java_path = File.read(File.expand_path(ENV.fetch('WD_BAZEL_JAVA_LOCATION'))).chomp.sub(%r{^external/}, '')
          resolved = runfiles.rlocation(java_path) || java_path

          # Resolve the JDK symlink to its real path to dodge a Windows JVM bug mapping lib\modules.
          Platform.windows? && File.exist?(resolved) ? File.realpath(resolved) : resolved
        end

        def rbe?
          ENV['REMOTE_BUILD'] == '1'
        end

        def reset_remote_server
          begin
            @remote_server&.stop
          rescue StandardError => e
            WebDriver.logger.warn("Remote server stop failed: #{e.class}: #{e.message}")
          ensure
            @remote_server = nil
          end
          remote_server
        end

        def remote_server?
          @remote_server&.status_ok?
        end

        def ensure_grid
          return if remote_server?

          reset_remote_server.start
        end

        def remote_server_jar
          jar = 'java/src/org/openqa/selenium/grid/selenium_server_deploy.jar'
          test_jar = Pathname.new(Dir.pwd).join(jar)
          built_jar = root.join("bazel-bin/#{jar}")
          jar = if File.exist?(test_jar) && ENV['DOWNLOAD_SERVER'].nil?
                  test_jar
                elsif File.exist?(built_jar) && ENV['DOWNLOAD_SERVER'].nil?
                  built_jar
                else
                  Selenium::Server.download
                end

          WebDriver.logger.info "Server Location: #{jar}"
          jar.to_s
        end

        def quit
          @app_server&.stop

          @remote_server&.stop
          FileUtils.rm_rf(@download_directory) if @download_directory

          @driver_instance = @app_server = @remote_server = @download_directory = nil
        end

        def url_for(filename, secure: false)
          app_server.where_is filename, secure: secure
        end

        def root
          # prefer #realpath over #expand_path to avoid problems with UNC
          # see https://bugs.ruby-lang.org/issues/13515
          @root ||= Pathname.new('../../../../../../../').realpath(__FILE__)
        end

        def create_driver(listener: nil, http_client: nil, service: nil, **)
          check_for_previous_error
          http_client ||= Remote::Http::Default.new(read_timeout: 60)
          @safari_pairing_attempts ||= 0

          opts = {options: build_options(**), listener: listener, http_client: http_client, service: service}.compact
          running_safari = running_safari_pids
          instance = new_driver_instance(**opts)
          @safari_pids[instance] = running_safari_pids - running_safari
          @safari_pairing_attempts = 0
          @create_driver_error_count -= 1 unless @create_driver_error_count.zero?
          instance
        rescue StandardError => e
          retry if safari_pairing_retry?(e)
          @create_driver_error = e
          @create_driver_error_count += 1
          raise e
        end

        private

        # The class-level path also reaches the services that specs build themselves.
        def pin_driver_path
          path = driver_path
          return unless path

          WebDriver::Service.send(browser).class.driver_path = path
        end

        def new_driver_instance(**)
          method = :"#{driver}_driver"
          instance = private_methods.include?(method) ? send(method, **) : WebDriver::Driver.for(driver, **)
          print_driver_version(instance)

          instance
        end

        def print_driver_version(instance)
          return if @driver_version_printed

          path = instance.instance_variable_get(:@service_manager)&.instance_variable_get(:@executable_path)
          return unless path

          @driver_version_printed = true
          version = IO.popen([path, '--version'], &:read).lines.first
          puts "#{version}\n" if version
        rescue StandardError => e
          WebDriver.logger.warn("could not read driver version from #{path}: #{e.message}")
        end

        def build_options(**opts)
          opts[:binary] ||= browser_path if browser_path
          options_method = :"#{browser}_options"
          if private_methods.include?(options_method)
            send(options_method, **opts)
          else
            WebDriver::Options.send(browser, **opts)
          end
        end

        def current_env
          {
            browser: browser,
            driver: driver,
            version: browser_version,
            platform: Platform.os,
            ci: Platform.ci,
            rbe: rbe?
          }
        end

        MAX_ERRORS = 4

        # Safari Driver is slow to release previous sessions especially on Grid.
        SAFARI_PAIRING_RETRIES = 5
        SAFARI_PAIRING_INTERVAL = 1

        def safari_pairing_retry?(error)
          msg = 'instance is already paired'
          return false unless browser.to_s.include?('safari') && error.message.to_s.include?(msg)
          return false if @safari_pairing_attempts >= SAFARI_PAIRING_RETRIES

          @safari_pairing_attempts += 1
          WebDriver.logger.warn("Safari pairing busy; retry #{@safari_pairing_attempts}/#{SAFARI_PAIRING_RETRIES}")
          sleep SAFARI_PAIRING_INTERVAL
          true
        end

        class DriverInstantiationError < StandardError
        end

        def check_for_previous_error
          return unless @create_driver_error && @create_driver_error_count >= MAX_ERRORS

          msg = "previous #{@create_driver_error_count} instantiations of driver #{driver.inspect} failed,"
          msg += " not trying again (#{@create_driver_error.message})"

          raise DriverInstantiationError, msg, @create_driver_error.backtrace
        end

        def remote_driver(**)
          attempts = 0
          begin
            attempts += 1
            ensure_grid unless ENV['WD_REMOTE_URL']
            url = ENV.fetch('WD_REMOTE_URL', remote_server.webdriver_url)
            WebDriver::Driver.for(:remote, url: url, **)
          rescue *REMOTE_DRIVER_ERRORS => e
            raise if attempts > 1

            WebDriver.logger.warn("Remote driver failed (#{e.class}: #{e.message}); restarting grid and retrying")
            reset_remote_server.start unless ENV['WD_REMOTE_URL']
            retry
          end
        end

        def chrome_driver(service: nil, **)
          service ||= WebDriver::Service.chrome
          service.args << '--disable-build-check' if ENV['DISABLE_BUILD_CHECK']
          WebDriver::Driver.for(:chrome, service: service, **)
        end

        def edge_driver(service: nil, **)
          service ||= WebDriver::Service.edge
          service.args << '--disable-build-check' if ENV['DISABLE_BUILD_CHECK']
          WebDriver::Driver.for(:edge, service: service, **)
        end

        def safari_driver(service: nil, **)
          WebDriver::Driver.for(:safari, service: service || safari_service, **)
        end

        def safari_preview_driver(service: nil, **)
          WebDriver::Driver.for(:safari, service: service || safari_service, **)
        end

        def safari_service
          WebDriver::Service.safari(env: safari_diagnose_env)
        end

        # rules_ruby points HOME at TEST_TMPDIR, and safaridriver writes no --diagnose logs without the real HOME
        def safari_diagnose_env
          return unless ENV.key?('SE_DEBUG') && browser.to_s.start_with?('safari')

          {'HOME' => Dir.home(ENV.fetch('USER'))}
        end

        # Ending a session leaves the Safari app running, and every new session launches another one
        def running_safari_pids
          return [] unless browser_family == :safari && ENV['WD_REMOTE_URL'].nil?

          app = browser == :safari_preview ? 'Safari Technology Preview' : 'Safari'
          IO.popen(%w[ps -axo pid=,args=], &:readlines).filter_map do |line|
            pid, args = line.strip.split(' ', 2)
            pid.to_i if args&.match?(%r{/MacOS/#{app} -.*--automation})
          end
        end

        def stop_safari(pids)
          pids&.each do |pid|
            Process.kill('TERM', pid)
          rescue Errno::ESRCH
            nil
          end
        end

        def chrome_options(args: [], **opts)
          opts[:web_socket_url] = true if ENV['WEBDRIVER_BIDI'] && !opts.key?(:web_socket_url)
          args << '--headless' if ENV['HEADLESS']
          args << '--no-sandbox' unless Platform.windows?
          args << '--disable-dev-shm-usage' if GlobalTestEnv.rbe?
          opts[:args] = args
          opts[:prefs] = {'download.default_directory': download_directory}.merge(opts[:prefs] || {})
          WebDriver::Options.chrome(**opts)
        end

        def edge_options(args: [], **opts)
          opts[:web_socket_url] = true if ENV['WEBDRIVER_BIDI'] && !opts.key?(:web_socket_url)
          args << '--headless' if ENV['HEADLESS']
          args << '--no-sandbox' unless Platform.windows?
          args << '--disable-dev-shm-usage' if GlobalTestEnv.rbe?
          opts[:args] = args
          opts[:prefs] = {'download.default_directory': download_directory}.merge(opts[:prefs] || {})
          WebDriver::Options.edge(**opts)
        end

        def firefox_options(args: [], **opts)
          opts[:web_socket_url] = true if ENV['WEBDRIVER_BIDI'] && !opts.key?(:web_socket_url)
          args << '--headless' if ENV['HEADLESS']
          opts[:prefs] = {'browser.download.folderList': 2, 'browser.download.dir': download_directory}
                         .merge(opts[:prefs] || {})
          WebDriver::Options.firefox(args: args, **opts)
        end

        # Keeps specs that download files out of the user's real Downloads folder
        def download_directory
          return @download_directory if @download_directory

          directory = Dir.mktmpdir('selenium-downloads')
          @download_directory = Platform.windows? ? Platform.windows_path(directory) : directory
        end

        def ie_options(**opts)
          opts[:require_window_focus] = true
          WebDriver::Options.ie(**opts)
        end

        def safari_preview_options(**opts)
          WebDriver::Safari.technology_preview!
          opts[:web_socket_url] = true if ENV['WEBDRIVER_BIDI'] && !opts.key?(:web_socket_url)
          WebDriver::Options.safari(**opts)
        end

        def random_port
          addr = Socket.getaddrinfo(Platform.localhost, 0, Socket::AF_INET, Socket::SOCK_STREAM)
          addr = Socket.pack_sockaddr_in(0, addr[0][3])
          sock = Socket.new(Socket::AF_INET, Socket::SOCK_STREAM, 0)
          sock.bind(addr)

          sock.local_address.ip_port
        ensure
          sock.close
        end

        def runfiles
          @runfiles ||= begin
            require 'bazel/runfiles'
            Bazel::Runfiles.create
          end
        end

        def runfiles_path(env_key)
          value = ENV.fetch(env_key, nil)
          return if value.nil? || value.empty? # a cleared --test_env passes "", which rlocation rejects
          return value if File.exist?(value) # honor an on-disk override for local runs without runfiles

          runfiles.rlocation(value) || raise("runfiles could not resolve #{env_key}=#{value.inspect}")
        end
      end
    end # SpecSupport
  end # WebDriver
end # Selenium
