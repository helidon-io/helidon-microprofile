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
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import io.helidon.common.context.Context;
import io.helidon.common.uri.UriInfo;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.microprofile.telemetry.spi.HelidonTelemetryContainerFilterHelper;
import io.helidon.tracing.providers.opentelemetry.HelidonOpenTelemetry;
import io.helidon.webserver.http.RoutingRequest;
import io.helidon.webserver.http.RoutingResponse;
import io.helidon.webserver.http.ServerResponse;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.semconv.ErrorAttributes;
import io.opentelemetry.semconv.HttpAttributes;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ContainerResponse;
import org.glassfish.jersey.server.spi.ContainerResponseWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HttpServerMetricsTest {
    private TelemetrySdk sdk;
    private OpenTelemetrySdk tracingSdk;
    private final TestSpanExporter spans = new TestSpanExporter();

    @BeforeEach
    void initialize() {
        SdkTestExporters.METRICS.clear();
        sdk = TelemetryTestSupport.owner(Map.of("otel.metrics.exporter", "sdk-test"));
        sdk.initialize();
        tracingSdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spans)).build()).build();
    }

    @AfterEach
    void close() {
        sdk.close();
        tracingSdk.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void lateBufferedCommitFailureCompletesAfterJerseyReportsWritten() {
        var context = Context.create();
        var request = (RoutingRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {RoutingRequest.class}, (_, method, _) -> switch (method.getName()) {
                    case "context" -> context;
                    case "prologue" -> HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/buffered", false);
                    case "requestedUri" -> UriInfo.builder().build();
                    case "matchingPattern" -> Optional.empty();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var response = (RoutingResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {RoutingResponse.class}, (proxy, method, _) -> switch (method.getName()) {
                    case "whenSent" -> proxy; // No callback: the first transport write will fail.
                    case "bytesWritten" -> 0L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var tracer = HelidonOpenTelemetry.create(tracingSdk, tracingSdk.getTracer("late-commit"), Map.of());
        Instance<HelidonTelemetryContainerFilterHelper> helpers = (Instance<HelidonTelemetryContainerFilterHelper>)
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Instance.class}, (_, _, _) -> Stream.empty());
        var telemetry = new HttpServerTelemetry(sdk, new HttpServerMetrics(sdk),
                new HttpServerTracing(tracer, helpers, sdk), new TelemetryRequest());
        var filter = new HttpServerTelemetryFeature(telemetry);
        var observed = new AtomicReference<HttpServerObservation>();
        var failure = new UncheckedIOException(new IOException("Synthetic late transport failure"));
        try {
            assertThat(assertThrows(UncheckedIOException.class, () -> filter.filter(() -> {
                var observation = context.get(HttpServerExchange.class).orElseThrow().observation();
                observed.set(observation);
                var lifecycle = new HttpServerSpan(tracer.spanBuilder("buffered").start(), sdk.acquire(), observation);
                observation.endSpan(() -> lifecycle.complete(observation.failure()));
                lifecycle.returned(null);
                lifecycle.finished(true, null); // Jersey finished, before native commit attempts I/O.
                assertThat(observation.endTime(), nullValue());
                throw failure;
            }, request, response)), sameInstance(failure));
            assertThat("Native failure supplies the missing terminal notification", observed.get().endTime(), notNullValue());
            assertThat(spans.spanData(1).getFirst().getAttributes().get(ErrorAttributes.ERROR_TYPE),
                       is(UncheckedIOException.class.getName()));
            assertThat(observed.get().status(), is(0));
            // Both the observation and the server span must release their SDK leases.
            sdk.close();
            sdk.close();
        } finally {
            if (observed.get() != null) {
                observed.get().complete(failure);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"commit", "failure", "before-headers", "header-write", "prepared-only", "failed-first-write"})
    @SuppressWarnings("unchecked")
    void transportFailureReportsOnlyASentStatusAndIsMeasuredOnce(String notification) {
        var failure = new IllegalStateException("Synthetic transport failure with private details");
        var observation = new HttpServerObservation(sdk.acquire(),
                new HttpServerMetrics(sdk).measurement("GET", "http"));
        var sentBytes = new AtomicLong();
        ServerResponse response = (ServerResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ServerResponse.class}, (proxy, method, _) -> switch (method.getName()) {
                    case "whenSent" -> proxy;
                    case "status" -> Status.OK_200;
                    case "isSent" -> notification.equals("failed-first-write");
                    case "bytesWritten" -> sentBytes.get();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        observation.observeResponse(response);
        var tracer = HelidonOpenTelemetry.create(tracingSdk, tracingSdk.getTracer("response-status-test"), Map.of());
        var span = tracer.spanBuilder("server").start();
        var lifecycle = new HttpServerSpan(span, sdk.acquire(), observation);
        lifecycle.returned(null);
        observation.endSpan(() -> lifecycle.complete(observation.failure()));
        Instance<HelidonTelemetryContainerFilterHelper> helpers =
                (Instance<HelidonTelemetryContainerFilterHelper>) Proxy.newProxyInstance(
                        getClass().getClassLoader(), new Class<?>[] {Instance.class}, (_, method, _) -> Stream.empty());
        var telemetry = new HttpServerTelemetry(sdk, new HttpServerMetrics(sdk),
                new HttpServerTracing(tracer, helpers, sdk), new TelemetryRequest());
        var selected = okResponse();
        selected.getRequestContext().setProperty(HttpServerSpan.PROPERTY, lifecycle);
        telemetry.response(selected.getRequestContext(), selected);
        var delegate = (ContainerResponseWriter) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ContainerResponseWriter.class}, (_, method, _) -> {
                    if (method.getName().equals("writeResponseStatusAndHeaders")) {
                        if (notification.equals("header-write")) {
                            throw failure;
                        }
                        return OutputStream.nullOutputStream();
                    }
                    if (method.getName().equals("commit")) {
                        throw failure;
                    }
                    if (method.getName().equals("failure")) {
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        var writer = new TelemetryResponseWriter(delegate, observation);
        try {
            if (notification.equals("header-write")) {
                assertThat(assertThrows(IllegalStateException.class,
                        () -> writer.writeResponseStatusAndHeaders(0, okResponse())),
                           sameInstance(failure));
                writer.failure(failure);
            } else {
                if (!notification.equals("before-headers")) {
                    writer.writeResponseStatusAndHeaders(0, okResponse());
                }
                if (notification.equals("commit") || notification.equals("failure")) {
                    sentBytes.set(128);
                }
                if (notification.equals("commit")) {
                    assertThat(assertThrows(IllegalStateException.class, writer::commit), sameInstance(failure));
                } else {
                    writer.failure(failure);
                }
            }
        } finally {
            observation.complete(null);
        }
        ((OpenTelemetrySdk) sdk.telemetry()).getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS);
        var duration = SdkTestExporters.METRICS.stream()
                .filter(metric -> metric.getName().equals("http.server.request.duration"))
                .reduce((_, latest) -> latest).orElseThrow();
        var points = duration.getHistogramData().getPoints();
        assertThat(points.size(), is(1));
        var point = points.iterator().next();
        assertThat(point.getCount(), is(1L));
        if (notification.equals("before-headers") || notification.equals("header-write")
                || notification.equals("prepared-only") || notification.equals("failed-first-write")) {
            assertThat("An unsent response status is absent", point.getAttributes().get(HttpAttributes.HTTP_RESPONSE_STATUS_CODE),
                       nullValue());
        } else {
            assertThat(point.getAttributes().get(HttpAttributes.HTTP_RESPONSE_STATUS_CODE), is(200L));
        }
        assertThat("The server span and metric report the same observed response status",
                   spans.spanData(1).getFirst().getAttributes().get(HttpAttributes.HTTP_RESPONSE_STATUS_CODE),
                   is(point.getAttributes().get(HttpAttributes.HTTP_RESPONSE_STATUS_CODE)));
        assertThat(point.getAttributes().get(ErrorAttributes.ERROR_TYPE), is(IllegalStateException.class.getName()));
        assertThat("Transport failures classify the server span even after successful headers",
                   spans.spanData(1).getFirst().getAttributes().get(ErrorAttributes.ERROR_TYPE),
                   is(IllegalStateException.class.getName()));
    }

    private ContainerResponse okResponse() {
        var request = new ContainerRequest(URI.create("http://example.test/"), URI.create("http://example.test/route"),
                                           "GET", null, new MapPropertiesDelegate());
        return new ContainerResponse(request, Response.ok().build());
    }
}
