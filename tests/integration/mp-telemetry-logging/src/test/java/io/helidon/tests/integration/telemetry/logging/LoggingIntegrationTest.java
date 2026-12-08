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
package io.helidon.tests.integration.telemetry.logging;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.helidon.common.testing.junit5.MatcherWithRetry;
import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.AddBean;
import io.helidon.telemetry.logging.LogBridgeContext;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.logs.ConfigurableLogRecordExporterProvider;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.semconv.ServiceAttributes;
import jakarta.inject.Inject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.client.WebTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

@HelidonTest
@AddBean(LoggingIntegrationTest.Resource.class)
@AddConfig(key = "otel.sdk.disabled", value = "false")
@AddConfig(key = "otel.traces.exporter", value = "console")
@AddConfig(key = "otel.metrics.exporter", value = "console")
@AddConfig(key = "otel.logs.exporter", value = "adapter-integration,console")
@AddConfig(key = "otel.service.name", value = "bridge-integration")
@AddConfig(key = "otel.blrp.schedule.delay", value = "10")
public class LoggingIntegrationTest {
    private static final List<LogRecordData> RECORDS = new CopyOnWriteArrayList<>();
    private static final CountDownLatch EXPORT_LOGGED = new CountDownLatch(1);

    private Scope origin;

    @Inject
    OpenTelemetry telemetry;
    @Inject
    WebTarget target;

    @BeforeEach
    void applicationOrigin() {
        origin = LogBridgeContext.withOrigin(Context.current(), LogBridgeContext.Origin.APPLICATION).makeCurrent();
    }

    @AfterEach
    void restoreOrigin() {
        origin.close();
    }

    @Test
    void cdiSelectedSdkCapturesCorrelatedSystemLogsOnce() throws InterruptedException {
        assertThat("The real framework diagnostic is enabled",
                   System.getLogger("io.helidon.microprofile.security.SecurityFilter").isLoggable(System.Logger.Level.TRACE),
                   is(true));
        RECORDS.clear();
        for (var excluded : List.of(LogBridgeContext.Origin.RUNTIME, LogBridgeContext.Origin.UNKNOWN)) {
            try (var _ = LogBridgeContext.withOrigin(Context.current(), excluded).makeCurrent()) {
                System.getLogger("adapter-integration").log(System.Logger.Level.ERROR, "excluded-origin-" + excluded);
            }
        }
        telemetry.getLogsBridge().get("selected-sdk").logRecordBuilder().setBody("selected-sdk-probe").emit();
        var parent = SpanContext.create("11111111111111111111111111111111", "2222222222222222",
                                        TraceFlags.getSampled(), TraceState.getDefault());
        try (var _ = Span.wrap(parent).makeCurrent()) {
            System.getLogger("adapter-integration").log(System.Logger.Level.ERROR, "integration-record");
            System.getLogger("adapter-integration").log(System.Logger.Level.ERROR, "integration-exception",
                                                       new IllegalStateException("synthetic"));
        }
        var records = MatcherWithRetry.assertThatWithRetry("Two records from the selected logging adapter", () -> RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().startsWith("integration-")).toList(),
                hasSize(2), 50, 100);
        var selectedResource = RECORDS.stream().filter(log -> log.getBodyValue().asString().equals("selected-sdk-probe"))
                .findFirst().orElseThrow().getResource();
        for (var record : records) {
            assertThat(record.getResource(), is(selectedResource));
            assertThat(record.getSpanContext(), is(parent));
            assertThat(record.getSeverity(), is(Severity.ERROR));
            assertThat(record.getResource().getAttribute(ServiceAttributes.SERVICE_NAME), is("bridge-integration"));
        }
        var exception = records.stream().filter(log -> log.getBodyValue().asString().equals("integration-exception"))
                .findFirst().orElseThrow();
        assertThat(exception.getAttributes().get(AttributeKey.stringKey("exception.type")), is(IllegalStateException.class.getName()));

        try (var response = target.path("logging-origin").request().get()) {
            assertThat(response.readEntity(String.class), is("ok"));
        }
        assertThat("Exporter logged while exporting the application record", EXPORT_LOGGED.await(5, TimeUnit.SECONDS), is(true));
        // A later exported record is a queue barrier: any recursively captured exporter log would precede it.
        System.getLogger("adapter-integration").log(System.Logger.Level.ERROR, "export-barrier");
        MatcherWithRetry.assertThatWithRetry("Logging resumes after export suppression", () -> RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().equals("export-barrier")).count(), is(1L), 50, 100);
        assertThat("REST processing establishes application origin automatically", RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().equals("rest-application-record")).count(), is(1L));
        assertThat("Application records remain once-only after the export barrier", RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().startsWith("integration-")).count(), is(2L));
        assertThat("Runtime and unknown records stay out of the application SDK", RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().startsWith("excluded-origin-")).count(), is(0L));
        assertThat("The real security filter diagnostic stays out of application telemetry", RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().startsWith("Filter after authentication.")).count(), is(0L));
        assertThat("Exporter diagnostics must not feed back into capture", RECORDS.stream()
                .filter(log -> log.getBodyValue().asString().equals("exporter-diagnostic")).count(), is(0L));
    }

    @ApplicationScoped
    @Path("logging-origin")
    public static class Resource {
        @GET
        public String get() {
            System.getLogger("adapter-integration").log(System.Logger.Level.ERROR, "rest-application-record");
            return "ok";
        }
    }

    public static class ExporterProvider implements ConfigurableLogRecordExporterProvider {
        @Override
        public String getName() {
            return "adapter-integration";
        }

        @Override
        public LogRecordExporter createExporter(ConfigProperties config) {
            return new LogRecordExporter() {
                @Override
                public CompletableResultCode export(Collection<LogRecordData> records) {
                    RECORDS.addAll(records);
                    if (records.stream().anyMatch(log -> log.getBodyValue().asString().equals("integration-record"))) {
                        // Application origin must not bypass the independent exporter-recursion guard.
                        try (var _ = LogBridgeContext.withOrigin(Context.current(), LogBridgeContext.Origin.APPLICATION).makeCurrent()) {
                            System.getLogger("adapter-integration").log(System.Logger.Level.ERROR, "exporter-diagnostic");
                        }
                        EXPORT_LOGGED.countDown();
                    }
                    return CompletableResultCode.ofSuccess();
                }

                @Override
                public CompletableResultCode flush() {
                    return CompletableResultCode.ofSuccess();
                }

                @Override
                public CompletableResultCode shutdown() {
                    return CompletableResultCode.ofSuccess();
                }
            };
        }
    }
}
