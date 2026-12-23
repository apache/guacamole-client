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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests caching and coalescing of Vault secret requests.
 */
public class HvClientCacheTest {

    private static final String VAULT_RESPONSE =
            "{\"request_id\":\"test\",\"data\":{\"item\":\"item-value\","
            + "\"other\":\"other-value\"}}";
    private static final String TOKEN_LOOKUP_RESPONSE =
            "{\"request_id\":\"test\",\"data\":{\"id\":\"test-token\","
            + "\"ttl\":3600,\"renewable\":false,\"policies\":[\"default\"]}}";

    private final AtomicInteger secretRequestCount = new AtomicInteger();
    private final AtomicInteger ldapServiceTtl = new AtomicInteger(1);
    private final AtomicInteger ldapLeaseDuration = new AtomicInteger(1);
    private final CopyOnWriteArrayList<String> requestPaths = new CopyOnWriteArrayList<>();
    private final CountDownLatch requestReceived = new CountDownLatch(1);
    private final CountDownLatch allowResponse = new CountDownLatch(1);
    private final AtomicReference<String> checkoutRequest = new AtomicReference<>();

    private HttpServer server;
    private ExecutorService serverExecutor;
    private TestHvClient client;

    @Before
    public void startServer() throws IOException, GuacamoleException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            final String requestPath = exchange.getRequestURI().getPath();
            requestPaths.add(requestPath);

            if ("/v1/secret/records".equals(requestPath)) {
                secretRequestCount.incrementAndGet();
                requestReceived.countDown();

                try {
                    if (!allowResponse.await(5, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(504, -1);
                        exchange.close();
                        return;
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting to send Vault response", e);
                }
            }

            final String responseBody;
            if ("/v1/auth/token/lookup-self".equals(requestPath))
                responseBody = TOKEN_LOOKUP_RESPONSE;
            else if ("/v1/ldap/library/accounts/check-out".equals(requestPath)) {
                checkoutRequest.set(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8));
                responseBody = "{\"lease_duration\":" + ldapLeaseDuration.get()
                        + ",\"data\":{\"service_account_name\":\"service-user\"}}";
            }
            else
                responseBody = VAULT_RESPONSE;
            final byte[] response = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();

        final HvConfigurationService configurationService =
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

                    @Override
                    public int getVaultLdapServiceTTL() {
                        return ldapServiceTtl.get();
                    }
                };

