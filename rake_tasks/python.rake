# frozen_string_literal: true

require 'find'

def python_version
  SeleniumRake.version('python')
end

def uv_pip_install(*args)
  # uv --system ignores an active venv, so only fall back to it when there is none
  args << '--system' unless ENV['VIRTUAL_ENV'] || ENV['CONDA_PREFIX'] || Dir.exist?('.venv')
  Bazel.execute('run', ['--', 'pip', 'install', *args], '@multitool//tools/uv:cwd')
end

unless defined?(MANAGER_PYTHON_WHEEL_TARGETS)
  # Each package fans out to one wheel per platform tag it supports, so build the
  # `wheels` filegroup rather than naming individual wheels here.
  MANAGER_PYTHON_WHEEL_TARGETS = %w[
    //py/selenium-manager-linux-x86-64:wheels
    //py/selenium-manager-linux-aarch64:wheels
    //py/selenium-manager-macos:wheels
    //py/selenium-manager-windows-x86:wheels
    //py/selenium-manager:wheels
  ].freeze
end

desc 'Build Python wheel and sdist with optional arguments'
task :build do |_task, arguments|
  args = arguments.to_a
  Bazel.execute('build', args, '//py:selenium-wheel')
  Bazel.execute('build', args, '//py:selenium-sdist')
end

