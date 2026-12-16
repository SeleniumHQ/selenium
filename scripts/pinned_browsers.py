#!/usr/bin/env python

import hashlib
import json
import os
import sys
from pathlib import Path

import urllib3
from packaging.version import parse

from scripts.generated_note import generated_note

# Find the current stable versions of each browser we
# support and the sha256 of these. That's useful for
# updating `//common:repositories.bzl`

TRANSIENT_STATUSES = [429, 500, 502, 503, 504]
http = urllib3.PoolManager(
    retries=urllib3.Retry(total=5, backoff_factor=2, status_forcelist=TRANSIENT_STATUSES, raise_on_status=False)
)
# GitHub intermittently answers release asset downloads from CI runners with 403
DOWNLOAD_RETRIES = urllib3.Retry(
    total=5, backoff_factor=2, status_forcelist=[403, *TRANSIENT_STATUSES], raise_on_status=False
)
API_HEADERS = {}
if os.environ.get("GITHUB_TOKEN"):
    API_HEADERS["Authorization"] = f"Bearer {os.environ['GITHUB_TOKEN']}"


def calculate_hash(url):
    print(f"Calculate hash for {url}", file=sys.stderr)
    h = hashlib.sha256()
    r = http.request("GET", url, preload_content=False, retries=DOWNLOAD_RETRIES)
    if r.status != 200:
        raise ValueError(f"Download unavailable (HTTP {r.status}): {url}")
    for b in iter(lambda: r.read(4096), b""):
        h.update(b)
    return h.hexdigest()


def get_chrome_info_for_channel(channel):
    # Each platform's newest major, then the lowest: early stable reaches Windows and Mac first,
    # and a late respin of the previous major can be any platform's latest release
    r = http.request(
        "GET",
        f"https://chromiumdash.appspot.com/fetch_releases?channel={channel}&num=10&platform=Win32,Windows,Mac,Linux",
    )
    newest = {}
    for release in json.loads(r.data):
        major = int(release["version"].split(".")[0])
        newest[release["platform"]] = max(newest.get(release["platform"], 0), major)
    milestone = min(newest.values())
    r = http.request(
        "GET",
        "https://googlechromelabs.github.io/chrome-for-testing/known-good-versions-with-downloads.json",
    )
    versions = json.loads(r.data)["versions"]

    return max(
        filter(lambda v: v["version"].split(".")[0] == str(milestone), versions),
        key=lambda v: parse(v["version"]),
    )


def chromedriver(selected_version, workspace_prefix=""):
    content = ""

    drivers = selected_version["downloads"]["chromedriver"]

    url = next((d["url"] for d in drivers if d["platform"] == "linux64"), None)
    if url is None:
        raise ValueError("No chromedriver download found for platform 'linux64'")
    sha = calculate_hash(url)

    content += f"""    http_archive(
        name = "linux_{workspace_prefix}chromedriver",
        url = "{url}",
        sha256 = "{sha}",
        strip_prefix = "chromedriver-linux64",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["chromedriver"])

js_library(
    name = "chromedriver-js",
    data = ["chromedriver"],
)
\"\"\",
    )
"""

    url = next((d["url"] for d in drivers if d["platform"] == "mac-arm64"), None)
    if url is None:
        raise ValueError("No chromedriver download found for platform 'mac-arm64'")
    sha = calculate_hash(url)

    content += f"""
    http_archive(
        name = "mac_{workspace_prefix}chromedriver",
        url = "{url}",
        sha256 = "{sha}",
        strip_prefix = "chromedriver-mac-arm64",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["chromedriver"])

js_library(
    name = "chromedriver-js",
    data = ["chromedriver"],
)
\"\"\",
    )
"""

    return content


