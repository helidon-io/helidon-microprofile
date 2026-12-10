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

import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.glassfish.jersey.server.monitoring.ApplicationEvent;
import org.glassfish.jersey.server.monitoring.ApplicationEventListener;
import org.glassfish.jersey.server.monitoring.RequestEvent;
import org.glassfish.jersey.server.monitoring.RequestEventListener;

/**
 * Adapts pre-matching requests and Jersey monitoring to shared server telemetry coordination.
 * Measurement begins before authentication so rejected and unmatched requests are included.
 */
@Provider
@PreMatching
@Priority(Interceptor.Priority.PLATFORM_BEFORE)
@ConstrainedTo(RuntimeType.SERVER)
class HttpServerTelemetryPreMatchingFilter implements ContainerRequestFilter, ApplicationEventListener {
    private final HttpServerTelemetry telemetry;

    @Context
    private ServerResponse response;
    @Context
    private ServerRequest nativeRequest;

    @Inject
    HttpServerTelemetryPreMatchingFilter(HttpServerTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    public void onEvent(ApplicationEvent event) {
    }

    @Override
    public RequestEventListener onRequest(RequestEvent event) {
        return telemetry.listener(event.getContainerRequest());
    }

    @Override
    public void filter(ContainerRequestContext request) {
        telemetry.beforeMatching(request, response, nativeRequest.context().get(HttpServerExchange.class).orElse(null));
    }
}
