/*
 * Copyright (c) 2019, 2026 Oracle and/or its affiliates.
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

package io.helidon.microprofile.oidc;

import java.net.URI;
import java.util.List;

import io.helidon.common.context.Contexts;
import io.helidon.config.Config;
import io.helidon.config.ConfigException;
import io.helidon.microprofile.server.ServerCdiExtension;
import io.helidon.security.providers.oidc.OidcFeature;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.spi.ServerFeature;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.spi.AfterDeploymentValidation;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.Extension;

import static io.helidon.microprofile.config.core.MpConfig.toHelidonConfig;
import static jakarta.interceptor.Interceptor.Priority.LIBRARY_BEFORE;
import static org.eclipse.microprofile.config.ConfigProvider.getConfig;

/**
 * MicroProfile extension that brings support for Open ID Connect.
 */
public final class OidcCdiExtension implements Extension {

    private static final String ROUTING_KEY = "security.oidc.routing";

    private Config config;

    private void configure(@Observes @Priority(LIBRARY_BEFORE) AfterDeploymentValidation event) {
        this.config = toHelidonConfig(getConfig());
    }

    private void registerOidcSupport(@Observes @Initialized(ApplicationScoped.class) Object adv, BeanManager bm) {
        if (config.get("security.enabled")
                .asBoolean()
                .orElse(true)) {
            // only configure if security is enabled
            ServerCdiExtension server = bm.getExtension(ServerCdiExtension.class);

            String socket = config.get(ROUTING_KEY).asString().orElse(WebServer.DEFAULT_SOCKET_NAME).strip();
            if (socket.isEmpty() || WebServer.DEFAULT_SOCKET_NAME.equals(socket)) {
                server.serverRoutingBuilder().addFeature(OidcFeature.create(config));
            } else {
                server.addFeature(new NamedSocketOidcFeature(socket, config));
            }
        }
    }

    private record NamedSocketOidcFeature(String socket, Config config) implements ServerFeature {
        @Override
        public void setup(ServerFeatureContext context) {
            if (!context.socketExists(socket)) {
                throw new ConfigException(ROUTING_KEY + " refers to an unconfigured listener: " + socket);
            }
            var provider = config.get("security.providers").asNodeList().orElseGet(List::of).stream()
                    .map(node -> node.get("oidc"))
                    .filter(Config::exists)
                    .findFirst()
                    .filter(node -> node.get("enabled").asBoolean().orElse(true));
            if (provider.isEmpty()) {
                return;
            }
            OidcConfig oidc = OidcConfig.create(provider.orElseThrow());
            var routing = context.socket(socket).httpRouting();
            // The MP context feature binds the request context on the default listener by default.
            // OIDC also needs it when recording the original request URI on this listener.
            routing.addFilter((chain, req, _) -> Contexts.runInContext(req.context(), chain::proceed));
            routing.addFeature(OidcFeature.create(oidc));
            if (oidc.useCookie() && !oidc.useParam() && oidc.shouldRedirect()) {
                oidc.frontendUri().map(URI::create).ifPresent(frontend -> {
                    var redirect = new OidcReturnPort(frontend, oidc.redirectUri(), oidc.stateCookieHandler().cookieName());
                    context.socket(WebServer.DEFAULT_SOCKET_NAME).httpRouting().addFilter(redirect::remember);
                    for (String name : context.sockets()) {
                        if (!socket.equals(name)) {
                            context.socket(name).httpRouting().addFilter(redirect::remember);
                        }
                    }
                    routing.addFilter(redirect::restore);
                });
            }
        }

        @Override
        public String name() {
            return "mp-oidc";
        }

        @Override
        public String type() {
            return "mp-oidc";
        }
    }
}
