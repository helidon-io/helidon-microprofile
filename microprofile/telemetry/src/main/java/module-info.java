/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

import io.helidon.common.features.api.Features;
import io.helidon.common.features.api.HelidonFlavor;

/**
 * MicroProfile Telemetry support for Helidon.
 */
@Features.Preview
@Features.Name("Telemetry")
@Features.Description("MP Telemetry support")
@Features.Flavor(HelidonFlavor.MP)
@Features.Path("Telemetry")
@SuppressWarnings({ "requires-automatic", "requires-transitive-automatic" })
module io.helidon.microprofile.telemetry {

    requires io.helidon.common.context;
    requires io.helidon.common;
    requires io.helidon.telemetry.logging;
    requires io.helidon.telemetry.logging.sdk;
    requires io.helidon.microprofile.config.core;
    requires io.helidon.config;
    requires io.helidon.microprofile.server;
    requires io.helidon.service.registry;
    requires io.helidon.tracing;
    requires io.helidon.tracing.providers.opentelemetry;
    requires io.opentelemetry.api;
    requires io.opentelemetry.common;
    requires io.opentelemetry.instrumentation.resources;
    requires io.opentelemetry.context;
    requires io.opentelemetry.sdk.autoconfigure.spi;
    requires io.opentelemetry.sdk.autoconfigure;
    requires io.opentelemetry.sdk.common;
    requires io.opentelemetry.sdk.trace;
    requires io.opentelemetry.sdk;
    requires io.opentelemetry.sdk.metrics;
    requires io.opentelemetry.sdk.logs;
    requires io.opentelemetry.instrumentation.runtime_telemetry;
    requires org.glassfish.jersey.core.server;
    requires org.glassfish.jersey.core.client;
    requires jakarta.annotation;
    requires jakarta.inject;
    requires org.eclipse.microprofile.config;
    requires io.opentelemetry.instrumentation_annotations;
    requires io.opentelemetry.semconv;

    requires static io.helidon.common.features.api;

    requires transitive jakarta.cdi;
    requires transitive jakarta.ws.rs;
    requires transitive org.glassfish.jersey.core.common;

    exports io.helidon.microprofile.telemetry;
    exports io.helidon.microprofile.telemetry.spi;

    uses io.helidon.microprofile.telemetry.spi.HelidonTelemetryClientFilterHelper;
    uses io.helidon.microprofile.telemetry.spi.HelidonTelemetryContainerFilterHelper;

    provides jakarta.enterprise.inject.spi.Extension
            with io.helidon.microprofile.telemetry.TelemetryCdiExtension;

    provides org.glassfish.jersey.internal.spi.AutoDiscoverable
            with io.helidon.microprofile.telemetry.TelemetryAutoDiscoverable;

}
