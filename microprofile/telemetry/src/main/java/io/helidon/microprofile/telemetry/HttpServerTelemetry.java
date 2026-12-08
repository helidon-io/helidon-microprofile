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

import java.io.IOException;
import java.util.Deque;
import java.util.LinkedList;
import java.util.Set;

import io.helidon.tracing.Scope;
import io.helidon.tracing.Span;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;

import io.opentelemetry.context.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ExtendedUriInfo;
import org.glassfish.jersey.server.model.Resource;
import org.glassfish.jersey.server.monitoring.RequestEvent;
import org.glassfish.jersey.server.monitoring.RequestEventListener;

/**
 * Coordinates server telemetry across Jersey phases, preserving one shared request observation.
 * Thin adapters supply request, response, and writer callbacks. This component installs terminal
 * hooks and coordinates SDK admission, resource metadata and signal processors; {@link HttpServerObservation}
 * and {@link SpanLifecycle} retain their separate completion and span-activation ownership.
 * <p>
 * This shared listener and its processors carry no mutable per-request state. Request properties and
 * the existing lifecycle objects carry that state, including asynchronous response processing.
 */
@Singleton
final class HttpServerTelemetry implements RequestEventListener {
    private final TelemetrySdk sdk;
    private final HttpServerMetrics metrics;
    private final HttpServerTracing tracing;
    private final TelemetryRequest telemetryRequest;
    private final Set<String> knownMethods;

    @Inject
    HttpServerTelemetry(TelemetrySdk sdk, HttpServerMetrics metrics, HttpServerTracing tracing,
                        TelemetryRequest telemetryRequest) {
        this.sdk = sdk;
        this.metrics = metrics;
        this.tracing = tracing;
        this.telemetryRequest = telemetryRequest;
        this.knownMethods = sdk.knownMethods();
    }

    RequestEventListener listener(ContainerRequestContext request) {
        return sdk.instrumentationEnabled() || sdk.propagationRequired(request.getHeaders()) ? this : null;
    }

    HttpServerExchange exchange(ServerRequest request, ServerResponse response) {
        var exchange = new HttpServerExchange(() -> observation(request.prologue().method().text(),
                                                                request.requestedUri().scheme(), response, request));
        if (sdk.runtimeEnabled()) {
            exchange.observation();
        }
        return exchange;
    }

    void beforeMatching(ContainerRequestContext request, ServerResponse response, HttpServerExchange exchange) {
        var observation = exchange == null
                ? observation(request.getMethod(), request.getUriInfo().getRequestUri().getScheme(), response, null)
                : exchange.observation();
        if (observation != null) {
            request.setProperty(HttpServerObservation.PROPERTY, observation);
            var jerseyRequest = (ContainerRequest) request;
            jerseyRequest.setWriter(new TelemetryResponseWriter(jerseyRequest.getResponseWriter(), observation));
        }
    }

    void matched(ContainerRequestContext request, ResourceInfo resourceInfo, ServerResponse response) {
        if (!sdk.instrumentationEnabled()) {
            if (sdk.propagationRequired(request.getHeaders())) {
                Context extracted = tracing.extract(request);
                if (extracted != Context.root()) {
                    var propagation = new HttpServerSpan(extracted);
                    request.setProperty(HttpServerSpan.PROPERTY, propagation);
                    propagation.activate(HttpServerSpan.Phase.REQUEST_FILTERS);
                }
            }
            return;
        }
        var ownerObservation = HttpServerObservation.from(request.getProperty(HttpServerObservation.PROPERTY));
        telemetryRequest.initialize(resourceInfo.getResourceMethod(), ownerObservation);
        boolean startSpan = tracing.shouldStartSpan(request);
        // Helpers may mutate request properties, but the original observation still owns the measurement.
        String route = startSpan || ownerObservation != null ? route(request) : null;
        if (ownerObservation != null) {
            ownerObservation.route(route);
        }
        if (!startSpan) {
            if (ownerObservation != null) {
                var context = new HttpServerSpan(ownerObservation);
                request.setProperty(HttpServerSpan.PROPERTY, context);
                context.activate(HttpServerSpan.Phase.REQUEST_FILTERS);
            }
            return;
        }
        var lease = sdk.acquire();
        if (lease == null) {
            return;
        }
        Span span = null;
        HttpServerSpan lifecycle = null;
        Throwable failure = null;
        try {
            span = tracing.start(request, route, ownerObservation == null ? null : ownerObservation.startTime());
            lifecycle = new HttpServerSpan(span, lease, ownerObservation);
            request.setProperty(HttpServerSpan.PROPERTY, lifecycle);
            HttpServerSpan completion = lifecycle;
            if (ownerObservation == null) {
                response.whenSent(() -> completion.complete(null));
            } else {
                ownerObservation.endSpan(() -> completion.complete(ownerObservation.failure()));
            }
            lifecycle.activate(HttpServerSpan.Phase.REQUEST_FILTERS);
        } catch (RuntimeException | Error e) {
            failure = e;
            if (lifecycle == null) {
                try {
                    if (span != null) {
                        span.end(e);
                    }
                } finally {
                    lease.close();
                }
            } else {
                lifecycle.complete(e);
            }
            throw e;
        } finally {
            if (lifecycle != null) {
                lifecycle.returned(failure);
            }
        }
    }

