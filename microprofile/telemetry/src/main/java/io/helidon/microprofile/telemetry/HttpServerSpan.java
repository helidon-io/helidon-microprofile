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

import io.helidon.telemetry.logging.LogBridgeContext;
import io.helidon.tracing.Scope;
import io.helidon.tracing.Span;

import io.opentelemetry.context.Context;
import jakarta.ws.rs.core.Response;

/**
 * Coordinates an optional server span and application log origin with thread-confined activations for Jersey phases.
 * An origin-only instance covers matched application work and response processing when tracing is vetoed;
 * it uses the observation and method-span reservations without owning another SDK lease.
 * Each phase's terminal event runs on the thread that entered that phase, including async resumption.
 * Phase activations are paired across Jersey callbacks, so they use an explicitly managed thread-local
 * stack rather than a lexically bound scoped value. Closing the last activation removes its thread-local
 * entry. The request's terminal event drains any remaining activations owned by that request.
 */
final class HttpServerSpan {
    static final String PROPERTY = HttpServerSpan.class.getName();
    private static final Runnable NO_OP = () -> { };
    // Clear values as phases exit. Idle slots retain no request or deployment objects.
    private static final ThreadLocal<Activation> ACTIVATIONS = new ThreadLocal<>();

    private final SpanLifecycle completion;
    private final HttpServerObservation observation;
    private final Context propagated;
    private volatile int selectedStatus;

    HttpServerSpan(Span span, TelemetrySdk.Lease lease, HttpServerObservation observation) {
        this.completion = new SpanLifecycle(span, lease, true);
        this.observation = observation;
        this.propagated = null;
    }

    HttpServerSpan(Context propagated) {
        this.completion = null;
        this.observation = null;
        this.propagated = propagated;
    }

    HttpServerSpan(HttpServerObservation observation) {
        this.completion = null;
        this.observation = observation;
        this.propagated = null;
    }

    boolean tracing() {
        return completion != null;
    }

    Span span() {
        return completion.span();
    }

    void activate(Phase phase) {
        Scope scope;
        if (phase == Phase.METHOD || phase == Phase.REQUEST_FILTERS) {
            scope = completion != null ? completion.activate()
                    : new PropagationScope(LogBridgeContext.withOrigin(propagated == null ? Context.current() : propagated,
                                                                      LogBridgeContext.Origin.APPLICATION).makeCurrent());
        } else {
            scope = activateResponse();
        }
        if (scope != null) {
            ACTIVATIONS.set(new Activation(this, phase, scope, ACTIVATIONS.get()));
        }
    }

    Scope activateResponse() {
        var method = observation == null ? null : observation.methodSpan();
        if (method != null) {
            return method.activate();
        }
        return completion != null ? completion.activate()
                : new PropagationScope(LogBridgeContext.withOrigin(propagated == null ? Context.current() : propagated,
                                                                  LogBridgeContext.Origin.APPLICATION).makeCurrent());
    }

    void returned(Throwable failure) {
        if (completion != null) {
            completion.returned(true, failure);
        }
    }

    void complete(Throwable failure) {
        if (completion != null) {
            try {
                int status = observation == null ? failure == null ? selectedStatus : 0 : observation.status();
                if (status != 0) {
                    HttpSemantics.serverResponse(completion.span(), status, Response.Status.Family.familyOf(status));
                }
                HttpSemantics.failure(completion.span(), failure);
            } finally {
                completion.responseCompleted(observation == null ? null : observation.endTime(), failure, NO_OP);
            }
        }
    }

    void response(int status) {
        selectedStatus = status;
    }

    void failed(Throwable failure) {
        if (completion != null) {
            HttpSemantics.failure(completion.span(), failure);
            completion.failed(failure);
        }
        var method = observation == null ? null : observation.methodSpan();
        if (method != null) {
            method.failed(failure);
        }
    }

    void deactivate(Phase phase) {
        var current = ACTIVATIONS.get();
        if (current == null) {
            ACTIVATIONS.remove();
        } else if (current.owner() == this && current.phase() == phase) {
            closeActivation(current);
        }
    }

    void finished(boolean responseWritten, Throwable failure) {
        Throwable cleanupFailure = null;
        var current = ACTIVATIONS.get();
        while (current != null && current.owner() == this) {
            try {
                closeActivation(current);
            } catch (RuntimeException | Error e) {
                cleanupFailure = addFailure(cleanupFailure, e);
            }
            current = ACTIVATIONS.get();
        }
        // A lookup of an unbound ThreadLocal installs a null entry; remove that entry as well.
        if (current == null) {
            ACTIVATIONS.remove();
        }
        try {
            if (!responseWritten) {
                if (observation == null) {
                    complete(failure);
                } else {
                    observation.jerseyFinished(failure);
                }
            }
        } catch (RuntimeException | Error e) {
            cleanupFailure = addFailure(cleanupFailure, e);
        }
        if (cleanupFailure instanceof RuntimeException exception) {
            throw exception;
        }
        if (cleanupFailure instanceof Error error) {
            throw error;
        }
    }

    private static void closeActivation(Activation activation) {
        if (activation.previous() == null) {
            ACTIVATIONS.remove();
        } else {
            ACTIVATIONS.set(activation.previous());
        }
        activation.scope().close();
    }

    private static Throwable addFailure(Throwable primary, Throwable failure) {
        if (primary == null) {
            return failure;
        }
        if (primary != failure) {
            primary.addSuppressed(failure);
        }
        return primary;
    }

    enum Phase {
        REQUEST_FILTERS, METHOD, RESPONSE_FILTERS, MAPPING
    }

    private static final class PropagationScope implements Scope {
        private final io.opentelemetry.context.Scope scope;
        private boolean closed;

        private PropagationScope(io.opentelemetry.context.Scope scope) {
            this.scope = scope;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                scope.close();
            }
        }

        @Override
        public boolean isClosed() {
            return closed;
        }
    }

    private record Activation(HttpServerSpan owner, Phase phase, Scope scope, Activation previous) {
    }
}
