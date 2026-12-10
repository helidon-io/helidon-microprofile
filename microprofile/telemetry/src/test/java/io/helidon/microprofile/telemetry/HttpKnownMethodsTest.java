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


import io.helidon.microprofile.testing.AddBean;
import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import io.opentelemetry.semconv.HttpAttributes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.client.WebTarget;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@HelidonTest
@AddBean(TestSpanExporter.class)
@AddBean(HttpKnownMethodsTest.Resource.class)
@AddConfig(key = "otel.sdk.disabled", value = "false")
@AddConfig(key = "otel.traces.exporter", value = "in-memory")
@AddConfig(key = "otel.instrumentation.http.known-methods", value = "POST")
class HttpKnownMethodsTest {
    @Inject
    WebTarget target;
    @Inject
    TestSpanExporter exporter;

    @ParameterizedTest
    @ValueSource(strings = {"POST", "GET"})
    void configuredKnownMethodsReplaceTheDefaultsForBothSides(String method) {
        exporter.clear();
        try (var response = target.path("known-methods").request().method(method)) {
            assertThat(response.getStatus(), is(200));
            response.readEntity(String.class);
        }
        var spans = exporter.spanData(2);
        assertThat(spans.size(), is(2));
        for (var span : spans) {
            assertThat(span.getAttributes().get(HttpAttributes.HTTP_REQUEST_METHOD), is(method.equals("POST") ? "POST" : "_OTHER"));
        }
    }

    @ApplicationScoped
    @Path("known-methods")
    public static class Resource {
        @GET
        public String get() {
            return "get";
        }

        @POST
        public String post() {
            return "post";
        }
    }
}
