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

package io.helidon.microprofile.health;

import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.microprofile.testing.AddBean;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import jakarta.inject.Inject;
import jakarta.json.JsonObject;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Liveness;
import org.eclipse.microprofile.health.Readiness;
import org.eclipse.microprofile.health.Startup;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@HelidonTest
@AddBean(HealthCheckFailureIT.DiscoveryFailure.class)
@AddBean(HealthCheckFailureIT.ExecutionFailure.class)
@AddBean(HealthCheckFailureIT.AssertionFailure.class)
class HealthCheckFailureIT {
    private static final String NAMED_CHECK = "NamedCheck";

    @Inject
    private WebTarget webTarget;

    @Inject
    @Startup
    private DiscoveryFailure discoveryFailure;

    @Test
    void reportsDownWithRuntimeClassNameAfterDiscoveryFailure() {
        String className = discoveryFailure.getClass().getName();
        assertCheck(getHealth("health/started", 503, "DOWN"), className, "DOWN");
        assertCheck(getHealth("health/started", 200, "UP"), className, "UP");
    }

    @Test
    void reportsDownWhenPreviouslyNamedCheckThrows() {
        JsonObject failed = getHealth("health/ready", 503, "DOWN");
        assertThat(failed.getJsonArray("checks").getValuesAs(JsonObject.class).stream()
                           .map(check -> check.getString("status"))
                           .toList(),
                   hasItem("DOWN"));
        assertCheck(getHealth("health/ready", 200, "UP"), NAMED_CHECK, "UP");
    }

    @Test
    void reportsDownWhenCheckThrowsAssertionError() {
        String path = "health/live/AssertionCheck";
        getHealth(path, 503, "DOWN");
        getHealth(path, 200, "UP");
    }

    private static void assertCheck(JsonObject json, String name, String status) {
        assertThat(json.getJsonArray("checks").getValuesAs(JsonObject.class).stream()
                           .filter(check -> name.equals(check.getString("name")))
                           .map(check -> check.getString("status"))
                           .toList(),
                   hasItem(status));
    }

    private JsonObject getHealth(String path, int httpStatus, String status) {
        try (Response response = webTarget.path(path).request(MediaType.APPLICATION_JSON).get()) {
            assertThat(response.getStatus(), is(httpStatus));
            JsonObject json = response.readEntity(JsonObject.class);
            assertThat(json.getString("status"), is(status));
            return json;
        }
    }

    @Startup
    public static class DiscoveryFailure implements HealthCheck {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public HealthCheckResponse call() {
            // Fail name discovery and the first probe, then recover.
            if (calls.incrementAndGet() <= 2) {
                throw new IllegalStateException("Check not ready");
            }
            return HealthCheckResponse.up("StartupCheck");
        }
    }

    @Readiness
    public static class ExecutionFailure implements HealthCheck {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public HealthCheckResponse call() {
            // Succeed at name discovery, fail the first probe, then recover.
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("Check execution failed");
            }
            return HealthCheckResponse.up(NAMED_CHECK);
        }
    }

    @Liveness
    public static class AssertionFailure implements HealthCheck {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public HealthCheckResponse call() {
            // Succeed at name discovery, fail the first probe, then recover.
            if (calls.incrementAndGet() == 2) {
                throw new AssertionError("Check assertion failed");
            }
            return HealthCheckResponse.up("AssertionCheck");
        }
    }
}
