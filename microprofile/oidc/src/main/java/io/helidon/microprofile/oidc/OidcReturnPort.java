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

package io.helidon.microprofile.oidc;

import java.net.URI;
import java.util.List;

import io.helidon.common.LruCache;
import io.helidon.common.uri.UriQuery;
import io.helidon.http.HeaderNames;
import io.helidon.http.PathMatcher;
import io.helidon.http.PathMatchers;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.Status;
import io.helidon.webserver.http.FilterChain;
import io.helidon.webserver.http.RoutingRequest;
import io.helidon.webserver.http.RoutingResponse;

/**
 * Correlates a login challenge on an application listener with the named OIDC callback.
 */
final class OidcReturnPort {
    // The provider generates a fresh state for each challenge. Bound abandoned logins and consume each match once.
    private final LruCache<String, Integer> ports = LruCache.create();
    private final URI frontend;
    private final PathMatcher callbackPath;
    private final String stateCookie;
    private final String redirectUri;

    OidcReturnPort(URI frontend, String callbackPath, String cookieName) {
        this.frontend = frontend;
        this.callbackPath = PathMatchers.create(callbackPath);
        this.stateCookie = cookieName + "=";
        this.redirectUri = frontend + callbackPath;
    }

    void remember(FilterChain chain, RoutingRequest request, RoutingResponse response) {
        response.beforeSend(() -> {
            if (!oidcRedirect(response)) {
                return;
            }
            // Only a port served by this listener is eligible. The request never supplies the return authority.
            var requested = request.requestedUri();
            int port = request.localPeer().port();
            if (port <= 0 || port != requested.port() || !requested.host().equalsIgnoreCase(frontend.getHost())
                    || !requested.scheme().equalsIgnoreCase(frontend.getScheme())) {
                return;
            }
            response.headers().location()
                    .map(UriQuery::create)
                    .filter(query -> query.first("redirect_uri").filter(this::matchesCallback).isPresent())
                    .flatMap(query -> query.first("state").asOptional())
                    .ifPresent(state -> ports.put(state, port));
        });
        chain.proceed();
    }

    void restore(FilterChain chain, RoutingRequest request, RoutingResponse response) {
        if (request.query().contains("code") && callbackPath.match(request.path()).accepted()) {
            request.query().first("state").ifPresent(state -> response.beforeSend(() -> {
                if (oidcRedirect(response)) {
                    restore(state, response.headers());
                }
            }));
        }
        chain.proceed();
    }

    private boolean matchesCallback(String uri) {
        // A tenant-specific callback also carries the tenant in its query.
        return uri.equals(redirectUri) || uri.startsWith(redirectUri + "?");
    }

    private boolean oidcRedirect(RoutingResponse response) {
        return Status.TEMPORARY_REDIRECT_307.equals(response.status())
                && response.headers().all(HeaderNames.SET_COOKIE, List::of)
                        .stream()
                        .anyMatch(value -> value.startsWith(stateCookie));
    }

    private void restore(String state, ServerResponseHeaders headers) {
        // The provider has verified state and selected a local path, including the original raw query.
        var port = ports.remove(state);
        if (port.isEmpty()) {
            return;
        }
        String path = headers.first(HeaderNames.LOCATION).orElse("");
        if (path.startsWith("/") && !path.startsWith("//")) {
            String origin = frontend.getScheme() + "://" + frontend.getHost() + ":" + port.orElseThrow();
            headers.set(HeaderNames.LOCATION, origin + path);
        }
    }
}
