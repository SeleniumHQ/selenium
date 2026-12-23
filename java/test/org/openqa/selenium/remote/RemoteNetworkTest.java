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

package org.openqa.selenium.remote;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.bidi.module.Network;
import org.openqa.selenium.testing.Ignore;
import org.openqa.selenium.testing.JupiterTestBase;
import org.openqa.selenium.testing.NeedsFreshDriver;
import org.openqa.selenium.testing.drivers.Browser;

class RemoteNetworkTest extends JupiterTestBase {

  @Test
  @NeedsFreshDriver
  @Ignore(Browser.CHROME)
  @Ignore(Browser.EDGE)
  @Ignore(Browser.SAFARI)
  void interceptedResponsesAreContinued() throws Exception {
    String page = appServer.whereIs("simpleTest.html");
    CompletableFuture<Boolean> paused = new CompletableFuture<>();

    try (Network network = new Network(driver)) {
      network.onResponseStarted(event -> {
        if (event.getRequest().getUrl().equals(page)) {
          paused.complete(event.isBlocked());
        }
      });

      new RemoteNetwork(driver).startInterceptingResponses();
      driver.get(page);

      assertThat(paused.get(10, TimeUnit.SECONDS)).isTrue();
      assertThat(driver.getTitle()).isEqualTo("Hello WebDriver");
    }
  }
}
