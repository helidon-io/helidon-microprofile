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

package io.helidon.tests.integration.oidc;

import java.net.URI;

import io.helidon.microprofile.testing.AddConfig;
import io.helidon.microprofile.testing.Socket;

import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Form;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.uri.UriComponent;
import org.junit.jupiter.api.Test;

import static io.helidon.tests.integration.oidc.TestResource.EXPECTED_POST_LOGOUT_TEST_MESSAGE;
import static io.helidon.tests.integration.oidc.TestResource.EXPECTED_TEST_MESSAGE;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;

@AddConfig(key = "security.providers.1.oidc.fallback-to-default-tenant-enabled", value = "true")
class CookieBasedLoginIT extends CommonLoginBase {

    @Test
    @AddConfig(key = "server.sockets.0.name", value = "public")
    @AddConfig(key = "server.sockets.0.port", value = "0")
    @AddConfig(key = "security.oidc.routing", value = "public")
    @AddConfig(key = "security.providers.1.oidc.redirect-attempt-counter-strategy", value = "COOKIE")
    void returnsToOriginalUriOnNamedListener(@Socket("public") URI listener) {
        assertLoginReturnsTo(listener, listener, listener.resolve("/oidc/redirect"));
    }

    @Test
    @AddConfig(key = "server.sockets.0.name", value = "public")
    @AddConfig(key = "server.sockets.0.port", value = "0")
    @AddConfig(key = "security.oidc.routing", value = "public")
    @AddConfig(key = "security.providers.1.oidc.frontend-uri", value = "http://localhost:7988")
    @AddConfig(key = "security.providers.1.oidc.redirect-attempt-counter-strategy", value = "COOKIE")
    void returnsToApplicationPortAfterNamedCallback(WebTarget application, @Socket("public") URI listener) {
        assertLoginReturnsTo(application.getUri(), listener, URI.create("http://localhost:7988/oidc/redirect"));
    }

