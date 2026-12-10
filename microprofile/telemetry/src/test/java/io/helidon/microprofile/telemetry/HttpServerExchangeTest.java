/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.helidon.microprofile.telemetry;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

class HttpServerExchangeTest {
    @Test
    void concurrentRoutingAttemptsShareOneAdmissionAndCompletion() throws Exception {
        var sdk = TelemetryTestSupport.owner(Map.of());
        sdk.initialize();
        var admitted = new AtomicInteger();
        var measured = new AtomicInteger();
        var exchange = new HttpServerExchange(() -> {
            admitted.incrementAndGet();
            return new HttpServerObservation(sdk.acquire(), _ -> measured.incrementAndGet(), true);
        });
        try {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var attempts = IntStream.range(0, 16)
                        .mapToObj(_ -> executor.submit(exchange::observation)).toList();
                var observed = attempts.getFirst().get(5, TimeUnit.SECONDS);
                for (var attempt : attempts) {
                    assertThat(attempt.get(5, TimeUnit.SECONDS), sameInstance(observed));
                }
                var completions = IntStream.range(0, 16)
                        .mapToObj(_ -> executor.submit(() -> exchange.complete(null))).toList();
                for (var completion : completions) {
                    completion.get(5, TimeUnit.SECONDS);
                }
                assertThat(exchange.observation(), sameInstance(observed));
            }
            assertThat(admitted.get(), is(1));
            assertThat(measured.get(), is(1));
        } finally {
            exchange.complete(null);
            sdk.close();
        }
    }

    @Test
    void completionBeforeApplicationAdmissionDoesNotAcquireTheSdk() {
        var admitted = new AtomicInteger();
        var exchange = new HttpServerExchange(() -> {
            admitted.incrementAndGet();
            throw new AssertionError("A native request must not admit application telemetry");
        });
        exchange.complete(null);
        assertThat(exchange.observation(), nullValue());
        exchange.complete(null);
        assertThat(admitted.get(), is(0));
    }

    @Test
    void shutdownWaitsForAnAdmissionAlreadyInProgress() throws Exception {
        var sdk = TelemetryTestSupport.owner(Map.of());
        sdk.initialize();
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var measured = new AtomicInteger();
        var exchange = new HttpServerExchange(() -> {
            var observation = new HttpServerObservation(sdk.acquire(), _ -> measured.incrementAndGet(), true);
            entered.countDown();
            try {
                assertThat(proceed.await(5, TimeUnit.SECONDS), is(true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                observation.complete(e);
                throw new AssertionError(e);
            } catch (RuntimeException | Error e) {
                observation.complete(e);
                throw e;
            }
            return observation;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var admission = executor.submit(exchange::observation);
            assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
            var completion = executor.submit(() -> exchange.complete(null));
            proceed.countDown();
            admission.get(5, TimeUnit.SECONDS);
            completion.get(5, TimeUnit.SECONDS);
            assertThat(measured.get(), is(1));
        } finally {
            proceed.countDown();
            exchange.complete(null);
            sdk.close();
        }
    }
}
