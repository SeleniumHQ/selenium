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

package org.openqa.selenium.remote.http.jdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openqa.selenium.remote.http.HttpMethod.GET;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;

// Every request runs with its own context class loader, which the client's threads inherit, and
// every test checks that no thread keeps it in the end. A JVM-wide timeout thread would keep the
// loader of whichever request started it.
class JdkHttpClientTimeoutTest {

  @Test
  void releasesTimeoutThreadWhenClientCloses() throws Exception {
    CountDownLatch interrupted = new CountDownLatch(1);
    ClassLoader caller = callerClassLoader();
    try (HttpClient client =
        new JdkHttpClient.Factory().createClient(blockingConfig(interrupted))) {
      assertTimesOut(executeAsync(client, caller));
      assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    assertNoThreadKeeps(caller);
  }

  @Test
  void closingClientStillTimesOutAnOutstandingRequest() throws Exception {
    CountDownLatch interrupted = new CountDownLatch(1);
    ClassLoader caller = callerClassLoader();
    CompletableFuture<HttpResponse> response;
    try (HttpClient client =
        new JdkHttpClient.Factory().createClient(blockingConfig(interrupted))) {
      response = executeAsync(client, caller);
    }

    assertTimesOut(response);
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    assertNoThreadKeeps(caller);
  }

  @Test
  void releasesTimeoutThreadAfterCompletedRequestWhenClientCloses() throws Exception {
    ClientConfig config =
        ClientConfig.defaultConfig()
            .readTimeout(Duration.ofMinutes(1))
            .withFilter(next -> request -> new HttpResponse());
    ClassLoader caller = callerClassLoader();
    try (HttpClient client = new JdkHttpClient.Factory().createClient(config)) {
      executeAsync(client, caller).get(5, TimeUnit.SECONDS);
    }

    assertNoThreadKeeps(caller);
  }

  @Test
  void timeoutThreadEndsWhenIdleAndRestartsForTheNextRequest() throws Exception {
    CountDownLatch interrupted = new CountDownLatch(2);
    ClassLoader caller = callerClassLoader();
    // The deadline (1s) is longer than the keep-alive, and must still fire
    try (HttpClient client =
        new JdkHttpClient(
            new JdkHttpClient.Factory(), blockingConfig(interrupted), Duration.ofMillis(100))) {
      assertTimesOut(executeAsync(client, caller));
      // The request thread stays in its pool while the client is open, the timeout thread doesn't
      assertNoThreadKeeps(caller, "-timeout");

      assertTimesOut(executeAsync(client, caller));
      assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    assertNoThreadKeeps(caller);
  }

  private ClientConfig blockingConfig(CountDownLatch interrupted) {
    return ClientConfig.defaultConfig()
        .readTimeout(Duration.ofSeconds(1))
        .withFilter(next ->
            request -> {
              try {
                new CountDownLatch(1).await();
              } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
              }
              return new HttpResponse();
            });
  }

  private static ClassLoader callerClassLoader() {
    return new ClassLoader(JdkHttpClientTimeoutTest.class.getClassLoader()) {};
  }

  private static CompletableFuture<HttpResponse> executeAsync(
      HttpClient client, ClassLoader caller) {
    Thread current = Thread.currentThread();
    ClassLoader previous = current.getContextClassLoader();
    current.setContextClassLoader(caller);
    try {
      return client.executeAsync(new HttpRequest(GET, "/"));
    } finally {
      current.setContextClassLoader(previous);
    }
  }

  private static void assertTimesOut(CompletableFuture<HttpResponse> response) {
    assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
  }

  private static void assertNoThreadKeeps(ClassLoader loader) throws InterruptedException {
    assertNoThreadKeeps(loader, "");
  }

  private static void assertNoThreadKeeps(ClassLoader loader, String nameSuffix)
      throws InterruptedException {
    List<String> threads = threadsKeeping(loader, nameSuffix);
    for (int i = 0; i < 100 && !threads.isEmpty(); i++) {
      Thread.sleep(50);
      threads = threadsKeeping(loader, nameSuffix);
    }
    assertThat(threads).as("threads with the context class loader of a request").isEmpty();
  }

  private static List<String> threadsKeeping(ClassLoader loader, String nameSuffix) {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getContextClassLoader() == loader)
        .map(Thread::getName)
        .filter(name -> name.endsWith(nameSuffix))
        .collect(Collectors.toList());
  }
}