    @Test
    public void testSuccessfulLogin(WebTarget webTarget) {
        String formUri;
        //greet endpoint is protected, and we need to get JWT token out of the Keycloak. We will get redirected to the Keycloak.
        try (Response response = client.target(webTarget.getUri())
                .path("/test")
                .request()
                .header("helidon-tenant", "my-super-tenant")
                .get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            //We need to get form URI out of the HTML
            formUri = getRequestUri(response.readEntity(String.class));
        }

        //Sending authentication to the Keycloak and getting redirected back to the running Helidon app.
        Entity<Form> form = Entity.form(new Form().param("username", "userthree")
                                                .param("password", "12345")
                                                .param("credentialId", ""));
        try (Response response = client.target(formUri).request().post(form)) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_TEST_MESSAGE));
        }

        //next request should have cookie set, and we do not need to authenticate again
        try (Response response = client.target(webTarget.getUri()).path("/test").request().get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_TEST_MESSAGE));
        }
    }

    @Test
    public void testFallbackToDefaultIfTenantNotFound(WebTarget webTarget) {
        String formUri;

        //greet endpoint is protected, and we need to get JWT token out of the Keycloak. We will get redirected to the Keycloak.
        try (Response response = client.target(webTarget.getUri()).path("/test")
                .request()
                .header("helidon-tenant", "nonexistent")
                .get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            //We need to get form URI out of the HTML
            formUri = getRequestUri(response.readEntity(String.class));
        }

        //This user is defined in realm Test 1 which uses tenant "localhost",
        //tenant which does not exist falls back to the default configuration.
        //Default tenant uses realm Test 2, and it only has defined userone and usertwo.
        Entity<Form> form = Entity.form(new Form().param("username", "userthree")
                                                .param("password", "12345")
                                                .param("credentialId", ""));
        try (Response response = client.target(formUri).request().post(form)) {
            //Keycloak for some reason sends 200 OK even if login failed
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            //Now we should not have our target endpoint response since authentication failed
            String content = response.readEntity(String.class);
            assertThat(content, not(EXPECTED_TEST_MESSAGE));
            //We need to update form uri, since it has changed due to unsuccessful login
            formUri = getRequestUri(content);
        }

        //Sending authentication to the Keycloak and getting redirected back to the running Helidon app.
        form = Entity.form(new Form().param("username", "userone")
                                   .param("password", "12345")
                                   .param("credentialId", ""));
        try (Response response = client.target(formUri).request().post(form)) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_TEST_MESSAGE));
        }
    }

    @Test
    public void testDefaultTenantUsage(WebTarget webTarget) {
        String formUri;

        //greet endpoint is protected, and we need to get JWT token out of the Keycloak. We will get redirected to the Keycloak.
        try (Response response = client.target(webTarget.getUri()).path("/test")
                .request()
                .get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            //We need to get form URI out of the HTML
            formUri = getRequestUri(response.readEntity(String.class));
        }

        //Sending authentication to the Keycloak and getting redirected back to the running Helidon app.
        Entity<Form> form = Entity.form(new Form().param("username", "userone")
                                                .param("password", "12345")
                                                .param("credentialId", ""));
        try (Response response = client.target(formUri).request().post(form)) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_TEST_MESSAGE));
        }
    }

    @Test
    public void testLogoutFunctionality(WebTarget webTarget) {
        String formUri;

        //greet endpoint is protected, and we need to get JWT token out of the Keycloak. We will get redirected to the Keycloak.
        try (Response response = client.target(webTarget.getUri()).path("/test")
                .request()
                .get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            //We need to get form URI out of the HTML
            formUri = getRequestUri(response.readEntity(String.class));
        }

        //Sending authentication to the Keycloak and getting redirected back to the running Helidon app.
        Entity<Form> form = Entity.form(new Form().param("username", "userone")
                                                .param("password", "12345")
                                                .param("credentialId", ""));
        try (Response response = client.target(formUri).request().post(form)) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_TEST_MESSAGE));
        }

        try (Response response = client.target(webTarget.getUri()).path("/oidc/logout")
                .request()
                .get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_POST_LOGOUT_TEST_MESSAGE));
        }

        try (Response response = client.target(webTarget.getUri()).path("/oidc/logout")
                .request()
                .get()) {
            //There should be not token present among the cookies since it was cleared by the previous call
            assertThat(response.getStatus(), is(Response.Status.FORBIDDEN.getStatusCode()));
        }
    }

    private void assertLoginReturnsTo(URI application, URI listener, URI expectedCallback) {
        URI original = application.resolve("/test?filter=a%2Fb&sort=desc");
        URI authorization;
        try (Response response = client.target(original).request()
                .property(ClientProperties.FOLLOW_REDIRECTS, false).get()) {
            assertThat(response.getStatus(), is(Response.Status.TEMPORARY_REDIRECT.getStatusCode()));
            authorization = response.getLocation();
            assertThat(UriComponent.decodeQuery(authorization, true).getFirst("redirect_uri"), is(expectedCallback.toString()));
        }

        String formUri;
        try (Response response = client.target(authorization).request().get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            formUri = getRequestUri(response.readEntity(String.class));
        }
        var credentials = new Form().param("username", "userone").param("password", "12345").param("credentialId", "");
        URI callback;
        try (Response response = client.target(formUri).request()
                .property(ClientProperties.FOLLOW_REDIRECTS, false).post(Entity.form(credentials))) {
            assertThat(response.getStatus(), is(Response.Status.FOUND.getStatusCode()));
            callback = response.getLocation();
        }
        assertThat(UriBuilder.fromUri(callback).replaceQuery(null).build(), is(expectedCallback));
        // Deliver the public callback to the named listener's ephemeral test port.
        URI transport = UriBuilder.fromUri(callback).port(listener.getPort()).build();
        URI destination;
        try (Response response = client.target(transport).request()
                .property(ClientProperties.FOLLOW_REDIRECTS, false).get()) {
            assertThat(response.getStatus(), is(Response.Status.TEMPORARY_REDIRECT.getStatusCode()));
            destination = callback.resolve(response.getHeaderString(HttpHeaders.LOCATION));
            assertThat(destination, is(original));
        }
        try (Response response = client.target(destination).request()
                .property(ClientProperties.FOLLOW_REDIRECTS, false).get()) {
            assertThat(response.getStatus(), is(Response.Status.OK.getStatusCode()));
            assertThat(response.readEntity(String.class), is(EXPECTED_TEST_MESSAGE));
        }
    }
}