    void response(ContainerRequestContext request, ContainerResponseContext response) {
        if (request.getProperty(HttpServerSpan.PROPERTY) instanceof HttpServerSpan span) {
            try {
                if (span.tracing()) {
                    span.response(response.getStatus());
                }
            } finally {
                // Earlier request filters regain their enclosing context before their response filters run.
                span.deactivate(HttpServerSpan.Phase.RESPONSE_FILTERS);
            }
        }
    }

    void write(WriterInterceptorContext context) throws IOException {
        var observation = HttpServerObservation.from(context.getProperty(HttpServerObservation.PROPERTY));
        SpanLifecycle span = observation == null ? null : observation.methodSpan();
        var serverSpan = context.getProperty(HttpServerSpan.PROPERTY) instanceof HttpServerSpan value ? value : null;
        if (span == null && serverSpan == null) {
            context.proceed();
            return;
        }
        try (Scope _ = serverSpan == null ? span.activate() : serverSpan.activateResponse()) {
            try {
                context.proceed();
            } catch (IOException | RuntimeException | Error e) {
                // Record failure before releasing the activation, even if a send notification raced with this write.
                if (serverSpan != null) {
                    serverSpan.failed(e);
                } else {
                    span.failed(e);
                }
                throw e;
            }
        }
    }

    @Override
    public void onEvent(RequestEvent event) {
        var request = event.getContainerRequest();
        var serverSpan = request.getProperty(HttpServerSpan.PROPERTY) instanceof HttpServerSpan value ? value : null;
        if (event.getType() == RequestEvent.Type.ON_EXCEPTION) {
            var observation = HttpServerObservation.from(request.getProperty(HttpServerObservation.PROPERTY));
            var method = observation == null ? null : observation.methodSpan();
            if (method != null) {
                method.failed(event.getException());
            }
        }
        if (serverSpan == null) {
            // A tracing veto must not suppress terminal measurement cleanup when no response was sent.
            if (event.getType() == RequestEvent.Type.FINISHED && !event.isResponseWritten()) {
                var observation = HttpServerObservation.from(request.getProperty(HttpServerObservation.PROPERTY));
                if (observation != null) {
                    observation.jerseyFinished(event.getException());
                }
            }
            return;
        }
        switch (event.getType()) {
            case REQUEST_FILTERED -> serverSpan.deactivate(HttpServerSpan.Phase.REQUEST_FILTERS);
            case RESOURCE_METHOD_START -> serverSpan.activate(HttpServerSpan.Phase.METHOD);
            case RESOURCE_METHOD_FINISHED -> serverSpan.deactivate(HttpServerSpan.Phase.METHOD);
            case RESP_FILTERS_START -> serverSpan.activate(HttpServerSpan.Phase.RESPONSE_FILTERS);
            case RESP_FILTERS_FINISHED -> serverSpan.deactivate(HttpServerSpan.Phase.RESPONSE_FILTERS);
            case EXCEPTION_MAPPER_FOUND -> serverSpan.activate(HttpServerSpan.Phase.MAPPING);
            case EXCEPTION_MAPPING_FINISHED -> serverSpan.deactivate(HttpServerSpan.Phase.MAPPING);
            case ON_EXCEPTION -> serverSpan.deactivate(HttpServerSpan.Phase.MAPPING);
            case FINISHED -> serverSpan.finished(event.isResponseWritten(), event.getException());
            default -> { }
        }
    }

    private static String route(ContainerRequestContext requestContext) {
        ExtendedUriInfo extendedUriInfo = (ExtendedUriInfo) requestContext.getUriInfo();

        // Derive the original path (including path parameters) of the matched resource from the bottom up.
        Deque<String> derivedPath = new LinkedList<>();

        Resource resource = extendedUriInfo.getMatchedModelResource();
        while (resource != null) {
            String resourcePath = resource.getPath();
            if (resourcePath != null && !resourcePath.equals("/") && !resourcePath.isBlank()) {
                derivedPath.push(resourcePath);
                if (!resourcePath.startsWith("/")) {
                    derivedPath.push("/");
                }
            }
            resource = resource.getParent();
        }

        String mount = requestContext.getUriInfo().getBaseUri().getRawPath();
        if (mount != null && !mount.equals("/") && !mount.isEmpty()) {
            derivedPath.push(mount.endsWith("/") ? mount.substring(0, mount.length() - 1) : mount);
        }
        return String.join("", derivedPath);
    }

    private HttpServerObservation observation(String method, String scheme, ServerResponse response,
                                              ServerRequest nativeRequest) {
        var lease = sdk.acquire();
        if (lease == null) {
            return null;
        }
        HttpServerObservation observation = null;
        try {
            observation = new HttpServerObservation(lease,
                    metrics.measurement(HttpSemantics.method(method, knownMethods), scheme), nativeRequest != null);
            var observed = observation;
            observation.observeResponse(response, () -> {
                if (observed.route() == null && nativeRequest != null) {
                    nativeRequest.matchingPattern().filter(pattern -> !pattern.isBlank()).ifPresent(observed::route);
                }
            });
            return observation;
        } catch (RuntimeException | Error e) {
            try {
                if (observation != null) {
                    observation.complete(e);
                }
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != e) {
                    e.addSuppressed(cleanup);
                }
            } finally {
                lease.close();
            }
            throw e;
        }
    }
}
