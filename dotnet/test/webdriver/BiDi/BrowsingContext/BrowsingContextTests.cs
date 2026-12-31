// <copyright file="BrowsingContextTests.cs" company="Selenium Committers">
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

using System.Buffers.Binary;
using System.IO;
using OpenQA.Selenium.BiDi.BrowsingContext;

namespace OpenQA.Selenium.Tests.BiDi.BrowsingContext;

internal class BrowsingContextTests : BiDiTestFixture
{
    [Test]
    public async Task CanCreateNewTab()
    {
        var tab = await bidi.BrowsingContext.CreateAsync(ContextType.Tab);

        Assert.That(tab, Is.Not.Null);
    }

    [Test]
    public async Task CanCreateNewTabWithReferencedContext()
    {
        var tab = await bidi.BrowsingContext.CreateAsync(ContextType.Tab, new()
        {
            ReferenceContext = context
        });

        Assert.That(tab, Is.Not.Null);
    }

    [Test]
    public async Task CanCreateNewWindow()
    {
        var window = await bidi.BrowsingContext.CreateAsync(ContextType.Window);

        Assert.That(window, Is.Not.Null);
    }

    [Test]
    public async Task CanCreateNewWindowWithReferencedContext()
    {
        var window = await bidi.BrowsingContext.CreateAsync(ContextType.Window, new()
        {
            ReferenceContext = context
        });

        Assert.That(window, Is.Not.Null);
    }

    [Test]
    public async Task CanCreateContextWithAllParameters()
    {
        var userContext = await bidi.Browser.CreateUserContextAsync();

        var window = await bidi.BrowsingContext.CreateAsync(ContextType.Window, new()
        {
            ReferenceContext = context,
            UserContext = userContext.UserContext,
            Background = true
        });

        Assert.That(window, Is.Not.Null);
    }

    [Test]
    public async Task CanNavigateToUrl()
    {
        var info = await context.NavigateAsync(Urls.WhereIs("/bidi/logEntryAdded.html"));

        Assert.That(info.Url, Does.Contain("/bidi/logEntryAdded.html"));
    }

    [Test]
    public async Task CanNavigateToUrlWithReadinessState()
    {
        var info = await context.NavigateAsync(Urls.WhereIs("/bidi/logEntryAdded.html"), new()
        {
            Wait = ReadinessState.Complete
        });

        Assert.That(info, Is.Not.Null);
        Assert.That(info.Url, Does.Contain("/bidi/logEntryAdded.html"));
    }

    [Test]
    public async Task CanGetTreeWithChild()
    {
        await context.NavigateAsync(Urls.IframesPage, new() { Wait = ReadinessState.Complete });

        var tree = await context.GetTreeAsync();

        Assert.That(tree.Contexts, Has.Length.EqualTo(1));
        Assert.That(tree.Contexts[0].Context, Is.EqualTo(context));
        Assert.That(tree.Contexts[0].Children, Is.Not.Null);
        Assert.That(tree.Contexts[0].Children.Value, Has.Length.EqualTo(1));
        Assert.That(tree.Contexts[0].Children.Value[0].Url, Does.Contain("formPage.html"));
    }

    [Test]
    public async Task CanGetTreeWithDepth()
    {
        await context.NavigateAsync(Urls.IframesPage, new() { Wait = ReadinessState.Complete });

        var tree = await context.GetTreeAsync(new() { MaxDepth = 0 });

        Assert.That(tree.Contexts, Has.Length.EqualTo(1));
        Assert.That(tree.Contexts[0].Context, Is.EqualTo(context));
        Assert.That(tree.Contexts[0].Children, Is.Null);
    }

    [Test]
    public async Task CanGetTreeTopLevel()
    {
        var window1 = await bidi.BrowsingContext.CreateAsync(ContextType.Window);
        var window2 = await bidi.BrowsingContext.CreateAsync(ContextType.Window);

        var tree = await bidi.BrowsingContext.GetTreeAsync();

        Assert.That(tree.Contexts, Has.Length.GreaterThanOrEqualTo(2));
    }

    [Test]
    public async Task CanCloseWindow()
    {
        var window = await bidi.BrowsingContext.CreateAsync(ContextType.Window);

        await window.Context.CloseAsync();

        var tree = await bidi.BrowsingContext.GetTreeAsync();

        Assert.That(tree.Contexts.Select(i => i.Context), Does.Not.Contain(window.Context));
    }