        final HvConfigurationService.VaultInfo vaultInfo =
                configurationService.new VaultInfo(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                        "test-token", null, null);
        client = new TestHvClient(vaultInfo);
    }

    @After
    public void stopServer() {
        if (client != null) {
            client.close();
        }
        HvClient.shutdownVaultRenewalScheduler();

        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    /**
     * Verify a completed lookup is cached and reused for another secret in the same record.
     *
     * @throws Exception
     *     If a lookup does not complete as expected.
     */
    @Test
    public void testCachedSecretRecordIsReused() throws Exception {
        allowResponse.countDown();

        assertEquals("item-value", client.getSecret(
                "vault://secret/records/item", "user", "shared-key")
                .get(5, TimeUnit.SECONDS));
        assertEquals("other-value", client.getSecret(
                "vault://secret/records/other", "user", "shared-key")
                .get(5, TimeUnit.SECONDS));

        assertEquals("Expected the cached record to avoid a second request: " + requestPaths,
                1, secretRequestCount.get());
    }

    /**
     * Verify concurrent lookups using the same cache key share one Vault request.
     *
     * @throws Exception
     *     If either lookup does not complete as expected.
     */
    @Test
    public void testConcurrentLookupsShareInFlightRequest() throws Exception {
        final java.util.concurrent.CompletableFuture<String> first = client.getSecret(
                "vault://secret/records/item", "user", "shared-key");
        assertTrue("Expected first lookup to reach the Vault server",
                requestReceived.await(5, TimeUnit.SECONDS));

        final java.util.concurrent.CompletableFuture<String> second = client.getSecret(
                "vault://secret/records/other", "user", "shared-key");
        allowResponse.countDown();

        assertEquals("item-value", first.get(5, TimeUnit.SECONDS));
        assertEquals("other-value", second.get(5, TimeUnit.SECONDS));
        assertEquals("Expected concurrent lookups to share one request: " + requestPaths,
                1, secretRequestCount.get());
    }

    /**
     * Verify the requested TTL is sent to Vault and each granted TTL governs
     * session cleanup.
     *
     * @throws Exception
     *     If the lookup or cleanup fails.
     */
    @Test
    public void testLdapServiceTtl() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ldap").put("path", "ldap/");
        ldapServiceTtl.set(60);
        assertEquals("service-user", client.getSecret(
                "vault://ldap/library/accounts/username", "user", "ldap-key")
                .get(5, TimeUnit.SECONDS));
        assertEquals("60s", new ObjectMapper().readTree(checkoutRequest.get())
                .get("ttl").asText());

        assertTrue(client.treatLdapSession(HvClient.VAULT_LDAP_SESSION, "tunnel"));
        Thread.sleep(1100);
        ldapLeaseDuration.set(30);
        assertEquals("service-user", client.getSecret(
                "vault://ldap/library/accounts/username", "user", "second-ldap-key")
                .get(5, TimeUnit.SECONDS));
        assertTrue(client.treatLdapSession(HvClient.VAULT_LDAP_SESSION, "other-tunnel"));
        assertFalse(client.treatLdapSession("tunnel", "third-tunnel"));
        assertTrue(client.treatLdapSession("other-tunnel", "third-tunnel"));
    }

    /**
     * Verify tunnel association does not reset the granted lease lifetime.
     *
     * @throws Exception
     *     If a lookup or session update fails.
     */
    @Test
    public void testLdapAssociationPreservesCheckoutTime() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ldap").put("path", "ldap/");
        client.getSecret("vault://ldap/library/accounts/username", "user", "first-key")
                .get(5, TimeUnit.SECONDS);
        Thread.sleep(1100);
        assertTrue(client.treatLdapSession(HvClient.VAULT_LDAP_SESSION, "tunnel"));
        assertFalse(client.treatLdapSession("tunnel", "other-tunnel"));
    }

    /**
     * Verify an invalid lease duration fails the checkout.
     *
     * @throws Exception
     *     If test setup fails.
     */
    @Test
    public void testInvalidLdapLeaseDuration() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ldap").put("path", "ldap/");
        for (int ttl : new int[] {0, -1}) {
            ldapLeaseDuration.set(ttl);
            final ExecutionException error = assertThrows(ExecutionException.class, () -> client.getSecret(
                    "vault://ldap/library/accounts/username", "user", "key-" + ttl)
                    .get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("no positive lease duration"));
            assertFalse(client.treatLdapSession(HvClient.VAULT_LDAP_SESSION, "tunnel"));
        }
    }

    /**
     * Verify each LDAP checkout reads the current configured TTL.
     *
     * @throws Exception
     *     If a lookup fails.
     */
    @Test
    public void testLdapServiceTtlIsReadForEachCheckout() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ldap").put("path", "ldap/");
        client.getSecret("vault://ldap/library/accounts/username", "user", "first-key")
                .get(5, TimeUnit.SECONDS);
        assertEquals("1s", new ObjectMapper().readTree(checkoutRequest.get())
                .get("ttl").asText());

        ldapServiceTtl.set(2);
        client.getSecret("vault://ldap/library/accounts/username", "user", "second-key")
                .get(5, TimeUnit.SECONDS);
        assertEquals("2s", new ObjectMapper().readTree(checkoutRequest.get())
                .get("ttl").asText());
    }

    private static class TestHvClient extends HvClient {

        private JsonNode engine = new ObjectMapper().createObjectNode()
                .put("type", "kv_1")
                .put("path", "secret/");

        TestHvClient(final HvConfigurationService.VaultInfo vaultInfo)
                throws GuacamoleException {
            super(vaultInfo);
        }

        @Override
        public JsonNode getSecretsEngine(final String path) {
            return engine;
        }

    }

}
