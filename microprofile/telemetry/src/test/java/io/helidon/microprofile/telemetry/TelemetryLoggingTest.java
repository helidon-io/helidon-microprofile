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

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.testing.junit5.MatcherWithRetry;
import io.helidon.logging.common.spi.LoggingProvider;
import io.helidon.telemetry.logging.LogBridge;
import io.helidon.telemetry.logging.LogBridgeContext;
import io.helidon.telemetry.logging.spi.LogBridgeProvider;
import io.helidon.tracing.providers.opentelemetry.HelidonOpenTelemetry;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TelemetryLoggingTest {
    private static final AtomicInteger STOPS = new AtomicInteger();
    private static final AtomicInteger CLOSES = new AtomicInteger();
    private static LogBridgeContext context;
    private static Runnable startAction;
    private static Runnable stopAction;
    private static Runnable closeAction;

    @TempDir
    Path directory;

    @Test
    void startupPublicationOnAnotherThreadDeclinesWithoutWaitingForInitialization() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            startAction = () -> {
                var completed = new CountDownLatch(1);
                var publications = new AtomicInteger();
                var publisher = Thread.ofVirtual().start(() -> {
                    try {
                        context.publish("during-startup", publications::incrementAndGet);
                    } finally {
                        completed.countDown();
                    }
                });
                try {
                    assertThat(completed.await(2, TimeUnit.SECONDS), is(true));
                    assertThat(publications.get(), is(0));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } finally {
                    publisher.interrupt();
                }
            };
            try {
                owner.initialize();
            } finally {
                owner.close();
            }
        }
    }

    @Test
    void initializationCallbackCannotCloseAndReopenTheOwner() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            startAction = () -> assertThrows(IllegalStateException.class, owner::close);
            try {
                owner.initialize();
                try (var lease = owner.acquire()) {
                    assertThat(lease == null, is(false));
                }
            } finally {
                owner.close();
            }
        }
    }

    @Test
    void cleanupCallbackCannotWaitForItsOwnCleanup() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            closeAction = () -> assertThrows(IllegalStateException.class, owner::close);
            var result = new CompletableFuture<Void>();
            var closer = Thread.ofVirtual().start(() -> {
                try {
                    owner.close();
                    result.complete(null);
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
            try {
                result.get(2, TimeUnit.SECONDS);
            } finally {
                closer.interrupt();
                closer.join(5000);
                closeAction = () -> { };
                owner.close();
            }
        }
    }

    @Test
    void repeatedInitializationDoesNotCloseTheRunningOwner() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            try {
                owner.initialize();
                assertThrows(IllegalStateException.class, owner::initialize);
                try (var lease = owner.acquire()) {
                    assertThat(lease == null, is(false));
                }
                assertThat(CLOSES.get(), is(0));
            } finally {
                owner.close();
            }
        }
    }

    @Test
    void initializationCallbackCannotInitializeRecursively() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            var first = new AtomicBoolean(true);
            startAction = () -> {
                if (first.getAndSet(false)) {
                    assertThrows(IllegalStateException.class, owner::initialize);
                }
            };
            try {
                owner.initialize();
                try (var lease = owner.acquire()) {
                    assertThat(lease == null, is(false));
                }
            } finally {
                owner.close();
            }
        }
    }

    @Test
    void discoversAndOwnsOnlyItsBridge() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            assertThat(context.telemetry(), sameInstance(owner.telemetry()));
            owner.close();
            owner.close();
            assertThat(STOPS.get(), is(1));
            assertThat(CLOSES.get(), is(1));
        }
    }

    @Test
    void publicationSuppressesRecursionDiagnosticsAndRestoresGuardAfterFailure() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            try {
                var calls = new AtomicInteger();
                context.publish("application", () -> {
                    calls.incrementAndGet();
                    context.publish("nested", calls::incrementAndGet);
                    assertThrows(IllegalStateException.class, owner::close);
                });
                context.publish("io.opentelemetry.exporter", calls::incrementAndGet);
                assertThrows(IllegalStateException.class,
                             () -> context.publish("broken-formatter", () -> { throw new IllegalStateException("Synthetic failure"); }));
                context.publish("application", calls::incrementAndGet);
                assertThat(calls.get(), is(2));
                owner.close();
                context.publish("after-close", calls::incrementAndGet);
                assertThat(calls.get(), is(2));
            } finally {
                owner.close();
            }
        }
    }

    @Test
    void shutdownDetachesBeforeDrainingAndReleasesResourcesAfterPublication() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var stopped = new CountDownLatch(1);
            stopAction = stopped::countDown;
            var publisher = Thread.ofVirtual().start(LogBridgeContext.withOrigin(Context.root(), LogBridgeContext.Origin.APPLICATION)
                    .wrap(() -> context.publish("application", () -> {
                        entered.countDown();
                        await(release);
                    })));
            Thread closer = null;
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
                closer = Thread.ofVirtual().start(owner::close);
                assertThat(stopped.await(5, TimeUnit.SECONDS), is(true));
                Thread draining = closer;
                MatcherWithRetry.assertThatWithRetry("Shutdown reached the outstanding-publication drain",
                                                     draining::getState, is(Thread.State.WAITING), 50, 100);
                assertThat(CLOSES.get(), is(0));
                assertThat(owner.acquire(), nullValue());
                var calls = new AtomicInteger();
                context.publish("after-stop", calls::incrementAndGet);
                assertThat(calls.get(), is(0));
            } finally {
                release.countDown();
                publisher.join(5000);
                if (closer != null) {
                    closer.join(5000);
                    assertThat(closer.isAlive(), is(false));
                }
                owner.close();
            }
            assertThat(CLOSES.get(), is(1));
        }
    }

    @Test
    void interruptedDrainRetainsBridgeResourcesAndCanBeRetried() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            var lease = owner.acquire();
            var stopped = new CountDownLatch(1);
            stopAction = stopped::countDown;
            var interrupted = new AtomicBoolean();
            var closer = Thread.ofVirtual().start(() -> {
                assertThrows(IllegalStateException.class, owner::close);
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            try {
                assertThat(stopped.await(5, TimeUnit.SECONDS), is(true));
                closer.interrupt();
                closer.join(5000);
                assertThat(closer.isAlive(), is(false));
                assertThat(interrupted.get(), is(true));
                assertThat(CLOSES.get(), is(0));
                assertThat(owner.acquire(), nullValue());
            } finally {
                lease.close();
                owner.close();
            }
            assertThat(CLOSES.get(), is(1));
        }
    }

    @Test
    void failedBridgeCleanupCanBeRetriedWithoutReopeningAdmission() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            var fail = new AtomicBoolean(true);
            closeAction = () -> {
                if (fail.getAndSet(false)) {
                    throw new IllegalStateException("Synthetic bridge cleanup failure");
                }
            };
            assertThrows(IllegalStateException.class, owner::close);
            assertThat(owner.acquire(), nullValue());
            owner.close();
            owner.close();
            assertThat(STOPS.get(), is(1));
            assertThat(CLOSES.get(), is(1));
        }
    }

    @Test
    void partialStartupRetainsBridgeWhenCleanupFailsAndPreservesOriginalFailure() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            var startup = new IllegalStateException("Synthetic adapter startup failure");
            var cleanup = new IllegalStateException("Synthetic partial startup cleanup failure");
            startAction = () -> { throw startup; };
            var fail = new AtomicBoolean(true);
            stopAction = () -> {
                if (fail.getAndSet(false)) {
                    throw cleanup;
                }
            };
            try {
                var failure = assertThrows(IllegalStateException.class, owner::initialize);
                assertThat(failure, sameInstance(startup));
                assertThat(failure.getSuppressed().length, is(1));
                assertThat(failure.getSuppressed()[0], sameInstance(cleanup));
                assertThat(CLOSES.get(), is(0));
                assertThat(owner.acquire(), nullValue());
                owner.close();
                owner.close();
                assertThat(STOPS.get(), is(1));
                assertThat(CLOSES.get(), is(1));
            } finally {
                stopAction = () -> { };
                owner.close();
            }
        }
    }

    @Test
    void collectsConflictingAndIncompatibleAdaptersBeforeInstallation() throws Exception {
        try (var _ = providers(Provider.class, UnsupportedProvider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            var failure = assertThrows(RuntimeException.class, owner::initialize);
            assertThat(failure.getMessage(), containsString("at most one"));
            assertThat(failure.getMessage(), containsString("active logging backend"));
            assertThat(context, nullValue());
            assertThat(owner.acquire(), nullValue());
            owner.close();
        }
    }

    @Test
    void disabledSdkDoesNotInstallAdapter() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of("otel.sdk.disabled", "true"));
            owner.initialize();
            assertThat(context, nullValue());
            owner.close();
        }
    }

    @Test
    void failedStopRetainsResourcesUntilRetry() throws Exception {
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            var fail = new AtomicBoolean(true);
            stopAction = () -> {
                if (fail.getAndSet(false)) {
                    throw new IllegalStateException("Synthetic stop failure");
                }
            };
            assertThrows(IllegalStateException.class, owner::close);
            assertThat(CLOSES.get(), is(0));
            assertThat(owner.acquire(), nullValue());
            owner.close();
            assertThat(CLOSES.get(), is(1));
        }
    }

    @Test
    void concurrentClosersSerializeBridgeCleanup() throws Exception {
        try (var _ = providers(Provider.class); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            stopAction = () -> {
                entered.countDown();
                await(release);
            };
            try {
                var first = CompletableFuture.runAsync(owner::close, executor);
                assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
                var secondStarted = new CountDownLatch(1);
                var second = CompletableFuture.runAsync(() -> {
                    secondStarted.countDown();
                    owner.close();
                }, executor);
                assertThat(secondStarted.await(5, TimeUnit.SECONDS), is(true));
                assertThat(CLOSES.get(), is(0));
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
                second.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                owner.close();
            }
            assertThat(STOPS.get(), is(1));
            assertThat(CLOSES.get(), is(1));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void borrowedSdkAndAgentKeepExternalOwnership(boolean agent) throws Exception {
        GlobalOpenTelemetry.resetForTest();
        try (var _ = providers(Provider.class);
             var borrowed = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                     .addSpanProcessor(SimpleSpanProcessor.create(new TestSpanExporter())).build()).build()) {
            GlobalOpenTelemetry.set(borrowed);
            var owner = TelemetryTestSupport.owner(Map.of("io.helidon.telemetry.otel.use-existing-instance", "true",
                                                         HelidonOpenTelemetry.OTEL_AGENT_PRESENT_PROPERTY, Boolean.toString(agent)));
            try {
                owner.initialize();
                assertThat(owner.telemetry(), sameInstance(GlobalOpenTelemetry.get()));
                assertThat(context == null, is(agent));
                owner.close();
                var span = borrowed.getTracer("borrowed").spanBuilder("still-open").startSpan();
                assertThat(span.isRecording(), is(true));
                span.end();
            } finally {
                owner.close();
                GlobalOpenTelemetry.resetForTest();
            }
        }
    }

    @Test
    void interruptedConcurrentCloserDoesNotStealCleanupOwnership() throws Exception {
        try (var _ = providers(Provider.class); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = TelemetryTestSupport.owner(Map.of());
            owner.initialize();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            stopAction = () -> {
                entered.countDown();
                await(release);
            };
            try {
                var first = CompletableFuture.runAsync(owner::close, executor);
                assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
                var interrupted = CompletableFuture.supplyAsync(() -> {
                    Thread.currentThread().interrupt();
                    assertThrows(IllegalStateException.class, owner::close);
                    return Thread.currentThread().isInterrupted();
                }, executor);
                assertThat(interrupted.get(5, TimeUnit.SECONDS), is(true));
                assertThat(owner.acquire(), nullValue());
                assertThat(CLOSES.get(), is(0));
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                owner.close();
            }
            assertThat(STOPS.get(), is(1));
            assertThat(CLOSES.get(), is(1));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void routesOnlyApplicationOriginUnlessRuntimeTelemetryIsEnabled(boolean runtime) throws Exception {
        Map<String, String> settings = Map.of("otel.sdk.disabled", Boolean.toString(!runtime),
                "otel.traces.exporter", "none", "otel.metrics.exporter", "none", "otel.logs.exporter", "none");
        var previous = new HashMap<String, String>();
        settings.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        try (var _ = providers(Provider.class)) {
            var owner = TelemetryTestSupport.owner(Map.of());
            try {
                owner.initialize();
                var calls = new AtomicInteger();
                for (var origin : LogBridgeContext.Origin.values()) {
                    try (var _ = LogBridgeContext.withOrigin(Context.root(), origin).makeCurrent()) {
                        context.publish("same-logger-for-every-origin", calls::incrementAndGet);
                    }
                }
                assertThat(calls.get(), is(runtime ? 3 : 1));
            } finally {
                owner.close();
            }
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, value);
                }
            });
        }
    }

    private AutoCloseable providers(Class<?>... types) throws Exception {
        STOPS.set(0);
        CLOSES.set(0);
        context = null;
        startAction = () -> { };
        stopAction = () -> { };
        closeAction = () -> { };
        var services = directory.resolve("META-INF/services");
        Files.createDirectories(services);
        var names = new StringBuilder();
        for (var type : types) {
            names.append(type.getName()).append('\n');
        }
        Files.writeString(services.resolve(LogBridgeProvider.class.getName()), names);
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        var loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, previous);
        thread.setContextClassLoader(loader);
        var origin = LogBridgeContext.withOrigin(Context.current(), LogBridgeContext.Origin.APPLICATION).makeCurrent();
        return () -> {
            origin.close();
            thread.setContextClassLoader(previous);
            loader.close();
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for test publication");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public static class Provider implements LogBridgeProvider {
        @Override
        public boolean supports(LoggingProvider provider) {
            return true;
        }

        @Override
        public LogBridge create(LogBridgeContext installed) {
            context = installed;
            return new LogBridge() {
                private boolean stopped;
                private boolean closed;

                @Override
                public void start() {
                    startAction.run();
                }

                @Override
                public boolean active() {
                    return !stopped && !closed;
                }

                @Override
                public void stop() {
                    if (!stopped) {
                        stopAction.run();
                        stopped = true;
                        STOPS.incrementAndGet();
                    }
                }

                @Override
                public void close() {
                    if (!closed) {
                        closeAction.run();
                        closed = true;
                        CLOSES.incrementAndGet();
                    }
                }
            };
        }
    }

    public static class UnsupportedProvider extends Provider {
        @Override
        public boolean supports(LoggingProvider provider) {
            return false;
        }
    }
}