def chrome(selected_version, workspace_prefix=""):
    content = ""
    chrome_downloads = selected_version["downloads"]["chrome"]

    url = next((d["url"] for d in chrome_downloads if d["platform"] == "linux64"), None)
    if url is None:
        raise ValueError("No Chrome download found for platform 'linux64'")
    sha = calculate_hash(url)

    content += f"""
    http_archive(
        name = "linux_{workspace_prefix}chrome",
        url = "{url}",
        sha256 = "{sha}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

filegroup(
    name = "files",
    srcs = glob(["**/*"]),
)

exports_files(["chrome-linux64/chrome"])

js_library(
    name = "chrome-js",
    data = [":files"],
)
\"\"\",
    )
"""

    url = next((d["url"] for d in chrome_downloads if d["platform"] == "mac-arm64"), None)
    if url is None:
        raise ValueError("No Chrome download found for platform 'mac-arm64'")
    sha = calculate_hash(url)  # Calculate SHA for Mac chrome

    content += f"""    http_archive(
        name = "mac_{workspace_prefix}chrome",
        url = "{url}",
        sha256 = "{sha}",
        strip_prefix = "chrome-mac-arm64",
        patch_cmds = [
            "mv 'Google Chrome for Testing.app' Chrome.app",
            "mv 'Chrome.app/Contents/MacOS/Google Chrome for Testing' Chrome.app/Contents/MacOS/Chrome",
        ],
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["Chrome.app"])

js_library(
    name = "chrome-js",
    data = glob(["Chrome.app/**/*"]),
)
\"\"\",
    )
"""

    return content


def convert_keys_to_lowercase(obj):
    if isinstance(obj, dict):
        return {k.lower(): convert_keys_to_lowercase(v) for k, v in obj.items()}
    elif isinstance(obj, list):
        return [convert_keys_to_lowercase(i) for i in obj]
    else:
        return obj


def case_insensitive_json_loads(json_str):
    data = json.loads(json_str)
    return convert_keys_to_lowercase(data)


def get_edge_versions(platform):
    """Fetch all available Edge browser versions for a platform from enterprise API."""
    r = http.request("GET", "https://edgeupdates.microsoft.com/api/products?view=enterprise")
    all_data = case_insensitive_json_loads(r.data)

    platform_name = "MacOS" if platform == "mac" else "Linux"
    artifact_name = "pkg" if platform == "mac" else "deb"

    versions = []
    for data in all_data:
        if data.get("product") != "Stable":
            continue
        for release in data["releases"]:
            if release.get("platform") != platform_name:
                continue
            for artifact in release["artifacts"]:
                if artifact["artifactname"] == artifact_name:
                    versions.append(
                        {
                            "url": artifact["location"],
                            "hash": artifact["hash"],
                            "version": release["productversion"],
                        }
                    )
    return versions


def get_edgedriver_version(major, platform):
    """Get the latest EdgeDriver version for a given major version and platform."""
    platform_suffix = "LINUX" if platform == "linux" else "MACOS"
    r = http.request(
        "GET",
        f"https://msedgedriver.microsoft.com/LATEST_RELEASE_{major}_{platform_suffix}",
    )
    if r.status != 200:
        return None
    return r.data.decode("utf-16").strip()


def get_edgedriver_url(version, platform):
    """Get EdgeDriver download URL if it exists."""
    if platform == "linux":
        url = f"https://msedgedriver.microsoft.com/{version}/edgedriver_linux64.zip"
    else:
        url = f"https://msedgedriver.microsoft.com/{version}/edgedriver_mac64_m1.zip"
    r = http.request("HEAD", url)
    return url if r.status == 200 else None


def verify_url(url):
    """Verify that a URL is downloadable."""
    r = http.request("HEAD", url)
    return r.status == 200


def edge_platform_match(browser, platform):
    """Return the browser and its driver if both are downloadable for the platform, else None."""
    if not verify_url(browser["url"]):
        print(
            f"  Browser {browser['version']} not downloadable for {platform}",
            file=sys.stderr,
        )
        return None

    major = browser["version"].split(".")[0]
    driver_version = get_edgedriver_version(major, platform)
    if not driver_version:
        print(f"  No driver for {platform} major version {major}", file=sys.stderr)
        return None

    driver_url = get_edgedriver_url(driver_version, platform)
    if not driver_url:
        print(
            f"  Driver {driver_version} not downloadable for {platform}",
            file=sys.stderr,
        )
        return None

    return {
        "browser": browser,
        "driver_version": driver_version,
        "driver_url": driver_url,
    }


def find_matching_edge_version():
    """Find the latest Edge version whose browser and driver are available on both Linux and macOS."""
    browsers = {platform: {b["version"]: b for b in get_edge_versions(platform)} for platform in ["linux", "mac"]}
    shared_versions = sorted(browsers["linux"].keys() & browsers["mac"].keys(), key=parse, reverse=True)

    for version in shared_versions:
        matches = {platform: edge_platform_match(browsers[platform][version], platform) for platform in browsers}
        if all(matches.values()):
            print(f"  Found match: browser={version}", file=sys.stderr)
            return matches

    return None


