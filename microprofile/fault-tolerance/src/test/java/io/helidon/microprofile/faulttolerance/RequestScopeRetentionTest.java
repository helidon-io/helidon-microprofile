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
package io.helidon.microprofile.faulttolerance;

import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.helidon.microprofile.testing.AddBean;

import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.control.RequestContextController;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import org.eclipse.microprofile.faulttolerance.Asynchronous;
import org.eclipse.microprofile.faulttolerance.Timeout;
import org.glassfish.jersey.process.internal.RequestContext;
import org.glassfish.jersey.process.internal.RequestScope;
import org.jboss.weld.context.bound.Bound;
import org.jboss.weld.context.bound.BoundRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

@AddBean(RequestScopeRetentionTest.TestBean.class)
@AddBean(value = RequestScopeRetentionTest.RequestBean.class, scope = RequestScoped.class)
@AddBean(value = RequestScopeRetentionTest.TrackingRequestScope.class, scope = Dependent.class)
class RequestScopeRetentionTest extends FaultToleranceTest {

    @Inject
    private TestBean bean;

    @Inject
    private RequestBean requestBean;

    @Inject
    private RequestContextController requestContextController;

    @Inject
    private RequestScopeHelper requestScopeHelper;

    @Inject
    @Bound
    private BoundRequestContext boundRequestContext;

    @BeforeEach
    void resetCounters() {
        TrackingRequestScope.CREATED.set(0);
        TrackingRequestScope.DESTROYED.set(0);
    }

    @Test
    void synchronousInvocationDoesNotCreateRequestScope() {
        assertThat(bean.synchronous(), is("done"));
        assertThat(TrackingRequestScope.CREATED.get(), is(0));
        assertThat(TrackingRequestScope.DESTROYED.get(), is(0));
    }

    @Test
    void asynchronousInvocationReleasesRequestScope() throws Exception {
        assertThrows(ContextNotActiveException.class, requestBean::destructions);
        CompletionStage<AtomicInteger> result = bean.asynchronous(_ -> { });

        assertThat(result.toCompletableFuture().get(5, TimeUnit.SECONDS).get(), is(1));
        assertThat(TrackingRequestScope.CREATED.get(), is(1));
        assertThat(TrackingRequestScope.DESTROYED.get(), is(1));
    }

    @Test
    void failedAsynchronousInvocationDestroysFreshRequestBeans() {
        assertThrows(ContextNotActiveException.class, requestBean::destructions);
        AtomicReference<AtomicInteger> destructions = new AtomicReference<>();

        assertCompleteExceptionally(bean.asynchronous(counter -> {
            destructions.set(counter);
            throw new IllegalStateException("async failure");
        }).toCompletableFuture(), IllegalStateException.class, "async failure");

        assertThat(destructions.get().get(), is(1));
    }

    @Test
    void migratedRequestContextIsReleasedWithoutDestroyingCallerBeans() throws Exception {
        assertThat(requestContextController.activate(), is(true));
        AtomicInteger destructions;
        try {
            destructions = requestBean.destructions();
            assertThat(bean.asynchronous(_ -> { }).toCompletableFuture().get(5, TimeUnit.SECONDS),
                       is(sameInstance(destructions)));
            requestScopeHelper.saveScope();
            FtSupplier<Object> wrapped = requestScopeHelper.wrapInScope(() -> {
                assertThat(requestBean.destructions(), is(sameInstance(destructions)));
                throw new IllegalStateException("async failure");
            });

            FutureTask<Void> worker = new FutureTask<>(() -> {
                assertThrows(IllegalStateException.class, wrapped::get);
                assertThat(boundRequestContext.isActive(), is(false));
                var storage = new HashMap<String, Object>();
                assertThat(boundRequestContext.associate(storage), is(true));
                boundRequestContext.dissociate(storage);
                return null;
            });
            Thread.startVirtualThread(worker);
            worker.get(5, TimeUnit.SECONDS);
            assertThat(requestBean.destructions(), is(sameInstance(destructions)));
            assertThat(destructions.get(), is(0));
        } finally {
            requestContextController.deactivate();
        }
        assertThat(destructions.get(), is(1));
    }

    static class TestBean {

        @Inject
        private RequestBean requestBean;

        @Timeout(value = 1, unit = ChronoUnit.MINUTES)
        String synchronous() {
            return "done";
        }

        @Asynchronous
        CompletionStage<AtomicInteger> asynchronous(Consumer<AtomicInteger> action) {
            AtomicInteger destructions = requestBean.destructions();
            action.accept(destructions);
            return CompletableFuture.completedFuture(destructions);
        }
    }

    static class RequestBean {
        private final AtomicInteger destructions = new AtomicInteger();

        AtomicInteger destructions() {
            return destructions;
        }

        @PreDestroy
        void destroy() {
            destructions.incrementAndGet();
        }
    }

    @Alternative
    @Priority(1)
    static class TrackingRequestScope extends RequestScope {
        private static final AtomicInteger CREATED = new AtomicInteger();
        private static final AtomicInteger DESTROYED = new AtomicInteger();

        TrackingRequestScope() {
            CREATED.incrementAndGet();
        }

        @Override
        public RequestContext createContext() {
            throw new UnsupportedOperationException();
        }

        @PreDestroy
        void destroy() {
            DESTROYED.incrementAndGet();
        }
    }
}
