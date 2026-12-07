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
package io.helidon.microprofile.telemetry;

import io.helidon.common.Api;
import io.helidon.tracing.Tracer;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.core.FeatureContext;
import org.glassfish.jersey.internal.spi.AutoDiscoverable;

/**
 * Registers telemetry filters with Jersey.
 * <p>
 * Server adapters are registered for server runtimes. The client filter is registered only when an active CDI container can
 * provide a Helidon {@link Tracer}; otherwise, a standalone Jersey client continues without MP telemetry.
 */
public class TelemetryAutoDiscoverable implements AutoDiscoverable {
    private static final System.Logger LOGGER = System.getLogger(TelemetryAutoDiscoverable.class.getName());

    /**
     * Required public constructor for {@link java.util.ServiceLoader}.
     */
    @Api.Internal
    public TelemetryAutoDiscoverable() {
    }

    /**
     * Used to register the telemetry filters.
     *
     * @param ctx feature context used to register the filters
     */
    @Override
    public void configure(FeatureContext ctx) {
        if (ctx.getConfiguration().getRuntimeType() == RuntimeType.SERVER) {
            ctx.register(HttpServerTelemetryPreMatchingFilter.class);
            ctx.register(HttpServerTelemetryWriter.class);
            ctx.register(HttpServerTelemetryFilter.class);
        }

        try {
            Instance<Tracer> tracers = CDI.current().select(Tracer.class);
            if (tracers.isUnsatisfied()) {
                LOGGER.log(System.Logger.Level.TRACE,
                           "Skipping Jersey client telemetry because CDI cannot resolve a Helidon tracer");
                return;
            }

            ctx.register(HttpClientTelemetryFilter.class);
            ctx.register(HttpClientTelemetryWriter.class);
        } catch (IllegalStateException _) {
            LOGGER.log(System.Logger.Level.TRACE,
                       "Skipping Jersey client telemetry because no active CDI container is available");
        }
    }
}
