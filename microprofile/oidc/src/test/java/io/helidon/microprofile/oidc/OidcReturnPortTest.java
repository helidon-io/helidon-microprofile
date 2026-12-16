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

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.Socket;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ServerTest
class OidcReturnPortTest {
    private static final URI FRONTEND = URI.create("http://localhost:7988/");
    private static final OidcReturnPort RETURN_PORT = new OidcReturnPort(FRONTEND, "callback", "AUTH_STATE");

    @SetUpRoute
    static void application(HttpRouting.Builder routing) {
        routing.addFilter(RETURN_PORT::remember)
                .get("/login", (req, res) -> {
                    String callback = req.query().get("callback");
                    String state = req.query().get("state");
                    res.status(Status.TEMPORARY_REDIRECT_307)
                            .header(HeaderNames.SET_COOKIE, "AUTH_STATE=example; HttpOnly")
                            .header(HeaderNames.LOCATION, "https://id.example/authorize?redirect_uri="
                                    + FRONTEND.resolve(callback) + "&state=" + state)
                            .send();
                });
    }

    @SetUpRoute("public")
    static void callback(ListenerConfig.Builder listener, HttpRouting.Builder routing) {
        listener.host("localhost");
        routing.addFilter(RETURN_PORT::restore)
                .get("callback", (_, res) -> res.status(Status.TEMPORARY_REDIRECT_307)
                        .header(HeaderNames.SET_COOKIE, "AUTH_STATE=; Max-Age=0")
                        .header(HeaderNames.LOCATION, "/greet?filter=a%2Fb")
                        .send());
    }

    @Test
    void matchesOnlyTheInitiatingLoginOnce(Http1Client application, @Socket("public") Http1Client callback, WebServer server) {
        login(application, "/callback", "login");
        assertThat(location(callback, "other"), is("/greet?filter=a%2Fb"));
        assertThat(location(callback, "login"),
                   is("http://localhost:" + server.port() + "/greet?filter=a%2Fb"));
        assertThat(location(callback, "login"), is("/greet?filter=a%2Fb"));
    }

    @Test
    void ignoresAnotherCallback(Http1Client application, @Socket("public") Http1Client callback) {
        login(application, "/other", "different");
        assertThat(location(callback, "different"), is("/greet?filter=a%2Fb"));
    }

    @Test
    void ignoresPortFromHostHeader(Http1Client application, @Socket("public") Http1Client callback) {
        try (var response = application.get("/login")
                .header(HeaderNames.HOST, "localhost:1")
                .queryParam("callback", "/callback")
                .queryParam("state", "changedPort")
                .followRedirects(false)
                .request()) {
            assertThat(response.status(), is(Status.TEMPORARY_REDIRECT_307));
        }
        assertThat(location(callback, "changedPort"), is("/greet?filter=a%2Fb"));
    }

    private static void login(Http1Client client, String callback, String state) {
        try (var response = client.get("/login")
                .queryParam("callback", callback)
                .queryParam("state", state)
                .followRedirects(false)
                .request()) {
            assertThat(response.status(), is(Status.TEMPORARY_REDIRECT_307));
        }
    }

    private static String location(Http1Client client, String state) {
        try (var response = client.get("/callback")
                .queryParam("code", "ok")
                .queryParam("state", state)
                .followRedirects(false)
                .request()) {
            assertThat(response.status(), is(Status.TEMPORARY_REDIRECT_307));
            return response.headers().first(HeaderNames.LOCATION).orElseThrow();
        }
    }
}
