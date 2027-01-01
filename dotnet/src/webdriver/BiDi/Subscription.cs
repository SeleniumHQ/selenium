// <copyright file="Subscription.cs" company="Selenium Committers">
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

using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.ExceptionServices;
using System.Threading.Channels;
using OpenQA.Selenium.Internal.Logging;
using OpenQA.Selenium.Internal.Telemetry;

namespace OpenQA.Selenium.BiDi;

internal interface ISubscriptionSink
{
    void Deliver(string method, EventArgs args);
    void Complete(Exception? error = null);
    ValueTask DisposeAsync();
}

internal sealed class Subscription<TEventArgs> : ISubscription, ISubscriptionSink
    where TEventArgs : EventArgs
{
    private static readonly ILogger _logger = Internal.Logging.Log.GetLogger(typeof(Subscription<TEventArgs>));

    private readonly Func<CancellationToken, ValueTask> _unsubscribe;
    private readonly Func<TEventArgs, ValueTask> _handler;
    private ExceptionDispatchInfo? _handlerError;
    private ExceptionDispatchInfo? _sourceError;
    private int _disposed;

    private readonly Channel<(string Method, TEventArgs Args)> _channel = Channel.CreateUnbounded<(string Method, TEventArgs Args)>(
        new UnboundedChannelOptions { SingleReader = true, SingleWriter = true });

    private readonly Task _dispatchTask;

    private readonly Func<TEventArgs, bool>? _filter;

    private readonly int _maxConcurrency;

    internal Subscription(Func<CancellationToken, ValueTask> unsubscribe, Func<TEventArgs, ValueTask> handler, Func<TEventArgs, bool>? filter = null, int maxConcurrency = 1)
    {
        _unsubscribe = unsubscribe;
        _handler = handler;
        _filter = filter;
        _maxConcurrency = maxConcurrency;

        // Detach from the caller's ambient context so events dispatched over this subscription's lifetime
        // aren't parented to whatever activity/AsyncLocal state happened to be current at subscribe time.
        using (ExecutionContext.SuppressFlow())
        {
            _dispatchTask = Task.Run(DispatchEventsAsync);
        }
    }

    void ISubscriptionSink.Deliver(string method, EventArgs args)
    {
        if (args is not TEventArgs typed)
        {
            throw new InvalidOperationException($"Cannot deliver '{args.GetType()}' to subscription expecting '{typeof(TEventArgs)}'.");
        }

        if (_filter is { } f && !f(typed)) return;

        _channel.Writer.TryWrite((method, typed));
    }

    void ISubscriptionSink.Complete(Exception? error)
    {
        _channel.Writer.TryComplete(error);
    }

    public async ValueTask DisposeAsync()
    {
        if (Interlocked.CompareExchange(ref _disposed, 1, 0) == 0)
        {
            Exception? unsubscribeError = null;

            try
            {
                await _unsubscribe(default).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.Warn($"Wire unsubscribe failed during dispose: {ex.Message}");
                unsubscribeError = ex;
            }
            finally
            {
                _channel.Writer.TryComplete();

                await _dispatchTask.ConfigureAwait(false);

                GC.SuppressFinalize(this);
            }

            _handlerError?.Throw();
            _sourceError?.Throw();

            if (unsubscribeError is not null)
            {
                ExceptionDispatchInfo.Capture(unsubscribeError).Throw();
            }
        }
    }

    private bool HasFailed => Volatile.Read(ref _handlerError) is not null;

    private async Task DispatchEventsAsync()
    {
        if (_maxConcurrency == 1)
        {
            await DispatchSeriallyAsync().ConfigureAwait(false);
        }
        else
        {
            await DispatchConcurrentlyAsync().ConfigureAwait(false);
        }
    }

    private async Task DispatchSeriallyAsync()
    {
        try
        {
            while (!HasFailed && await _channel.Reader.WaitToReadAsync().ConfigureAwait(false))
            {
                while (!HasFailed && _channel.Reader.TryRead(out var item))
                {
                    await InvokeHandlerAsync(item).ConfigureAwait(false);
                }
            }
        }
        catch (Exception ex)
        {
            _logger.Error($"BiDi event source error: {ex.Message}");
            _sourceError = ExceptionDispatchInfo.Capture(ex);
        }
    }

    private async Task DispatchConcurrentlyAsync()
    {
        using var throttle = new SemaphoreSlim(_maxConcurrency, _maxConcurrency);
        var inFlight = new ConcurrentDictionary<Task, byte>();

        try
        {
            while (!HasFailed && await _channel.Reader.WaitToReadAsync().ConfigureAwait(false))
            {
                while (!HasFailed && _channel.Reader.TryRead(out var item))
                {
                    await throttle.WaitAsync().ConfigureAwait(false);

                    if (HasFailed)
                    {
                        throttle.Release();
                        break;
                    }

                    // Task.Run so synchronous handlers don't block the reader loop.
                    var task = Task.Run(async () =>
                    {
                        try
                        {
                            // Another worker may have failed while this one waited for a thread-pool thread.
                            if (!HasFailed)
                            {
                                await InvokeHandlerAsync(item).ConfigureAwait(false);
                            }
                        }
                        catch (Exception ex)
                        {
                            // InvokeHandlerAsync only catches handler exceptions; telemetry listeners can still throw.
                            // Record it here because completed workers leave inFlight before the drain can observe them.
                            RecordHandlerFailure(ex);
                        }
                        finally
                        {
                            throttle.Release();
                        }
                    });

                    inFlight.TryAdd(task, 0);
                    _ = task.ContinueWith(
                        static (t, state) => ((ConcurrentDictionary<Task, byte>)state!).TryRemove(t, out _),
                        inFlight,
                        CancellationToken.None,
                        TaskContinuationOptions.ExecuteSynchronously,
                        TaskScheduler.Default);
                }
            }
        }
        catch (Exception ex)
        {
            _logger.Error($"BiDi event source error: {ex.Message}");
            _sourceError = ExceptionDispatchInfo.Capture(ex);
        }
        finally
        {
            // Drain-on-dispose: never leave handler invocations running unobserved.
            await Task.WhenAll(inFlight.Keys).ConfigureAwait(false);
        }
    }

    private async Task InvokeHandlerAsync((string Method, TEventArgs Args) item)
    {
        using var activity = SeleniumActivitySource.Instance.StartActivity(item.Method, ActivityKind.Consumer);

        try
        {
            await _handler(item.Args).ConfigureAwait(false);

            activity?.SetStatus(ActivityStatusCode.Ok);
        }
        catch (Exception ex)
        {
            // Avoid recording the exception message: handler exceptions may carry remote/user-supplied content.
            activity?.SetStatus(ActivityStatusCode.Error, ex.GetType().Name);

            RecordHandlerFailure(ex);
        }
    }

    private void RecordHandlerFailure(Exception ex)
    {
        if (Interlocked.CompareExchange(ref _handlerError, ExceptionDispatchInfo.Capture(ex), null) is null)
        {
            _logger.Error($"BiDi event handler threw an exception; the subscription is stopped and will no longer dispatch events: {ex}");
            _channel.Writer.TryComplete();
        }
        else
        {
            _logger.Warn($"BiDi event handler threw after the subscription was already stopped: {ex}");
        }
    }
}
