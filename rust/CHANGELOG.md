0.4.55
======
* Find the cached Grid jar in the offline fallback (#18392)

0.4.54
======
* Write se-metadata.json atomically (#18200)

0.4.53
======
* fix(#18263): keep Selenium Manager stderr empty in --output json (#18268)
* Fix Firefox and Electron download URLs on Windows arm64 (#18285)
* Restrict Selenium Manager stats to vetted values before sending to Plausible (#17892)

0.4.52
======
* stop resolving a Java runtime on --grid so the jar lookup no longer depends on a JRE download (#18157)
* Update Selenium Manager dependencies (#18202)
* Remove fs2 crate and use standard mechanism for file lock (#18203)
* Use sevenz_rust2 create instead of sevenz_rust (unmaintained) (#18204)
* return the cached artifact once the lock is held instead of re-downloading (#18206)
* Validate TLS certificates in Selenium Manager HTTP client (#18220)
* Add opt-in insecure mode to Selenium Manager (#18222)
* Create Selenium Manager HTTP client on first use and explain TLS certificate errors (#18224)

0.4.51
======
* Degrade to empty metadata when the cache cannot be read (#18101)
* configure the Chrome sandbox after unpacking a Chrome for Testing build on Windows (#18139)

0.4.50
======
* Show a proper error message if we can't open metdata_path (#18087)

0.4.49
======
* fix Windows architecture detection under WOW64 (#17987)
* Add license and notice links to Selenium Manager help (#17986)
* Add support for Chrome arm64 on Linux (#17915)

0.4.48
======
* Honour the `DO_NOT_TRACK` env var (#17931)

0.4.47
======
* honor --browser-version in Selenium Manager Electron driver resolution (#17567)
* locate Chrome and Edge in known install directories (#17838)
* Prevent empty driver version from being cached in metadata (#17757)
* Test Selenium Manager on Linux arm64 (#16045)

0.4.46
======
* [build] Automated Browser Version Update (#17687)
* Support pbzx-compressed macOS .pkg payloads (#17691)
* Use PKG again for Firefox macOS downloads (#17702)
* [selenium-manager]: do not ignore browser path when version is specified (#17659)
* Support multiple names for Firefox binary in Linux (#17695)
* Prevent path traversal in tar and pkg extraction (#17668). Reported by @Encrypter-404

0.4.45
======
* update reqwest to 0.13 (#17488)
* Change command execution to argv (#17576)
* Improve SM error messages when browser/driver version not found (#17584)
* Switch reqwest TLS backend from aws-lc-rs to ring (#17589)
* [SM] Automatically prune cache entries older than 30 days (#17585)

0.4.44
======
* Initial Creation of the Selenium CLI Tool (#17327)
* Add a skills flag that will install a skills.md file (#17364)
* [Rust] Add a command for installing rules/rules.md into a repository (#17405)
* Honor full chromedriver version if specified (#17298)

0.4.43
======


0.4.42
======


0.4.41
======
* Fix suppport for webview2 (#15797)

0.4.40
======
* fix support for Edge beta versions on Windows (#16806)
* ignore force download for Safari (#16825)
* only collect stats on stamped builds (#16826)
* Replace fs::rename by file::move_file for Grid artifacts (#16911)

0.4.39
======
*no changes*

0.4.38
======
*no changes*

0.4.37
======

* Honor full browser version even if major version is installed (#15517)
* Log browser path also in offline mode (#16215)

0.4.36
======
* Use DEBUG level for WARN traces in offline mode (#15836)

0.4.35
======
* Normalize architecture strings sent to Plausible (#15970)
* Update base URL for Edge web driver (#16056)

0.4.34
======
* Electron support in Selenium-Manager (#13954) (#15752)
* Bug-fix: avoid to download safaridriver and clear lock parent folder (#15775)

0.4.33
======
* Replace WMIC commands (deprecated) by WinAPI in Windows (#15363)
* Minor clippy fixes

0.4.32
======
*no changes*

0.4.31
======
*no changes*

0.4.30
======
* Remove check for old metadata file
* Check lock folder at the end of SM execution and clear it if required
* Store reference to lock file to clear folder when necessary
* Read PROCESSOR_ARCHITECTURE env in Windows to determine architecture
* Selenium Manager support nightly Grid (#13384) (#15366)
* Support snap packages (Firefox, Chromium) in Selenium Manager

0.4.29
======


0.4.28
======

* [rust] xz uncompressor for Firefox Linux nightlies (#14832)
* [rust] Fix Edge updates API deserialization (#14851)
* [rust] Use file lock to protect concurrent accesses to cache (fix #13511 and #13686)
* [rust] Use tax.xz for Firefox package starting in version 135

0.4.27
======
* Use endpoint for stable versions first to manage Firefox (#14536) (#14613)
* Selenium Manager honors full browser version (#13419) (#14619)
* Selenium Manager honors full browser version (#13419)
* Minor change related to variable name

0.4.26
======
* Selenium Manager checks invalid browser version (#14511)

0.4.25
======

* Reuse driver mirror URL (when available) to discover Firefox versions (#13941) (#14493)
* Selenium Manager errors when browser-path is wrong (#13352) (#14381)

0.4.24
======

* Use Firefox history major releases endpoint for version discovery
* Use the Debug format specifier to display error messages (#14388)
* Include arguments for skipping drivers and browsers in path (#14444)

0.4.23
======

* No logical changes in this release.

0.4.22
======

* Include mixed output (INFO, WARN, DEBUG, etc. to stderr and minimal JSON to stdout) (#13414)
* Display driver path in error trace when driver is unavailable
* Include cache paths with non-ascii characters in test (#14066)
* Use pure Rust implementation for which command (#14114)
* Include PATH env for testing SM in CI
* Bump dependencies to latest versions
* Micro optimization in the strings usage and other minor issues
* Use rules_rust 0.42.1 (Rust 1.77.2)

0.4.21
======

* No logical changes in this release.

0.4.20
======

* Minor typo-fix in warning trace
* Use DEBUG level for WARN traces in offline mode (#13810)

0.4.19
======

* Select release with artifact when filtering Edge response (#13735)
* Use apple-flat-package crate to extract PKG files (#13740)
* Fix Edge management in RPM-based Linux (#13705)
* Enhance logic to uncompress DEB files and set toolchain version (#13741)

0.4.18
======

* Add timestamps to Selenium Manager logs (#13554)
* Selenium Manager decrease frequency of statistics reporting (#13555)
* Selenium Manager log level (#13566)

0.4.17
======

* Use latest browser from cache when browser path is not discovered (#13283)
* Throw a descriptive message when error parsing JSON from response (#13291)
* Tracking Selenium Manager usage through Plausible (#11211) (#13173)

0.4.16
======

* Use online mapping to discover proper geckodriver version (#11671) (#13133)
* Refactor logic to discover driver version in Firefox module using match
* Refactor logic to discover driver version and download browser if necessary
* Replace function for creating parent path if not exists
* Fix condition to download browser in discover local browser logic
* Use drivers found in PATH only when browser version is not specified (#13159)
* Panic if JSON output is used but no entries are collected (#13101)
* Fix webview2 support when browser path is set (#13204)

0.4.15
======

* Include mirror arguments to change default online repository URLs (#11687)
* Support for automatic management of Firefox ESR (#12946)
* Fix webview2 support (#12966)
* Include checkbox in SM workflow to generate binaries with debug symbols (#12974)
* Include flag in workflow to build SM in CI with debug info
* Include debug and split-debuginfo in dev profile
* Change windows target to stable-i686-pc-windows-gnu
* Bump all crates to the last versions (#13028)
* Fix conditions to check edge in cache (#13057)

0.4.14
======

* Use original browser version in Firefox management logic
* Clean logic for checking driver version
* Avoids resolving symbolic links and consider the cache might not be writable (#12877)
* Include webview2 in Edge module (#12904)
* Capture Rust backtrace in case of error (displayed at DEBUG level) (#12852)
* Automated Edge management (#11681 and #11683) (#12835)
* Add support for Chromium (#12511) (#12890)

0.4.13
======

* Ensure logger is set first so other setters can use it (#12720)
* Avoid using robocopy to move extracted files from sfx in windows (#12690)
* Make sure offline sets associated flags (#12718)
* Do not log a warning for defaults (#12754)
* Search better driver possible in the cache (#12753)
* Use original path when unwrap fails in canonicalize function (#12699)
* Fix config setup in Selenium Manager (#12807)

0.4.12
======

* Build universal macOS Selenium-Manager on CI (#12455)
* Fix bug in condition to check stable label (#12472)
* Implement browser path discovery for iexplorer (#12489)
* Fix bug storing metadata for iexplorer (#12488)
* Change default type for binaries downloaded by Selenium (#11685, #12485)
* Allow changing default folder for Selenium Manager cache (#11688, #12514)
* Fix bug with storing browser path when found in PATH
* Set permissions before copying extracted files
* Force executable permissions on extracted drivers
* Unify browser_ttl and driver_ttl (#12526)
* Rename configuration file to se-config.toml (#12550)
* Rename metadata file to se-metadata.json (#12531)
* Automated Firefox management (#11680 and #11682)
* Bump dependencies to the latest versions (#12601)
