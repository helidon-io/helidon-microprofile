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

import io.helidon.microprofile.testing.AddBean;
import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.semconv.HttpAttributes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@HelidonTest
@AddBean(TestSpanExporter.class)
@AddBean(HttpRouteMountTest.App.class)
@AddBean(HttpRouteMountTest.Resource.class)
@AddConfig(key = "otel.sdk.disabled", value = "false")
@AddConfig(key = "otel.traces.exporter", value = "in-memory")
@AddConfig(key = "io.helidon.microprofile.telemetry.HttpRouteMountTest$App.routing-path.path", value = "/mounted")
class HttpRouteMountTest {
    @Inject
    WebTarget target;
    @Inject
    TestSpanExporter exporter;

    @Test
    void routeUsesTheConfiguredMountInsteadOfTheAnnotation() {
        exporter.clear();
        try (var response = target.path("mounted/route").request().get()) {
            assertThat(response.getStatus(), is(200));
            response.readEntity(String.class);
        }
        var server = exporter.spanData(2).stream().filter(span -> span.getKind() == SpanKind.SERVER).findFirst().orElseThrow();
        assertThat(server.getAttributes().get(HttpAttributes.HTTP_ROUTE), is("/mounted/route"));
        assertThat(server.getName(), is("GET /mounted/route"));
    }

    @ApplicationScoped
    @ApplicationPath("/declared")
    public static class App extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Resource.class);
        }
    }

    @ApplicationScoped
    @Path("route")
    public static class Resource {
        @GET
        public String get() {
            return "ok";
        }
    }
}