def mac_edge_browser_content(browser_url, browser_hash, browser_version):
    """Generate Bazel content for Mac Edge browser."""
    return f"""
    pkg_archive(
        name = "mac_edge",
        url = "{browser_url}",
        sha256 = "{browser_hash.lower()}",
        move = {{
            "MicrosoftEdge-{browser_version}.pkg/Payload/Microsoft Edge.app": "Edge.app",
        }},
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["Edge.app"])

js_library(
    name = "edge-js",
    data = glob(["Edge.app/**/*"], allow_empty = True),
)
\"\"\",
    )
"""


def linux_edge_browser_content(browser_url, browser_hash):
    """Generate Bazel content for Linux Edge browser."""
    return f"""
    deb_archive(
        name = "linux_edge",
        url = "{browser_url}",
        sha256 = "{browser_hash.lower()}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

filegroup(
    name = "files",
    srcs = glob(["**/*"]),
)

exports_files(["opt/microsoft/msedge/microsoft-edge"])

js_library(
    name = "edge-js",
    data = [":files"],
)
\"\"\",
    )
"""


def edge_and_edgedriver():
    """Fetch one Edge version and its EdgeDrivers for both Linux and macOS, like Chrome and Firefox."""
    print("Finding an Edge version available on Linux and macOS...", file=sys.stderr)
    matches = find_matching_edge_version()
    if not matches:
        print("Warning: No Edge browser/driver found for both Linux and macOS", file=sys.stderr)
        return "", None

    mac_browser = matches["mac"]["browser"]
    linux_browser = matches["linux"]["browser"]
    content = mac_edge_browser_content(mac_browser["url"], mac_browser["hash"], mac_browser["version"])
    content += linux_edge_browser_content(linux_browser["url"], linux_browser["hash"])
    content += edgedriver_content("linux_edgedriver", matches["linux"]["driver_url"])
    content += edgedriver_content("mac_edgedriver", matches["mac"]["driver_url"])

    return content, linux_browser["version"]


def edgedriver_content(name, driver_url):
    """Generate Bazel content for EdgeDriver."""
    driver_sha = calculate_hash(driver_url)
    return f"""
    http_archive(
        name = "{name}",
        url = "{driver_url}",
        sha256 = "{driver_sha}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["msedgedriver"])

js_library(
    name = "msedgedriver-js",
    data = ["msedgedriver"],
)
\"\"\",
    )
"""


def geckodriver():
    content = ""

    releases_url = "https://api.github.com/repos/mozilla/geckodriver/releases/latest"
    r = http.request("GET", releases_url, headers=API_HEADERS)
    if r.status != 200:
        body = r.data[:200].decode("utf-8", "replace")
        raise ValueError(f"Fetch failed (HTTP {r.status}): {releases_url}: {body}")
    for a in json.loads(r.data)["assets"]:
        if a["name"].endswith("-linux64.tar.gz"):
            url = a["browser_download_url"]
            sha = calculate_hash(url)
            content = (
                content
                + f"""    http_archive(
        name = "linux_geckodriver",
        url = "{url}",
        sha256 = "{sha}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["geckodriver"])

js_library(
    name = "geckodriver-js",
    data = ["geckodriver"],
)
\"\"\",
    )
"""
            )

        if a["name"].endswith("-macos-aarch64.tar.gz"):
            url = a["browser_download_url"]
            sha = calculate_hash(url)
            content = (
                content
                + f"""
    http_archive(
        name = "mac_geckodriver",
        url = "{url}",
        sha256 = "{sha}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["geckodriver"])

js_library(
    name = "geckodriver-js",
    data = ["geckodriver"],
)
\"\"\",
    )
"""
            )
    return content


def firefox():
    firefox_versions = json.loads(firefox_version_data())

    latest_firefox = firefox_versions["LATEST_FIREFOX_VERSION"]
    sha_linux = calculate_hash(firefox_linux(latest_firefox))
    sha_mac = calculate_hash(firefox_mac(latest_firefox))
    content = print_firefox(latest_firefox, "", sha_linux, sha_mac)

    beta_firefox = firefox_versions["LATEST_FIREFOX_RELEASED_DEVEL_VERSION"]
    if latest_firefox != beta_firefox:
        sha_linux = calculate_hash(firefox_linux(beta_firefox))
        sha_mac = calculate_hash(firefox_mac(beta_firefox))
    return content + print_firefox(beta_firefox, "beta_", sha_linux, sha_mac), latest_firefox, beta_firefox


