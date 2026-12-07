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
import java.util.List;

import io.helidon.microprofile.testing.AddBean;
import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import jakarta.inject.Inject;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

@HelidonTest
@AddBean(TestSpanExporter.class)
@AddConfig(key = "otel.sdk.disabled", value = "false")
@AddConfig(key = "otel.traces.exporter", value = "in-memory")
class TestSpanSelectivity {

    @Inject
    private WebTarget webTarget;

    @Inject
    private TestSpanExporter testSpanExporter;

    static void assertPersonalizedSpans(List<SpanData> spans) {
        assertThat("Personalized greeting span data", spans, hasSize(1));
        assertThat(spans.getFirst().getKind(), is(SpanKind.CLIENT));
        assertThat(spans.getFirst().getName(), is("GET"));
    }

    @Test
    void checkSpansForDefaultGreeting() throws InterruptedException {
        var spans = request("/greet", "Hello World!");
        assertThat("Default greeting span data", spans, hasSize(2));
        var client = spans.stream().filter(span -> span.getKind() == SpanKind.CLIENT).toList();
        var server = spans.stream().filter(span -> span.getKind() == SpanKind.SERVER).toList();
        assertThat(client, hasSize(1));
        assertThat(server, hasSize(1));
        assertThat(client.getFirst().getName(), is("GET"));
        assertThat(server.getFirst().getName(), is("GET /greet"));
        assertThat(server.getFirst().getParentSpanId(), is(client.getFirst().getSpanId()));
    }

    @Test
    void checkSpansForPersonalizedGreeting() throws InterruptedException {
        assertPersonalizedSpans(request("/greet/Joe", "Hello Joe!"));
    }

    private List<SpanData> request(String path, String greeting) throws InterruptedException {
        var observation = testSpanExporter.observe();
        try (var _ = observation.context().makeCurrent();
             Response response = webTarget.path(path).request(MediaType.TEXT_PLAIN).get()) {
            assertThat("Request status", response.getStatus(), is(200));
            assertThat(response.readEntity(String.class), is(greeting));
        }
        // For these synchronous resources, client/server span creation precedes response output.
        // Consuming the response closes that start boundary, but its span-end callbacks can still be running.
        var spans = observation.await(Duration.ofSeconds(10));
        for (var span : spans) {
            assertThat(span.getTraceId(), is(observation.traceId()));
            assertThat(span.getParentSpanId(), not("0000000000000000"));
        }
        return spans;
    }
}
