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
package io.helidon.tests.integration.telemetry.mp.filterselectivity;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.testing.junit5.MatcherWithRetry;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestSpanObservation {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void waitsForDelayedExpectedExport() throws Exception {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        var gate = new ExportGate(capture, SpanKind.CLIENT);
        try (var provider = provider(capture, gate); gate) {
            span(provider, request, "GET", SpanKind.CLIENT).end();
            assertThat("Exporter reached the gate", gate.entered.await(5, TimeUnit.SECONDS), is(true));
            var result = observe(request);
            try {
                assertThrows(TimeoutException.class, () -> result.get(3, TimeUnit.SECONDS));
            } finally {
                gate.release();
            }
            assertThat(result.get(5, TimeUnit.SECONDS), hasSize(1));
        }
    }

    @Test
    void detectsAnAdditionalDelayedServerExport() throws Exception {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        var gate = new ExportGate(capture, SpanKind.SERVER);
        try (var provider = provider(capture, gate); gate) {
            var client = span(provider, request, "GET", SpanKind.CLIENT);
            var server = span(provider, request, "GET /greet/{name}", SpanKind.SERVER);
            client.end();
            server.end();
            assertThat("Server export reached the gate", gate.entered.await(5, TimeUnit.SECONDS), is(true));
            var result = observe(request);
            try {
                assertThrows(TimeoutException.class, () -> result.get(3, TimeUnit.SECONDS));
            } finally {
                gate.release();
            }
            var spans = result.get(5, TimeUnit.SECONDS);
            assertThat(spans, hasSize(2));
            assertThrows(AssertionError.class, () -> TestSpanSelectivity.assertPersonalizedSpans(spans));
        }
    }

    @Test
    void waitsUntilTheProcessorHasAcceptedEverySpanEnd() throws Exception {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        FlushProcessor processor = new FlushProcessor() {
            @Override
            public void onEnd(ReadableSpan span) {
                entered.countDown();
                await(release);
                capture.export(List.of(span.toSpanData()));
            }
        };
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(processor)).build()) {
            var span = span(provider, request, "GET", SpanKind.CLIENT);
            var ending = CompletableFuture.runAsync(span::end);
            assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
            var result = observe(request);
            try {
                assertThrows(TimeoutException.class, () -> result.get(3, TimeUnit.SECONDS));
                assertThat("Flush must follow end admission", processor.flushes.get(), is(0));
            } finally {
                release.countDown();
            }
            ending.get(5, TimeUnit.SECONDS);
            assertThat(result.get(5, TimeUnit.SECONDS), hasSize(1));
            assertThat(processor.flushes.get(), is(1));
        }
    }

    @Test
    void timeoutIdentifiesTheOutstandingSpanAndTraceAndPermitsRetry() throws Exception {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        FlushProcessor processor = collecting(capture);
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(processor)).build()) {
            var span = span(provider, request, "unfinished-request", SpanKind.CLIENT);
            try {
                var failure = assertThrows(AssertionError.class,
                        () -> request.await(Duration.ofMillis(20)));
                assertThat(failure.getMessage(), containsString(request.traceId()));
                assertThat(failure.getMessage(), containsString(span.getSpanContext().getSpanId()));
                assertThat(failure.getMessage(), containsString("unfinished-request"));
                assertThat(failure.getMessage(), containsString("CLIENT"));
            } finally {
                span.end();
            }
            var snapshot = request.await(TIMEOUT);
            assertThat(snapshot, hasSize(1));
            assertThat("A completed observation is idempotent", request.await(TIMEOUT), sameInstance(snapshot));
        }
    }

    @Test
    void interruptedObservationPreservesInterruptionAndPermitsRetry() throws Exception {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(collecting(capture))).build()) {
            var span = span(provider, request, "interrupted-request", SpanKind.CLIENT);
            var interrupted = new AtomicBoolean();
            var failure = new AtomicReference<Throwable>();
            var observer = Thread.ofVirtual().start(() -> {
                try {
                    request.await(TIMEOUT);
                    failure.set(new AssertionError("Observation finished with a pending span"));
                } catch (InterruptedException e) {
                    interrupted.set(Thread.currentThread().isInterrupted());
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            try {
                MatcherWithRetry.assertThatWithRetry("Observer reached the pending-span drain", observer::getState,
                                                     is(Thread.State.TIMED_WAITING), 50, 100);
                observer.interrupt();
                assertThat(observer.join(Duration.ofSeconds(5)), is(true));
                assertThat(failure.get(), nullValue());
                assertThat(interrupted.get(), is(true));
            } finally {
                observer.interrupt();
                span.end();
                assertThat(observer.join(Duration.ofSeconds(5)), is(true));
            }
            assertThat(request.await(TIMEOUT), hasSize(1));
        }
    }

    @Test
    void rejectsSpansStartedAfterTheRequestCompletionBoundary() {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(collecting(capture))).build()) {
            var original = span(provider, request, "original", SpanKind.CLIENT);
            try {
                assertThrows(AssertionError.class, () -> request.await(Duration.ofMillis(20)));
                span(provider, request, "late-server", SpanKind.SERVER).end();
            } finally {
                original.end();
            }
            var failure = assertThrows(AssertionError.class, () -> request.await(TIMEOUT));
            assertThat(failure.getMessage(), containsString("span started after the request completion boundary"));
        }
    }

    @Test
    void rejectsMissingExportsEvenWhenFlushReportsSuccess() {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(new FlushProcessor())).build()) {
            span(provider, request, "not-exported", SpanKind.CLIENT).end();
            var failure = assertThrows(AssertionError.class, () -> request.await(TIMEOUT));
            assertThat(failure.getMessage(), containsString("completed spans were not exported"));
        }
    }

    @Test
    void reportsFailedFlush() {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        FlushProcessor processor = new FlushProcessor() {
            @Override
            public CompletableResultCode forceFlush() {
                return CompletableResultCode.ofFailure();
            }
        };
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(processor)).build()) {
            var failure = assertThrows(AssertionError.class, () -> request.await(TIMEOUT));
            assertThat(failure.getMessage(), containsString("flush failed"));
            assertThat(failure.getMessage(), containsString(request.traceId()));
        }
    }

    @Test
    void reportsIncompleteFlush() {
        var capture = new TestSpanExporter();
        var request = capture.observe();
        FlushProcessor processor = new FlushProcessor() {
            @Override
            public CompletableResultCode forceFlush() {
                return new CompletableResultCode();
            }
        };
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(processor)).build()) {
            var failure = assertThrows(AssertionError.class,
                    () -> request.await(Duration.ofMillis(20)));
            assertThat(failure.getMessage(), containsString("flush timed out"));
        }
    }

    @Test
    void isolatesOverlappingRequestsAndReturnsImmutableSnapshots() throws Exception {
        var capture = new TestSpanExporter();
        var first = capture.observe();
        var second = capture.observe();
        FlushProcessor processor = new FlushProcessor() {
            @Override
            public void onEnd(ReadableSpan span) {
                capture.export(List.of(span.toSpanData()));
            }
        };
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture.track(processor)).build()) {
            var firstSpan = span(provider, first, "first", SpanKind.CLIENT);
            var secondSpan = span(provider, second, "second", SpanKind.CLIENT);
            firstSpan.end();
            var firstResult = first.await(TIMEOUT);
            assertThat(firstResult.stream().map(SpanData::getName).toList(), is(List.of("first")));
            assertThrows(UnsupportedOperationException.class, firstResult::clear);
            secondSpan.end();
            var secondResult = second.await(TIMEOUT);
            assertThat(secondResult.stream().map(SpanData::getName).toList(), is(List.of("second")));
            assertThat(firstResult, hasSize(1));
        }
    }

    private static FlushProcessor collecting(TestSpanExporter capture) {
        return new FlushProcessor() {
            @Override
            public void onEnd(ReadableSpan span) {
                capture.export(List.of(span.toSpanData()));
            }
        };
    }

    private static SdkTracerProvider provider(TestSpanExporter capture, SpanExporter exporter) {
        return SdkTracerProvider.builder().addSpanProcessor(capture.track(BatchSpanProcessor.builder(exporter)
                .setMaxExportBatchSize(1).setScheduleDelay(Duration.ofDays(1)).build())).build();
    }

    private static Span span(SdkTracerProvider provider, TestSpanExporter.RequestSpans request, String name, SpanKind kind) {
        return provider.get("observation-tests").spanBuilder(name).setParent(request.context()).setSpanKind(kind).startSpan();
    }

    private static CompletableFuture<List<SpanData>> observe(TestSpanExporter.RequestSpans request) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return request.await(TIMEOUT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Test gate was not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static class FlushProcessor implements SpanProcessor {
        private final AtomicInteger flushes = new AtomicInteger();

        @Override
        public void onStart(Context context, ReadWriteSpan span) {
        }

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {
        }

        @Override
        public boolean isEndRequired() {
            return true;
        }

        @Override
        public CompletableResultCode forceFlush() {
            flushes.incrementAndGet();
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }

    private static final class ExportGate implements SpanExporter {
        private final TestSpanExporter capture;
        private final SpanKind heldKind;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableResultCode released = new CompletableResultCode();

        private ExportGate(TestSpanExporter capture, SpanKind heldKind) {
            this.capture = capture;
            this.heldKind = heldKind;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            if (spans.stream().noneMatch(span -> span.getKind() == heldKind)) {
                return capture.export(spans);
            }
            var result = new CompletableResultCode();
            entered.countDown();
            released.whenComplete(() -> {
                capture.export(spans);
                result.succeed();
            });
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            release();
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public void close() {
            release();
        }

        private void release() {
            released.succeed();
        }
    }
}
