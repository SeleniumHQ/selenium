load("//common:browser_versions.bzl", "CHROME_BETA_VERSION", "CHROME_VERSION", "EDGE_VERSION", "FIREFOX_BETA_VERSION", "FIREFOX_VERSION")

headless_jvm_flags = select({
    "@selenium//common:use_headless_browser": [
        "-Dwebdriver.headless=true",
    ],
    "//conditions:default": [],
})

chromedriver_jvm_flags = select({
    "@selenium//common:use_pinned_linux_chrome": [
        "-Dwebdriver.chrome.driver=$(location @linux_chromedriver//:chromedriver)",
    ],
    "@selenium//common:use_pinned_macos_chrome": [
        "-Dwebdriver.chrome.driver=$(location @mac_chromedriver//:chromedriver)",
    ],
    "//conditions:default": [],
})

chromedriver_beta_jvm_flags = select({
    "@selenium//common:use_pinned_linux_chrome": [
        "-Dwebdriver.chrome.driver=$(location @linux_beta_chromedriver//:chromedriver)",
    ],
    "@selenium//common:use_pinned_macos_chrome": [
        "-Dwebdriver.chrome.driver=$(location @mac_beta_chromedriver//:chromedriver)",
    ],
    "//conditions:default": [],
})

chrome_pinned_jvm_flags = select({
    "@selenium//common:use_pinned_linux_chrome": [
        "-Dselenium.browser.version=" + CHROME_VERSION,
        "-Dwebdriver.chrome.binary=$(location @linux_chrome//:chrome-linux64/chrome)",
    ],
    "@selenium//common:use_pinned_macos_chrome": [
        "-Dselenium.browser.version=" + CHROME_VERSION,
        "-Dwebdriver.chrome.binary=$(location @mac_chrome//:Chrome.app)/Contents/MacOS/Chrome",
    ],
    "@selenium//common:use_local_chromedriver": [],
    "//conditions:default": [],
}) + chromedriver_jvm_flags

chrome_jvm_flags = chrome_pinned_jvm_flags + headless_jvm_flags

chrome_beta_pinned_jvm_flags = select({
    "@selenium//common:use_pinned_linux_chrome": [
        "-Dselenium.browser.version=" + CHROME_BETA_VERSION,
        "-Dwebdriver.chrome.binary=$(location @linux_beta_chrome//:chrome-linux64/chrome)",
    ],
    "@selenium//common:use_pinned_macos_chrome": [
        "-Dselenium.browser.version=" + CHROME_BETA_VERSION,
        "-Dwebdriver.chrome.binary=$(location @mac_beta_chrome//:Chrome.app)/Contents/MacOS/Chrome",
    ],
    "@selenium//common:use_local_chromedriver": [],
    "//conditions:default": [],
}) + chromedriver_beta_jvm_flags

chrome_beta_jvm_flags = chrome_beta_pinned_jvm_flags + headless_jvm_flags

edgedriver_jvm_flags = select({
    "@selenium//common:use_pinned_linux_edge": [
        "-Dwebdriver.edge.driver=$(location @linux_edgedriver//:msedgedriver)",
    ],
    "@selenium//common:use_pinned_macos_edge": [
        "-Dwebdriver.edge.driver=$(location @mac_edgedriver//:msedgedriver)",
    ],
    "//conditions:default": [],
})

edge_pinned_jvm_flags = select({
    "@selenium//common:use_pinned_linux_edge": [
        "-Dselenium.browser.version=" + EDGE_VERSION,
        "-Dwebdriver.edge.binary=$(location @linux_edge//:opt/microsoft/msedge/microsoft-edge)",
    ],
    "@selenium//common:use_pinned_macos_edge": [
        "-Dselenium.browser.version=" + EDGE_VERSION,
        "-Dwebdriver.edge.binary=\"$(location @mac_edge//:Edge.app)/Contents/MacOS/Microsoft Edge\"",
    ],
    "@selenium//common:use_local_msedgedriver": [],
    "//conditions:default": [],
}) + edgedriver_jvm_flags

edge_jvm_flags = edge_pinned_jvm_flags + headless_jvm_flags

geckodriver_jvm_flags = select({
    "@selenium//common:use_pinned_linux_firefox": [
        "-Dwebdriver.gecko.driver=$(location @linux_geckodriver//:geckodriver)",
    ],
    "@selenium//common:use_pinned_macos_firefox": [
        "-Dwebdriver.gecko.driver=$(location @mac_geckodriver//:geckodriver)",
    ],
    "//conditions:default": [],
})

firefox_pinned_jvm_flags = select({
    "@selenium//common:use_pinned_linux_firefox": [
        "-Dselenium.browser.version=" + FIREFOX_VERSION,
        "-Dwebdriver.firefox.bin=$(location @linux_firefox//:firefox/firefox)",
    ],
    "@selenium//common:use_pinned_macos_firefox": [
        "-Dselenium.browser.version=" + FIREFOX_VERSION,
        "-Dwebdriver.firefox.bin=$(location @mac_firefox//:Firefox.app)/Contents/MacOS/firefox",
    ],
    "@selenium//common:use_local_geckodriver": [],
    "//conditions:default": [],
}) + geckodriver_jvm_flags

firefox_jvm_flags = firefox_pinned_jvm_flags + headless_jvm_flags

firefox_beta_pinned_jvm_flags = select({
    "@selenium//common:use_pinned_linux_firefox": [
        "-Dselenium.browser.version=" + FIREFOX_BETA_VERSION,
        "-Dwebdriver.firefox.bin=$(location @linux_beta_firefox//:firefox/firefox)",
    ],
    "@selenium//common:use_pinned_macos_firefox": [
        "-Dselenium.browser.version=" + FIREFOX_BETA_VERSION,
        "-Dwebdriver.firefox.bin=$(location @mac_beta_firefox//:Firefox.app)/Contents/MacOS/firefox",
    ],
    "@selenium//common:use_local_geckodriver": [],
    "//conditions:default": [],
}) + geckodriver_jvm_flags

firefox_beta_jvm_flags = firefox_beta_pinned_jvm_flags + headless_jvm_flags
