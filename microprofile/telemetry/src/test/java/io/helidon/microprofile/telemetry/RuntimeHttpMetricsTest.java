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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.helidon.common.testing.junit5.MatcherWithRetry;
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.microprofile.server.ServerCdiExtension;
import io.helidon.microprofile.testing.AddBean;
import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.AddExtension;
import io.helidon.microprofile.testing.junit5.HelidonTest;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpFeature;
import io.helidon.webserver.http.HttpRouting;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.semconv.HttpAttributes;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.spi.BeforeBeanDiscovery;
import jakarta.enterprise.inject.spi.BeforeShutdown;
import jakarta.enterprise.inject.spi.Extension;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.client.ClientBuilder;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@HelidonTest
@AddBean(RuntimeHttpMetricsTest.Resource.class)
@AddExtension(RuntimeHttpMetricsTest.Environment.class)
@AddConfig(key = "mp.health.disable-default-procedures", value = "true")
@AddConfig(key = "server.sockets.management.port", value = "0")
@AddConfig(key = "server.features.observe.sockets.0", value = "management")
class RuntimeHttpMetricsTest {
    private static final CountDownLatch HEALTH_FINISHED = new CountDownLatch(1);
    private static volatile int healthPort;
    @Inject
    TelemetrySdk sdk;

    @Test
    void runtimeDurationIncludesTheNativeHealthEndpoint() throws Exception {
        assertThat(sdk.runtimeEnabled(), is(true));
        SdkTestExporters.METRICS.clear();
        try (var client = ClientBuilder.newClient();
             var response = client.target("http://localhost:" + healthPort + "/health").request().get()) {
            assertThat(response.getStatus(), is(200));
            response.readEntity(String.class);
        }
        assertThat(HEALTH_FINISHED.await(5, TimeUnit.SECONDS), is(true));
        ((OpenTelemetrySdk) sdk.telemetry()).getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS);
        var points = SdkTestExporters.METRICS.stream().filter(metric -> metric.getName().equals("http.server.request.duration"))
                .reduce((_, latest) -> latest).stream().flatMap(metric -> metric.getHistogramData().getPoints().stream()).toList();
        assertThat("The built-in native endpoint must be measured once", points.stream().mapToLong(point -> point.getCount()).sum(),
                   is(1L));
        assertThat(points.getFirst().getAttributes().get(HttpAttributes.HTTP_RESPONSE_STATUS_CODE), is(200L));
        assertThat(points.getFirst().getAttributes().get(HttpAttributes.HTTP_ROUTE), is("/health/"));
        try (var client = ClientBuilder.newClient();
             var response = client.target("http://localhost:" + healthPort + "/native-error").request().get()) {
            assertThat(response.getStatus(), is(403));
            response.readEntity(String.class);
        }
        MatcherWithRetry.assertThatWithRetry("Native filters are measured after their error response is sent", () -> {
            ((OpenTelemetrySdk) sdk.telemetry()).getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS);
            return SdkTestExporters.METRICS.stream().filter(metric -> metric.getName().equals("http.server.request.duration"))
                    .reduce((_, latest) -> latest).stream().flatMap(metric -> metric.getHistogramData().getPoints().stream())
                    .filter(point -> Long.valueOf(403).equals(point.getAttributes().get(HttpAttributes.HTTP_RESPONSE_STATUS_CODE)))
                    .mapToLong(point -> point.getCount()).sum();
        }, is(1L), 50, 100);
    }

    public static class Environment implements Extension {
        private final Map<String, String> previous = new HashMap<>();

        void enable(@Observes BeforeBeanDiscovery event) {
            Map.of("otel.sdk.disabled", "false", "otel.metrics.exporter", "sdk-test", "otel.traces.exporter", "none",
                   "otel.logs.exporter", "none").forEach((name, value) -> previous.put(name, System.setProperty(name, value)));
        }

        void observeCompletion(@Observes @Priority(Interceptor.Priority.LIBRARY_BEFORE + 20)
                               @Initialized(ApplicationScoped.class) Object event, ServerCdiExtension server) {
            server.serverNamedRoutingBuilder("management").addFeature(new HttpFeature() {
                @Override
                public void setup(HttpRouting.Builder routing) {
                    routing.addFilter((chain, request, response) -> {
                        try {
                            if (request.prologue().uriPath().rawPath().equals("/native-error")) {
                                throw new HttpException("Synthetic native filter rejection", Status.FORBIDDEN_403);
                            }
                            chain.proceed();
                        } finally {
                            if (request.prologue().uriPath().rawPath().equals("/health")) {
                                HEALTH_FINISHED.countDown();
                            }
                        }
                    });
                }

                @Override
                public void afterStart(WebServer server) {
                    healthPort = server.port("management");
                }
            });
        }

        void restore(@Observes BeforeShutdown event) {
            previous.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
    }

    @ApplicationScoped
    @Path("runtime-metrics")
    public static class Resource {
        @GET
        public String get() {
            return "ok";
        }
    }
}
