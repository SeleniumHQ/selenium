// <copyright file="LocalBrowserOptionsTests.cs" company="Selenium Committers">
// Licensed to the Software Freedom Conservancy (SFC) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The SFC licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.
// </copyright>

using System.Reflection;
using OpenQA.Selenium.Chrome;
using OpenQA.Selenium.Edge;
using OpenQA.Selenium.Firefox;

namespace OpenQA.Selenium.Tests;

[TestFixture]
public class LocalBrowserOptionsTests
{
    [TestCase("chrome", "goog:chromeOptions", null)]
    [TestCase("edge", "ms:edgeOptions", null)]
    [TestCase("firefox", "moz:firefoxOptions", null)]
    [TestCase("chrome", "goog:chromeOptions", "user-browser")]
    [TestCase("edge", "ms:edgeOptions", "user-browser")]
    [TestCase("firefox", "moz:firefoxOptions", "user-browser")]
    public void ResolvedBrowserOnlyChangesSessionCapabilities(string browser, string vendorKey, string? userBinary)
    {
        DriverOptions options = browser switch
        {
            "chrome" => new ChromeOptions(),
            "edge" => new EdgeOptions(),
            _ => new FirefoxOptions(),
        };
        options.BinaryLocation = userBinary;
        options.AcceptInsecureCertificates = true;

        // The local-only conversion is intentionally not part of the public options API.
        MethodInfo sessionConversion = typeof(DriverOptions).GetMethod(
            "ToCapabilitiesForSession", BindingFlags.Instance | BindingFlags.NonPublic)!;

        foreach (string version in new[] { "157", "156" })
        {
            options.BrowserVersion = version;
            string resolvedBinary = userBinary ?? $"resolved-browser-{version}";
            ICapabilities session = (ICapabilities)sessionConversion.Invoke(options, [resolvedBinary])!;
            var vendorOptions = (IDictionary<string, object>)session.GetCapability(vendorKey)!;
            ICapabilities original = options.ToCapabilities();
            var originalVendorOptions = (IDictionary<string, object>)original.GetCapability(vendorKey)!;

            Assert.Multiple(() =>
            {
                Assert.That(session.HasCapability("browserVersion"), Is.False);
                Assert.That(session.GetCapability("acceptInsecureCerts"), Is.EqualTo(true));
                Assert.That(vendorOptions["binary"], Is.EqualTo(resolvedBinary));
                Assert.That(options.BrowserVersion, Is.EqualTo(version));
                Assert.That(options.BinaryLocation, Is.EqualTo(userBinary));
                Assert.That(original.GetCapability("browserVersion"), Is.EqualTo(version));
                if (userBinary == null)
                {
                    Assert.That(originalVendorOptions.ContainsKey("binary"), Is.False);
                }
                else
                {
                    Assert.That(originalVendorOptions["binary"], Is.EqualTo(userBinary));
                }
            });
        }
    }
}
