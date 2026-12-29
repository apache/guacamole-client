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
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.guacamole.vault.hv.secret;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.auth.Connection;
import org.apache.guacamole.net.auth.Connectable;
import org.apache.guacamole.net.auth.User;
import org.apache.guacamole.net.auth.UserContext;
import org.apache.guacamole.protocol.GuacamoleConfiguration;
import org.apache.guacamole.token.TokenFilter;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.apache.guacamole.vault.hv.conf.VaultInfo;
import org.apache.guacamole.vault.hv.user.HvConnectionScope;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests secret lookup and fallback behavior.
 */
public class HvSecretServiceTest {

    private final HvConfigurationService configurationService =
            new HvConfigurationService() {
                @Override
                public int getConnectionTimeout() {
                    return DEFAULT_CONNECTION_TIMEOUT;
                }

                @Override
                public int getRequestTimeout() {
                    return DEFAULT_REQUEST_TIMEOUT;
                }

                @Override
                public int getTokenRenewalDelay() {
                    return DEFAULT_TOKEN_RENEWAL_DELAY;
                }

                @Override
                public int getVaultCacheLifetime() {
                    return DEFAULT_CACHE_LIFETIME;
                }
            };

    private final List<HvClient> clients = new java.util.ArrayList<>();

    @After
    public void closeClients() {
        clients.forEach(HvClient::close);
        HvClient.shutdownVaultRenewalScheduler();
    }

    /**
     * Verify lookup APIs return immediately when there are no configured clients.
     *
     * @throws Exception
     *     If a returned future does not complete as expected.
     */
    @Test
    public void testNoClientsReturnCompletedEmptyResults() throws Exception {
        final HvSecretService service = createService(Collections.emptyList(), null);

        final Future<String> value = service.getValue(null, null, "vault://kv/item");
        assertTrue(value.isDone());
        assertNull(value.get());

        final Future<String> appValue = service.getValue("vault://kv/item");
        assertTrue(appValue.isDone());
        assertNull(appValue.get());

        assertTrue(service.getTokens(null, null, new GuacamoleConfiguration(),
                new TokenFilter()).isEmpty());
    }

    /**
     * Verify application-wide lookups do not use a connection scope.
     *
     * @throws Exception
     *     If the lookup does not complete as expected.
     */
    @Test
    public void testApplicationWideLookup() throws Exception {
        final TestHvClient client = createClient(CompletableFuture.completedFuture("value"));
        final HvSecretService service = createService(Collections.emptyList(), client);

        assertEquals("value", service.getValue("vault://kv/item").get());
        assertEquals(1, client.getCallCount());
        assertNull(client.lastScope);
    }

    /**
     * Verify groups without a configuration have no dynamic tokens.
     *
     * @throws Exception
     *     If token retrieval fails.
     */
    @Test
    public void testNoDynamicTokensWithoutConfiguration() throws Exception {
        final TestHvClient client = createClient(CompletableFuture.completedFuture("unused"));
        final HvSecretService service = createService(Collections.singletonList(client), null);
        assertTrue(service.getTokens(null, null, null, new TokenFilter()).isEmpty());
        assertEquals(0, client.getCallCount());
    }

    /**
     * Verify an exceptional lookup falls through to the next Vault client.
     *
     * @throws Exception
     *     If lookup does not complete as expected.
     */
    @Test
    public void testExceptionalLookupFallsBackToNextClient() throws Exception {
        final TestHvClient primary = createClient(
                CompletableFuture.failedFuture(new IllegalStateException("primary failed")));
        final TestHvClient fallback = createClient(
                CompletableFuture.completedFuture("fallback value"));
        final HvSecretService service = createService(
                Arrays.asList(primary, fallback), null);

        assertEquals("fallback value", service.getValue(createUserContext(),
                createConnection(), "vault://kv/item").get());
        assertEquals(1, primary.getCallCount());
        assertEquals(1, fallback.getCallCount());
    }

    /**
     * Verify a successful lookup returning null takes precedence over later clients.
     *
     * @throws Exception
     *     If lookup does not complete as expected.
     */
    @Test
    public void testSuccessfulNullDoesNotFallBack() throws Exception {
        final TestHvClient primary = createClient(CompletableFuture.completedFuture(null));
        final TestHvClient fallback = createClient(
                CompletableFuture.completedFuture("must not be used"));
        final HvSecretService service = createService(
                Arrays.asList(primary, fallback), null);

        assertNull(service.getValue(createUserContext(), createConnection(),
                "vault://kv/item").get());
        assertEquals(1, primary.getCallCount());
        assertEquals(0, fallback.getCallCount());
    }

    /**
     * Verify the final client failure is propagated when no fallback succeeds.
     *
     * @throws Exception
     *     If lookup does not fail as expected.
     */
    @Test
    public void testFinalLookupFailureIsPropagated() throws Exception {
        final TestHvClient primary = createClient(
                CompletableFuture.failedFuture(new IllegalStateException("primary failed")));
        final IllegalArgumentException expected =
                new IllegalArgumentException("fallback failed");
        final TestHvClient fallback = createClient(CompletableFuture.failedFuture(expected));
        final HvSecretService service = createService(
                Arrays.asList(primary, fallback), null);

        final ExecutionException actual = org.junit.Assert.assertThrows(
                ExecutionException.class, () -> service.getValue(createUserContext(),
                        createConnection(), "vault://kv/item").get());
        assertEquals(expected, actual.getCause());
    }

    private TestHvClient createClient(final CompletableFuture<String> result)
            throws GuacamoleException {
        final TestHvClient client = new TestHvClient(new VaultInfo(
                URI.create("https://vault.example"), "test-token", null, null),
                configurationService, result);
        clients.add(client);
        return client;
    }

    private HvSecretService createService(final List<HvClient> hvClients,
            final HvClient appClient) {
        final HvClientProvider provider = new HvClientProvider(configurationService,
                vaultInfo -> {
                    throw new AssertionError("Unexpected client creation");
                }) {
            @Override
            public HvClient getAppHvClient() {
                return appClient;
            }

            @Override
            public List<HvClient> getHvClients(final UserContext userContext,
                    final Connectable connectable) {
                return hvClients;
            }
        };
        return new HvSecretService(provider);
    }

    private UserContext createUserContext() {
        final User user = createProxy(User.class, (proxy, method, args) -> {
            if ("getIdentifier".equals(method.getName())) {
                return "test-user";
            }
            throw new UnsupportedOperationException(method.getName());
        });

        return createProxy(UserContext.class, (proxy, method, args) -> {
            if ("self".equals(method.getName())) {
                return user;
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private Connection createConnection() {
        final GuacamoleConfiguration configuration = new GuacamoleConfiguration();
        configuration.setParameter("username", "connection-user");

        return createProxy(Connection.class, (proxy, method, args) -> {
            if ("getConfiguration".equals(method.getName())) {
                return configuration;
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private <T> T createProxy(final Class<T> type, final InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private static class TestHvClient extends HvClient {

        private final CompletableFuture<String> result;
        private int callCount;
        private HvConnectionScope lastScope;

        TestHvClient(final VaultInfo vaultInfo,
                final HvConfigurationService configurationService,
                final CompletableFuture<String> result) throws GuacamoleException {
            super(vaultInfo, configurationService);
            this.result = result;
        }

        @Override
        public CompletableFuture<String> getSecret(final String notation,
                final String username, final String key, final HvConnectionScope scope) {
            callCount++;
            lastScope = scope;
            return result;
        }

        int getCallCount() {
            return callCount;
        }

    }

}