    [Test]
    public async Task CanCloseTab()
    {
        var tab = await bidi.BrowsingContext.CreateAsync(ContextType.Tab);

        await tab.Context.CloseAsync();

        var tree = await bidi.BrowsingContext.GetTreeAsync();

        Assert.That(tree.Contexts.Select(i => i.Context), Does.Not.Contain(tab.Context));
    }

    [Test]
    public async Task CanActivate()
    {
        await context.ActivateAsync();

        // TODO: Add assertion when https://w3c.github.io/webdriver-bidi/#type-browser-ClientWindowInfo is implemented
    }

    [Test]
    public async Task CanReload()
    {
        string url = Urls.WhereIs("/bidi/logEntryAdded.html");

        await context.NavigateAsync(url, new() { Wait = ReadinessState.Complete });

        var info = await context.ReloadAsync();

        Assert.That(info, Is.Not.Null);
        Assert.That(info.Url, Does.Contain("/bidi/logEntryAdded.html"));
    }

    [Test]
    public async Task CanReloadWithReadinessState()
    {
        string url = Urls.WhereIs("/bidi/logEntryAdded.html");

        await context.NavigateAsync(url, new() { Wait = ReadinessState.Complete });

        var info = await context.ReloadAsync(new()
        {
            Wait = ReadinessState.Complete
        });

        Assert.That(info, Is.Not.Null);
        Assert.That(info.Url, Does.Contain("/bidi/logEntryAdded.html"));
    }

    [Test]
    public async Task CanHandleUserPrompt()
    {
        await context.NavigateAsync(Urls.AlertsPage, new() { Wait = ReadinessState.Complete });

        driver.FindElement(By.Id("alert")).Click();

        await context.HandleUserPromptAsync();
    }

    [Test]
    public async Task CanAcceptUserPrompt()
    {
        await context.NavigateAsync(Urls.AlertsPage, new() { Wait = ReadinessState.Complete });

        driver.FindElement(By.Id("alert")).Click();

        await context.HandleUserPromptAsync(new()
        {
            Accept = true
        });
    }

    [Test]
    public async Task CanDismissUserPrompt()
    {
        await context.NavigateAsync(Urls.AlertsPage, new() { Wait = ReadinessState.Complete });

        driver.FindElement(By.Id("alert")).Click();

        await context.HandleUserPromptAsync(new()
        {
            Accept = false
        });
    }

    [Test]
    public async Task CanPassUserTextToPrompt()
    {
        await context.NavigateAsync(Urls.AlertsPage, new() { Wait = ReadinessState.Complete });

        driver.FindElement(By.Id("alert")).Click();

        await context.HandleUserPromptAsync(new()
        {
            UserText = "Selenium automates browsers"
        });
    }

    [Test]
    public async Task CanCaptureScreenshot()
    {
        var screenshot = await context.CaptureScreenshotAsync();

        Assert.That(screenshot, Is.Not.Null);
        Assert.That(screenshot.Data.Length, Is.Not.Zero);
    }

    [Test]
    public async Task CanCaptureScreenshotWithParameters()
    {
        var screenshot = await context.CaptureScreenshotAsync(new()
        {
            Origin = ScreenshotOrigin.Document,
            Clip = new BoxClipRectangle(5, 5, 10, 10)
        });

        Assert.That(screenshot, Is.Not.Null);
        Assert.That(screenshot.Data.Length, Is.Not.Zero);
    }

    [Test]
    public async Task CanCaptureScreenshotOfViewport()
    {
        var screenshot = await context.CaptureScreenshotAsync(new()
        {
            Origin = ScreenshotOrigin.Viewport,
            Clip = new BoxClipRectangle(5, 5, 10, 10)
        });

        Assert.That(screenshot, Is.Not.Null);
        Assert.That(screenshot.Data.Length, Is.Not.Zero);
    }

    [Test]
    [IgnoreBrowser(Testing.NUnit.Browser.Safari, "Safari ignores the captureScreenshot imageSize parameter")]
    public async Task CanLimitScreenshotImageSize()
    {
        await context.NavigateAsync(Urls.FormsPage, new() { Wait = ReadinessState.Complete });

        // Chrome applies the limit to CSS pixels; use a 1:1 device pixel ratio.
        await context.SetViewportAsync(new()
        {
            Viewport = new Viewport(800, 600),
            DevicePixelRatio = 1
        });

        var screenshot = await context.CaptureScreenshotAsync(new()
        {
            Format = new ImageFormat("image/png"),
            ImageSize = new ImageSize { MaxWidth = 50, MaxHeight = 40 }
        });

        var png = screenshot.ToByteArray();
        Assert.That(png.Length, Is.GreaterThanOrEqualTo(24));
        Assert.That(png.Take(8), Is.EqualTo(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 }));

