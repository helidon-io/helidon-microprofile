/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.IdGenerator;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Collects complete, isolated request traces instead of using span counts as completion signals.
 */
@ApplicationScoped
public class TestSpanExporter implements SpanExporter {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Map<String, RequestSpans> requests = new HashMap<>();
    private SpanProcessor processor;
    private boolean stopped;

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        lock.lock();
        try {
            if (stopped) {
                return CompletableResultCode.ofFailure();
            }
            for (var span : spans) {
                var request = requests.get(span.getTraceId());
                if (request != null) {
                    request.exported.add(span);
                }
            }
            return CompletableResultCode.ofSuccess();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        lock.lock();
        try {
            stopped = true;
            requests.clear();
            changed.signalAll();
            return CompletableResultCode.ofSuccess();
        } finally {
            lock.unlock();
        }
    }

    RequestSpans observe() {
        lock.lock();
        try {
            if (stopped) {
                throw new IllegalStateException("Span exporter has stopped");
            }
            var request = new RequestSpans();
            requests.put(request.traceId(), request);
            return request;
        } finally {
            lock.unlock();
        }
    }

    SpanProcessor track(SpanProcessor delegate) {
        lock.lock();
        try {
            if (processor != null) {
                throw new IllegalStateException("Request observation requires exactly one configured span processor");
            }
            processor = delegate;
        } finally {
            lock.unlock();
        }
        return new SpanProcessor() {
            @Override
            public void onStart(Context parentContext, ReadWriteSpan span) {
                lock.lock();
                try {
                    var request = requests.get(span.getSpanContext().getTraceId());
                    if (request != null) {
                        String id = span.getSpanContext().getSpanId();
                        request.started.put(id, id + " " + span.getKind() + " " + span.getName());
                        request.pending.add(id);
                        if (request.state != State.OPEN) {
                            request.lateStart = true;
                        }
                    }
                } finally {
                    lock.unlock();
                }
                if (delegate.isStartRequired()) {
                    delegate.onStart(parentContext, span);
                }
            }

            @Override
            public boolean isStartRequired() {
                return true;
            }

            @Override
            public void onEnd(ReadableSpan span) {
                // Acknowledging before delegation would allow forceFlush to race ahead of the enqueue.
                if (delegate.isEndRequired()) {
                    delegate.onEnd(span);
                }
                lock.lock();
                try {
                    var request = requests.get(span.getSpanContext().getTraceId());
                    if (request != null) {
                        request.pending.remove(span.getSpanContext().getSpanId());
                        changed.signalAll();
                    }
                } finally {
                    lock.unlock();
                }
            }

            @Override
            public boolean isEndRequired() {
                return true;
            }

            @Override
            public CompletableResultCode forceFlush() {
                return delegate.forceFlush();
            }

            @Override
            public CompletableResultCode shutdown() {
                return delegate.shutdown();
            }
        };
    }

    private enum State { OPEN, DRAINING, COMPLETE }

    /**
     * OPEN collects starts. After the synchronous HTTP response is consumed, DRAINING waits for all
     * starts to finish passing through the processor, then checks its export barrier. COMPLETE retains
     * an immutable snapshot and releases the registry entry. A timeout or interruption retains the
     * entry for late callbacks and a possible retry; exporter shutdown releases remaining entries.
     * No SDK or worker is owned by this observation.
     */
    final class RequestSpans {
        private final SpanContext parent = SpanContext.create(IdGenerator.random().generateTraceId(),
                IdGenerator.random().generateSpanId(), TraceFlags.getSampled(), TraceState.getDefault());
        private final Map<String, String> started = new LinkedHashMap<>();
        private final Set<String> pending = new HashSet<>();
        private final List<SpanData> exported = new ArrayList<>();
        private State state = State.OPEN;
        private boolean lateStart;
        private List<SpanData> snapshot;

        Context context() {
            // A non-recording parent supplies isolation without introducing an extra exported test span.
            return Context.root().with(Span.wrap(parent));
        }

        String traceId() {
            return parent.getTraceId();
        }

        List<SpanData> await(Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            try {
                lock.lockInterruptibly();
                try {
                    if (state == State.COMPLETE) {
                        return snapshot;
                    }
                    state = State.DRAINING;
                    while (!pending.isEmpty() && !stopped) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) {
                            throw failure("span completion timed out");
                        }
                        changed.awaitNanos(remaining);
                    }
                    checkOpen();
                } finally {
                    lock.unlock();
                }
                var flush = processor.forceFlush();
                flush.join(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Interrupted while flushing request spans");
                }
                lock.lockInterruptibly();
                try {
                    if (!flush.isDone()) {
                        throw failure("export flush timed out");
                    }
                    if (!flush.isSuccess()) {
                        throw failure("export flush failed");
                    }
                    checkOpen();
                    var exportedIds = exported.stream().map(SpanData::getSpanId).collect(Collectors.toSet());
                    if (!exportedIds.equals(started.keySet())) {
                        throw failure("completed spans were not exported");
                    }
                    snapshot = List.copyOf(exported);
                    state = State.COMPLETE;
                    requests.remove(traceId());
                    return snapshot;
                } finally {
                    lock.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }

        private void checkOpen() {
            if (processor == null) {
                throw failure("no span processor registered");
            }
            if (stopped) {
                throw failure("exporter stopped before observation completed");
            }
            if (lateStart) {
                throw failure("span started after the request completion boundary");
            }
        }

        private AssertionError failure(String reason) {
            return new AssertionError("Trace " + traceId() + ": " + reason
                    + "; outstanding spans=" + pending.stream().map(started::get).toList()
                    + "; exported spans=" + exported.stream()
                    .map(span -> span.getSpanId() + " " + span.getKind() + " " + span.getName()).toList());
        }
    }
}
