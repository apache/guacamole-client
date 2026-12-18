/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.guacamole.vault.hv.vault;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.guacamole.vault.hv.vault.TtlAwareSessionManager.TokenInfo;
import org.junit.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.support.VaultResponse;
import org.springframework.web.client.RestOperations;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests token metadata parsing and renewal task state.
 */
public class TtlAwareSessionManagerTest {

    /**
     * Verify that an explicit zero TTL is accepted as non-expiring.
     */
    @Test
    public void testExplicitZeroTtl() {
        final TokenInfo tokenInfo = TtlAwareSessionManager.parseTokenInfo(
                0, false, "Token lookup failed", "TTL");

        assertEquals(0, tokenInfo.ttlSeconds);
        assertFalse(tokenInfo.renewable);
    }

    /**
     * Verify that missing or invalid token metadata is rejected.
     */
    @Test
    public void testRejectMissingOrInvalidMetadata() {
        assertThrows(VaultException.class,
                () -> TtlAwareSessionManager.parseTokenInfo(
                        null, false, "Token lookup failed", "TTL"));
        assertThrows(VaultException.class,
                () -> TtlAwareSessionManager.parseTokenInfo(
                        -1, true, "Token lookup failed", "TTL"));
        assertThrows(VaultException.class,
                () -> TtlAwareSessionManager.parseTokenInfo(
                        60, null, "Token lookup failed", "TTL"));
    }

    /**
     * Verify that a positive TTL and renewable status are retained.
     */
    @Test
    public void testPositiveTtl() {
        final TokenInfo tokenInfo = TtlAwareSessionManager.parseTokenInfo(
                60, true, "Token lookup failed", "TTL");

        assertEquals(60, tokenInfo.ttlSeconds);
        assertTrue(tokenInfo.renewable);
    }

    @Test
    public void testOpenBaoTopLevelLookupMetadata() {
        final Map<String, Object> response = Map.of(
                "data", Map.of("accessor", "test"),
                "lease_duration", 0,
                "renewable", false);

        final TokenInfo tokenInfo =
                TtlAwareSessionManager.parseLookupTokenInfo(response);

        assertEquals(0, tokenInfo.ttlSeconds);
        assertFalse(tokenInfo.renewable);
    }

    @Test
    public void testVaultNestedLookupMetadata() {
        final Map<String, Object> response = Map.of(
                "data", Map.of("ttl", 60, "renewable", true));

        final TokenInfo tokenInfo =
                TtlAwareSessionManager.parseLookupTokenInfo(response);

        assertEquals(60, tokenInfo.ttlSeconds);
        assertTrue(tokenInfo.renewable);
    }

    /**
     * Verify that a scheduled task is ignored after the manager is closed.
     */
    @Test
    public void testScheduledRenewalIsIgnoredAfterClose() {
        final List<Runnable> tasks = new ArrayList<>();
        final List<CapturedScheduledFuture> futures = new ArrayList<>();
        final TaskScheduler scheduler = createScheduler(tasks, futures);

        final LoginToken initialToken = createToken("initial-token");
        final TtlAwareSessionManager sessionManager = new TtlAwareSessionManager(
                () -> initialToken, null, scheduler, 1000);

        assertEquals(1, tasks.size());
        sessionManager.close();

        assertTrue(futures.get(0).isCancelled());

        tasks.get(0).run();

        assertSame(initialToken, sessionManager.getSessionToken());
    }

    /**
     * Verify that a renewal already in progress cannot update a closed manager.
     *
     * @throws Exception
     *     If the renewal task does not complete within the test timeout.
     */
    @Test
    public void testInFlightRenewalCannotOverwriteReplacementToken() throws Exception {
        final List<Runnable> tasks = new ArrayList<>();
        final List<CapturedScheduledFuture> futures = new ArrayList<>();
        final TaskScheduler scheduler = createScheduler(tasks, futures);
        final CountDownLatch renewalStarted = new CountDownLatch(1);
        final CountDownLatch continueRenewal = new CountDownLatch(1);
        final CountDownLatch renewalFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> renewalFailure = new AtomicReference<>();
        final VaultResponse renewalResponse = new ObjectMapper().readValue(
                "{\"auth\":{\"client_token\":\"renewed-token\","
                + "\"lease_duration\":60,\"renewable\":true}}",
                VaultResponse.class);
        final RestOperations restOperations = (RestOperations) java.lang.reflect.Proxy
                .newProxyInstance(RestOperations.class.getClassLoader(),
                        new Class<?>[] { RestOperations.class }, (proxy, method, args) -> {
                            if ("postForObject".equals(method.getName())) {
                                renewalStarted.countDown();
                                if (!continueRenewal.await(5, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out waiting to continue renewal");
                                }
                                return renewalResponse;
                            }
                            throw new UnsupportedOperationException(method.getName());
                        });

        final LoginToken initialToken = createToken("initial-token");
        final TtlAwareSessionManager sessionManager = new TtlAwareSessionManager(
                () -> initialToken, restOperations, scheduler, 1000);

        final Thread renewalThread = new Thread(() -> {
            try {
                tasks.get(0).run();
            }
            catch (Throwable e) {
                renewalFailure.set(e);
            }
            finally {
                renewalFinished.countDown();
            }
        });
        renewalThread.start();

        assertTrue(renewalStarted.await(5, TimeUnit.SECONDS));
        sessionManager.close();
        continueRenewal.countDown();

        assertTrue(renewalFinished.await(5, TimeUnit.SECONDS));
        assertNull(renewalFailure.get());
        assertSame(initialToken, sessionManager.getSessionToken());
    }

    private TaskScheduler createScheduler(final List<Runnable> tasks,
            final List<CapturedScheduledFuture> futures) {
        return (TaskScheduler) java.lang.reflect.Proxy.newProxyInstance(
                TaskScheduler.class.getClassLoader(),
                new Class<?>[] { TaskScheduler.class }, (proxy, method, args) -> {
                    if ("schedule".equals(method.getName())
                            && args != null && args.length == 2
                            && args[0] instanceof Runnable
                            && args[1] instanceof Instant) {
                        tasks.add((Runnable) args[0]);
                        final CapturedScheduledFuture future = new CapturedScheduledFuture();
                        futures.add(future);
                        return future;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private LoginToken createToken(final String token) {
        return LoginToken.builder()
                .token(token)
                .leaseDuration(Duration.ofSeconds(60))
                .renewable(true)
                .build();
    }

    private static class CapturedScheduledFuture implements ScheduledFuture<Object> {

        private boolean cancelled;

        @Override
        public long getDelay(final TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(final Delayed other) {
            return 0;
        }

        @Override
        public boolean cancel(final boolean mayInterruptIfRunning) {
            cancelled = true;
            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return false;
        }

        @Override
        public Object get() throws InterruptedException, ExecutionException {
            return null;
        }

        @Override
        public Object get(final long timeout, final TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            return null;
        }

    }

}
