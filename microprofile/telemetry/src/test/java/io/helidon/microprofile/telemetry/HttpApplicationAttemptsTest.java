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

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.microprofile.server.JaxRsCdiExtension;
import io.helidon.microprofile.testing.AddBean;
import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.AddExtension;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.spi.AfterDeploymentValidation;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.Extension;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@HelidonTest
@AddBean(TestSpanExporter.class)
@AddExtension(HttpApplicationAttemptsTest.Applications.class)
@AddBean(HttpApplicationAttemptsTest.FirstResource.class)
@AddBean(HttpApplicationAttemptsTest.SecondResource.class)
@AddBean(HttpApplicationAttemptsTest.Attempt.class)
@AddConfig(key = "otel.sdk.disabled", value = "false")
@AddConfig(key = "otel.traces.exporter", value = "in-memory")
@AddConfig(key = "otel.metrics.exporter", value = "sdk-test")
class HttpApplicationAttemptsTest {
    private static final AtomicInteger FIRST_ATTEMPTS = new AtomicInteger();
    @Inject
    WebTarget target;
    @Inject
    TelemetrySdk sdk;
    @Inject
    TestSpanExporter spans;

    @Test
    void aDeclinedApplicationDoesNotCreateASecondHttpMeasurement() {
        FIRST_ATTEMPTS.set(0);
        SdkTestExporters.METRICS.clear();
        spans.clear();
        try (var response = target.path("attempts/second").request().get()) {
            assertThat(response.readEntity(String.class), is("second"));
        }
        assertThat("The first application really tried and declined this request", FIRST_ATTEMPTS.get(), is(1));
        spans.spanData(2);
        ((OpenTelemetrySdk) sdk.telemetry()).getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS);
        var metric = SdkTestExporters.METRICS.stream().filter(value -> value.getName().equals("http.server.request.duration"))
                .reduce((_, latest) -> latest).orElseThrow();
        assertThat("One physical request has one duration measurement", metric.getHistogramData().getPoints().stream()
                .mapToLong(point -> point.getCount()).sum(), is(1L));
    }

    public static class Applications implements Extension {
        void configure(@Observes AfterDeploymentValidation event, BeanManager beans) {
            var applications = beans.getExtension(JaxRsCdiExtension.class);
            applications.removeApplications();
            applications.addApplication("/", new First());
            applications.addApplication("/", new Second());
        }
    }

    public static class First extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(FirstResource.class, Attempt.class);
        }
    }

    public static class Second extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(SecondResource.class);
        }
    }

    @PreMatching
    @Provider
    public static class Attempt implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            FIRST_ATTEMPTS.incrementAndGet();
        }
    }

    @Path("attempts/first")
    public static class FirstResource {
        @GET
        public String get() {
            return "first";
        }
    }

    @Path("attempts/second")
    public static class SecondResource {
        @GET
        public String get() {
            return "second";
        }
    }
}
