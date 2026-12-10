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

import io.helidon.common.Weighted;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.Filter;
import io.helidon.webserver.http.FilterChain;
import io.helidon.webserver.http.HttpFeature;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http.RoutingRequest;
import io.helidon.webserver.http.RoutingResponse;
import io.helidon.webserver.spi.ServerFeature;

/**
 * Installs physical-request observation on every HTTP listener, including native management endpoints.
 * Jersey supplies application and resource metadata; this outer filter owns terminal completion even
 * when a buffered transport commit fails after Jersey has finished.
 */
final class HttpServerTelemetryFeature implements ServerFeature, HttpFeature, Filter, Weighted {
    private final HttpServerTelemetry telemetry;

    HttpServerTelemetryFeature(HttpServerTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    public String name() {
        return "mp-telemetry";
    }

    @Override
    public String type() {
        return "mp-telemetry";
    }

    @Override
    public void setup(ServerFeatureContext context) {
        context.socket(WebServer.DEFAULT_SOCKET_NAME).httpRouting().addFeature(this);
        context.sockets().forEach(name -> context.socket(name).httpRouting().addFeature(this));
    }

    @Override
    public double weight() {
        // After request context setup, before routing and ordinary application filters.
        return 900;
    }

    @Override
    public void setup(HttpRouting.Builder routing) {
        routing.addFilter(this);
    }

    @Override
    public void filter(FilterChain chain, RoutingRequest request, RoutingResponse response) {
        var exchange = telemetry.exchange(request, response);
        Throwable failure = null;
        try {
            request.context().register(exchange);
            chain.proceed();
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                exchange.complete(failure);
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) {
                    throw cleanup;
                }
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
    }
}
