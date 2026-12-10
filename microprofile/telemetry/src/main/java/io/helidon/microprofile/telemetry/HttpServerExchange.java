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

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Admits at most one observation for a physical HTTP request, including multiple Jersey routing attempts.
 * An application-only SDK is admitted lazily when Jersey handles the request. Runtime telemetry admits
 * native requests too. Completion closes admission before draining the observation outside the lock.
 */
final class HttpServerExchange {
    private final ReentrantLock lock = new ReentrantLock();
    private final Supplier<HttpServerObservation> factory;
    private HttpServerObservation observation;
    private State state = State.OPEN;

    HttpServerExchange(Supplier<HttpServerObservation> factory) {
        this.factory = factory;
    }

    HttpServerObservation observation() {
        lock.lock();
        try {
            if (state == State.OPEN && observation == null) {
                observation = factory.get();
            }
            return observation;
        } finally {
            lock.unlock();
        }
    }

    void complete(Throwable failure) {
        HttpServerObservation current;
        lock.lock();
        try {
            state = State.FINISHED;
            current = observation;
        } finally {
            lock.unlock();
        }
        if (current != null) {
            current.complete(failure);
        }
    }

    private enum State {
        OPEN, FINISHED
    }
}