desc 'Validate Python release credentials'
task :check_credentials do |_task, arguments|
  nightly = arguments.to_a.include?('nightly')
  token_env = nightly ? 'TWINE_NIGHTLY_PASSWORD' : 'TWINE_PASSWORD'
  section = nightly ? 'testpypi' : 'pypi'

  pypirc = File.join(Dir.home, '.pypirc')
  has_pypirc = File.exist?(pypirc) && File.read(pypirc).match?(/^\[#{section}\]/m)
  has_env = ENV.fetch(token_env, nil) && !ENV[token_env].empty?
  raise "Missing PyPI credentials: set #{token_env} or configure ~/.pypirc" unless has_pypirc || has_env
end

desc 'Release Python wheel and sdist to pypi'
task :release do |_task, arguments|
  nightly = arguments.to_a.include?('nightly')
  config = arguments.to_a.include?('rbe') ? 'rbe_release' : 'release'

  Rake::Task['py:check_credentials'].invoke(*arguments.to_a)

  if nightly
    puts 'Updating Python version to nightly...'
    Rake::Task['py:version'].invoke('nightly')
    # Each nightly publish needs its own version; the committed one is dev0
    SeleniumRake.write_version('python', python_version.sub(/dev0$/, "dev#{Time.now.strftime('%Y%m%d%H%M')}"))
    ENV['TWINE_PASSWORD'] = ENV.fetch('TWINE_NIGHTLY_PASSWORD', nil)
  end

  command = nightly ? '//py:selenium-release-nightly' : '//py:selenium-release'
  puts "Running Python release command: #{command}"
  Bazel.execute('run', ["--config=#{config}"], command)
end

desc 'Verify Python package is published on PyPI'
task :verify do
  SeleniumRake.verify_package_published("https://pypi.org/pypi/selenium/#{python_version}/json")
end

desc 'Install dependencies and copy generated files for local development (`./go py:local_dev all` copies everything)'
task :local_dev, [:all] do |_task, arguments|
  uv_pip_install('-r', 'py/requirements_lock.txt')
  Bazel.execute('build', [], %w[//py:selenium-wheel //py:version-py-release])
  FileUtils.rm_f('py/selenium/_version.py')
  FileUtils.cp(File.realpath('bazel-bin/py/release/selenium/_version.py'), 'py/selenium/_version.py')

  bazel_bin = 'bazel-bin/py/selenium/webdriver'
  lib_path = 'py/selenium/webdriver'

  if arguments[:all] == 'all'
    dirs = Dir.children(bazel_bin)
    files = []
  else
    dirs = %w[common/bidi common/_bidi common/devtools]
    files = %w[
      remote/getAttribute.js remote/isDisplayed.js remote/findElements.js remote/accessibilitySnapshot.js
      common/mutation-listener.js common/bidi-mutation-listener.js
      common/linux-x86_64/selenium-manager common/linux-arm64/selenium-manager
      common/macos/selenium-manager common/windows/selenium-manager.exe
    ]
  end

  dirs.each do |dir|
    src_dir = "#{bazel_bin}/#{dir}"
    dest_dir = "#{lib_path}/#{dir}"

    FileUtils.rm_rf(dest_dir)
    # Restore any git tracked files in the directory we just deleted
    SeleniumRake.git.checkout_file('HEAD', dest_dir) unless SeleniumRake.git.ls_files(dest_dir).empty?

    # Copy each file individually to resolve Bazel's cache symlinks
    Dir.glob(File.join(src_dir, '**', '*')).each do |src|
      next unless File.file?(src)

      dest = File.join(dest_dir, src.delete_prefix("#{src_dir}/"))
      FileUtils.mkdir_p(File.dirname(dest))
      FileUtils.cp(File.realpath(src), dest)
    end
  end

  files.each do |file|
    dest = "#{lib_path}/#{file}"
    FileUtils.mkdir_p(File.dirname(dest))
    FileUtils.rm_f(dest)
    FileUtils.cp(File.realpath("#{bazel_bin}/#{file}"), dest)
  end
end

desc 'Generate and stage Python documentation'
task :docs do |_task, arguments|
  if python_version.include?('dev') && !arguments.to_a.include?('force')
    abort('Aborting documentation update: nightly versions should not update docs.')
  end

  Rake::Task['py:docs_generate'].invoke

  FileUtils.mkdir_p('build/docs/api')
  FileUtils.cp_r('bazel-bin/py/docs/_build/html/.', 'build/docs/api/py')
end

desc 'Generate Python documentation without staging'
task :docs_generate do
  puts 'Generating Python documentation'

  FileUtils.rm_rf('build/docs/api/py/')

  # Generate API listing, deprecation data, and stub files in source tree
  Bazel.execute('run', [], '//py:generate-api-listing')
  Bazel.execute('run', [], '//py:generate-deprecations')
  Bazel.execute('run', [], '//py:sphinx-autogen')

  # Build docs (outputs to bazel-bin)
  Bazel.execute('build', [], '//py:docs')
end

desc 'Install Python wheel locally'
task :install do
  Bazel.execute('build', [], '//py:selenium-wheel')
  wheels = Dir.glob('bazel-bin/py/selenium-*.whl')
  raise 'No Python wheel found in bazel-bin/py' if wheels.empty?

  uv_pip_install(*wheels)
end

desc 'Pin Python dependencies'
task :pin do
  Bazel.execute('run', [], '//py:requirements.update')
end

desc 'Update Python dependencies to latest versions within specified range'
task :update do
  Bazel.execute('run', ['--', '--upgrade'], '//py:requirements.update')
end

desc 'Update Python changelog'
task :changelogs do
  header = "Selenium #{python_version}"
  SeleniumRake.update_changelog(python_version, 'python', 'py/selenium/webdriver', 'py/CHANGES', header)
end

desc 'Update Python version'
task :version, [:version] do |_task, arguments|
  old_version = python_version
  new_version = SeleniumRake.updated_version(old_version, arguments[:version], '.dev0')
  puts "Updating Python from #{old_version} to #{new_version}"
  SeleniumRake.write_version('python', new_version)
end

desc 'Release selenium-manager Python packages to PyPI (use dry-run to build without uploading)'
task :release_manager do |_task, arguments|
  args = arguments.to_a
  nightly = args.include?('nightly')
  dry_run = args.include?('dry-run')
  config = args.include?('rbe') ? 'rbe_release' : 'release'
  Rake::Task['py:check_credentials'].invoke(*args) unless dry_run

  if nightly
    # The manager wheels take the binding's version. Reuse a nightly version that
    # py:release already stamped, so the manager matches the selenium wheel beside it.
    unless python_version.match?(/dev\d{12}$/)
      Rake::Task['py:version'].invoke('nightly')
      SeleniumRake.write_version('python', python_version.sub(/dev0$/, "dev#{Time.now.strftime('%Y%m%d%H%M')}"))
    end
    ENV['TWINE_PASSWORD'] = ENV.fetch('TWINE_NIGHTLY_PASSWORD', nil)
  end

  if dry_run
    MANAGER_PYTHON_WHEEL_TARGETS.each do |target|
      puts "Dry-run: #{target}"
      Bazel.execute('build', ["--config=#{config}"], target)
    end
    next
  end

  command = nightly ? '//py:selenium-manager-release-nightly' : '//py:selenium-manager-release'
  puts "Running selenium-manager Python release command: #{command}"
  Bazel.execute('run', ["--config=#{config}"], command)
end

desc 'Format Python code with ruff'
task :format do
  puts '  Running ruff format...'
  Bazel.execute('run', [], '//py:ruff-format')
end

desc 'Run Python linters (ruff format, ruff check --no-fix, mypy)'
task :lint do
  SeleniumRake.aggregate_errors(
    ruff_format: -> { Rake::Task['py:format'].invoke },
    ruff_check: -> { Bazel.execute('run', ['--', '--no-fix'], '//py:ruff-check') },
    mypy: -> { Bazel.execute('run', [], '//py:mypy') },
    generated_bidi: -> { Bazel.execute('test', [], '//py:generated-bidi-lint') }
  )
end