        // The PNG IHDR chunk stores width and height as big-endian integers.
        int width = BinaryPrimitives.ReadInt32BigEndian(png.AsSpan(16, 4));
        int height = BinaryPrimitives.ReadInt32BigEndian(png.AsSpan(20, 4));

        Assert.That(width, Is.InRange(1, 50));
        Assert.That(height, Is.InRange(1, 40));
    }

    [Test]
    public async Task CanCaptureScreenshotOfElement()
    {
        await context.NavigateAsync(Urls.FormsPage, new() { Wait = ReadinessState.Complete });

        var nodesResult = await context.LocateNodesAsync(new CssLocator("#checky"));

        var screenshot = await context.CaptureScreenshotAsync(new()
        {
            Clip = new ElementClipRectangle(nodesResult.Nodes[0])
        });

        Assert.That(screenshot, Is.Not.Null);
        Assert.That(screenshot.Data.Length, Is.Not.Zero);
    }

    [Test]
    public async Task CanSetViewport()
    {
        Task<int> GetWidthAsync() => context.Script.EvaluateAsync<int>("window.innerWidth", false);
        Task<int> GetHeightAsync() => context.Script.EvaluateAsync<int>("window.innerHeight", false);

        var defaultWidth = await GetWidthAsync();
        var defaultHeight = await GetHeightAsync();

        await context.SetViewportAsync(new() { Viewport = new Viewport(250, 300) });

        Assert.That(await GetWidthAsync(), Is.EqualTo(250));
        Assert.That(await GetHeightAsync(), Is.EqualTo(300));

        await context.SetViewportAsync(new() { Viewport = new Viewport(250, 300) });
        await context.SetViewportAsync(); // Sends nothing

        Assert.That(await GetWidthAsync(), Is.EqualTo(250));
        Assert.That(await GetHeightAsync(), Is.EqualTo(300));

        await context.SetViewportAsync(new() { Viewport = new Viewport(250, 300) });
        await context.SetViewportAsync(new() { Viewport = default }); // Sends nothing

        Assert.That(await GetWidthAsync(), Is.EqualTo(250));
        Assert.That(await GetHeightAsync(), Is.EqualTo(300));

        await context.SetViewportAsync(new() { Viewport = new Viewport(250, 300) });
        await context.SetViewportAsync(new() { Viewport = default(Viewport?) }); // Explicitly sends "null", resetting to default

        Assert.That(await GetWidthAsync(), Is.EqualTo(defaultWidth));
        Assert.That(await GetHeightAsync(), Is.EqualTo(defaultHeight));
    }

    [Test]
    public async Task CanSetViewportWithDevicePixelRatio()
    {
        await context.SetViewportAsync(new() { Viewport = new Viewport(250, 300), DevicePixelRatio = 5 });
    }

    [Test]
    public async Task CanPrintPage()
    {
        var pdf = await context.PrintAsync();

        Assert.That(pdf, Is.Not.Null);
        Assert.That(pdf.Data.Length, Is.Not.Zero);
    }

    [Test]
    [IgnoreBrowser(Testing.NUnit.Browser.Chrome, "Not supported yet?")]
    [IgnoreBrowser(Testing.NUnit.Browser.Edge, "Not supported yet?")]
    [IgnoreBrowser(Testing.NUnit.Browser.Firefox, "Not supported yet?")]
    public async Task CanStartAndStopScreencast()
    {
        StartScreencastResult startScreencastResult = null;

        try
        {
            startScreencastResult = await context.StartScreencastAsync();

            Assert.That(startScreencastResult.Screencast, Is.Not.Null);
            Assert.That(startScreencastResult.Path, Is.Not.Empty);

            var stopScreencastResult = await startScreencastResult.Screencast.StopAsync();

            Assert.That(stopScreencastResult.Path, Is.EqualTo(startScreencastResult.Path));
            Assert.That(stopScreencastResult.Error, Is.Null);
        }
        finally
        {
            if (Path.Exists(startScreencastResult?.Path))
            {
                File.Delete(startScreencastResult.Path);
            }
        }
    }
}
