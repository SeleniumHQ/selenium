// <copyright file="SubscriptionOptions.cs" company="Selenium Committers">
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

namespace OpenQA.Selenium.BiDi;

/// <summary>
/// Options controlling how a push-based subscription invokes its handler.
/// </summary>
public sealed record SubscriptionOptions
{
    /// <summary>
    /// Gets the maximum number of handler invocations that may run at the same time.
    /// Defaults to 1 (ordered, serial). Values greater than 1 run handlers concurrently and therefore out of order.
    /// </summary>
    /// <remarks>
    /// Use <see cref="int.MaxValue"/> to remove the limit. Do this with care for high-frequency events
    /// (for example <c>network.beforeRequestSent</c> or <c>log.entryAdded</c>): every event is then dispatched
    /// to the thread pool immediately, with no back-pressure if the handler is slow.
    /// </remarks>
    /// <exception cref="ArgumentOutOfRangeException">When the value is less than 1.</exception>
    public int MaxConcurrency
    {
        get;
        init
        {
            if (value < 1)
            {
                throw new ArgumentOutOfRangeException(nameof(value), value, "MaxConcurrency must be at least 1.");
            }

            field = value;
        }
    } = 1;
}