def firefox_version_data():
    versions = http.request("GET", "https://product-details.mozilla.org/1.0/firefox_versions.json")
    return versions.data


def firefox_linux(version):
    if int(version.split(".")[0]) < 135:
        return f"https://ftp.mozilla.org/pub/firefox/releases/{version}/linux-x86_64/en-US/firefox-{version}.tar.bz2"
    else:
        return f"https://ftp.mozilla.org/pub/firefox/releases/{version}/linux-x86_64/en-US/firefox-{version}.tar.xz"


def firefox_mac(version):
    return f"https://ftp.mozilla.org/pub/firefox/releases/{version}/mac/en-US/Firefox%20{version}.dmg"


def print_firefox(version, workspace_name, sha_linux, sha_mac):
    content = ""

    content = (
        content
        + f"""    http_archive(
        name = "linux_{workspace_name}firefox",
        url = "{firefox_linux(version)}",
        sha256 = "{sha_linux}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

filegroup(
    name = "files",
    srcs = glob(["**/*"]),
)

exports_files(["firefox/firefox"])

js_library(
    name = "firefox-js",
    data = [":files"],
)
\"\"\",
    )

"""
    )

    content = (
        content
        + f"""    dmg_archive(
        name = "mac_{workspace_name}firefox",
        url = "{firefox_mac(version)}",
        sha256 = "{sha_mac}",
        build_file_content = \"\"\"
load("@aspect_rules_js//js:defs.bzl", "js_library")
package(default_visibility = ["//visibility:public"])

exports_files(["Firefox.app"])

js_library(
    name = "firefox-js",
    data = glob(["Firefox.app/**/*"], allow_empty = True),
)
\"\"\",
    )

"""
    )

    return content


if __name__ == "__main__":
    content = f"""{generated_note("#", "scripts/pinned_browsers.py", "bazel run //scripts:pinned_browsers")}

load("@bazel_tools//tools/build_defs/repo:http.bzl", "http_archive")
load("//common/private:deb_archive.bzl", "deb_archive")
load("//common/private:dmg_archive.bzl", "dmg_archive")
load("//common/private:drivers.bzl", "local_drivers")
load("//common/private:pkg_archive.bzl", "pkg_archive")

def pin_browsers():
    local_drivers(name = "local_drivers")

"""
    firefox_content, firefox_version, firefox_beta_version = firefox()
    content = content + firefox_content
    content = content + geckodriver()
    edge_content, edge_version = edge_and_edgedriver()
    content = content + edge_content

    # Stable Chrome
    stable_chrome_info = get_chrome_info_for_channel(channel="Stable")
    content = content + chrome(stable_chrome_info, workspace_prefix="")
    content = content + chromedriver(stable_chrome_info, workspace_prefix="")

    # Beta Chrome
    beta_chrome_info = get_chrome_info_for_channel(channel="Beta")
    content = content + chrome(beta_chrome_info, workspace_prefix="beta_")
    content = content + chromedriver(beta_chrome_info, workspace_prefix="beta_")

    content += """
def _pin_browsers_extension_impl(_ctx):
    pin_browsers()

pin_browsers_extension = module_extension(
    implementation = _pin_browsers_extension_impl,
)
"""

    versions = {
        "CHROME_MAJOR_VERSION": stable_chrome_info["version"],
        "CHROME_BETA_MAJOR_VERSION": beta_chrome_info["version"],
        "EDGE_MAJOR_VERSION": edge_version,
        "FIREFOX_MAJOR_VERSION": firefox_version,
        "FIREFOX_BETA_MAJOR_VERSION": firefox_beta_version,
    }
    versions_content = generated_note("#", "scripts/pinned_browsers.py", "bazel run //scripts:pinned_browsers")
    versions_content += "\n\n" + "".join(
        f'{name} = "{version.split(".")[0]}"\n' for name, version in versions.items() if version
    )

    common_dir = Path(os.path.realpath(__file__)).parent.parent / "common"

    with open(common_dir / "repositories.bzl", "w") as file:
        file.write(content)

    with open(common_dir / "browser_versions.bzl", "w") as file:
        file.write(versions_content)
