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

package org.openqa.selenium.netty.server;

import static org.openqa.selenium.remote.http.HttpMethod.DELETE;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.openqa.selenium.internal.Require;
import org.openqa.selenium.remote.ErrorFilter;
import org.openqa.selenium.remote.http.HttpHandler;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;

class SeleniumHandler extends SimpleChannelInboundHandler<HttpRequest> {

  private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
  private final HttpHandler seleniumHandler;
  private Future<?> lastOne;
  private boolean lastRequestIsSessionDelete;

  public SeleniumHandler(HttpHandler seleniumHandler) {
    super(HttpRequest.class);
    this.seleniumHandler = Require.nonNull("HTTP handler", seleniumHandler).with(new ErrorFilter());
    this.lastOne = CompletableFuture.completedFuture(null);
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, HttpRequest msg) {
    lastRequestIsSessionDelete = isSessionDelete(msg);
    lastOne =
        EXECUTOR.submit(() -> {
          HttpResponse res = seleniumHandler.execute(msg);
          ctx.writeAndFlush(res);
        });
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    // A session delete that has been received must run to completion even if the
    // client disconnects before the response is written. Interrupting it abandons
    // the delete part-way through, leaving the session (and its Grid slot) alive
    // until the session timeout. Other requests are still interrupted so that
    // work for a client that has gone away does not linger.
    if (!lastRequestIsSessionDelete) {
      lastOne.cancel(true);
    }
    super.channelInactive(ctx);
  }

  private static boolean isSessionDelete(HttpRequest request) {
    if (request.getMethod() != DELETE) {
      return false;
    }
    String uri = request.getUri();
    int queryIndex = uri.indexOf('?');
    if (queryIndex != -1) {
      uri = uri.substring(0, queryIndex);
    }
    int sessionIndex = uri.indexOf("/session/");
    if (sessionIndex == -1) {
      return false;
    }
    String sessionId = uri.substring(sessionIndex + "/session/".length());
    if (sessionId.endsWith("/")) {
      sessionId = sessionId.substring(0, sessionId.length() - 1);
    }
    return !sessionId.isEmpty() && sessionId.indexOf('/') == -1;
  }
}
