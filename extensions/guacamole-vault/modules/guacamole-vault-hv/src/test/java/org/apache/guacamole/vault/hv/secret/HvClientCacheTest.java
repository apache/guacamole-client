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
import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.assistedinject.FactoryModuleBuilder;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.GuacamoleTunnel;
import org.apache.guacamole.net.auth.Connectable;
import org.apache.guacamole.net.auth.Connection;
import org.apache.guacamole.net.auth.ConnectionGroup;
import org.apache.guacamole.net.auth.TokenInjectingConnection;
import org.apache.guacamole.net.auth.User;
import org.apache.guacamole.net.auth.UserContext;
import org.apache.guacamole.protocol.GuacamoleConfiguration;
import org.apache.guacamole.token.TokenFilter;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.apache.guacamole.vault.hv.conf.VaultInfo;
import org.apache.guacamole.vault.hv.user.HvConnection;
import org.apache.guacamole.vault.hv.user.HvConnectionGroup;
import org.apache.guacamole.vault.hv.user.HvConnectionScope;
import org.apache.guacamole.vault.secret.VaultSecretService;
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
    private final AtomicBoolean failFirstSecretRequest = new AtomicBoolean();
    private final AtomicInteger ldapServiceTtl = new AtomicInteger(60);
    private final AtomicInteger ldapLeaseDuration = new AtomicInteger(30);
    private final AtomicInteger ldapCheckouts = new AtomicInteger();
    private final AtomicInteger cacheLifetime = new AtomicInteger(5000);
    private final AtomicInteger requestTimeout = new AtomicInteger(5000);
    private final AtomicInteger connectionTimeoutReads = new AtomicInteger();
    private final AtomicReference<String> sshType = new AtomicReference<>(HvSshKeys.EC);
    private final BlockingQueue<String> checkedIn = new LinkedBlockingQueue<>();
    private final CountDownLatch checkoutReceived = new CountDownLatch(1);
    private final AtomicReference<CountDownLatch> allowCheckout = new AtomicReference<>();
    private final CopyOnWriteArrayList<String> requestPaths = new CopyOnWriteArrayList<>();
    private final CountDownLatch requestReceived = new CountDownLatch(1);
    private final CountDownLatch allowResponse = new CountDownLatch(1);
    private final AtomicReference<String> checkoutRequest = new AtomicReference<>();
    private final AtomicReference<JsonNode> sshRequest = new AtomicReference<>();

    private HttpServer server;
    private ExecutorService serverExecutor;
    private TestHvClient client;
    private HvConfigurationService configurationService;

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
                if (failFirstSecretRequest.getAndSet(false)) {
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    return;
                }
            }

            final String responseBody;
            if ("/v1/auth/token/lookup-self".equals(requestPath))
                responseBody = TOKEN_LOOKUP_RESPONSE;
            else if ("/v1/ssh/issue/role".equals(requestPath)) {
                sshRequest.set(new ObjectMapper().readTree(exchange.getRequestBody()));
                responseBody = "{\"data\":{\"signed_key\":\"certificate\","
                        + "\"private_key\":\"private\"}}";
            }
            else if ("/v1/ldap/library/accounts/check-out".equals(requestPath)) {
                checkoutRequest.set(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8));
                final String account = "service-user-" + ldapCheckouts.incrementAndGet();
                checkoutReceived.countDown();
                final CountDownLatch gate = allowCheckout.get();
                if (gate != null) {
                    try {
                        if (!gate.await(5, TimeUnit.SECONDS))
                            throw new IOException("Timed out waiting to respond to checkout");
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while waiting to respond to checkout", e);
                    }
                }
                responseBody = "{\"lease_duration\":" + ldapLeaseDuration.get()
                        + ",\"data\":{\"service_account_name\":\"" + account
                        + "\",\"password\":\"secret\"}}";
            }
            else if ("/v1/ldap/library/accounts/check-in".equals(requestPath)) {
                final JsonNode request = new ObjectMapper().readTree(exchange.getRequestBody());
                checkedIn.add(request.get("service_account_names").asText());
                responseBody = "{\"data\":{}}";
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

        configurationService = new HvConfigurationService() {
            @Override
            public int getConnectionTimeout() {
                connectionTimeoutReads.incrementAndGet();
                return DEFAULT_CONNECTION_TIMEOUT;
            }

            @Override
            public int getRequestTimeout() {
                return requestTimeout.get();
            }

            @Override
            public int getTokenRenewalDelay() {
                return DEFAULT_TOKEN_RENEWAL_DELAY;
            }

            @Override
            public int getVaultCacheLifetime() {
                return cacheLifetime.get();
            }

            @Override
            public int getVaultLdapServiceTTL() {
                return ldapServiceTtl.get();
            }

            @Override
            public String getSshType() {
                return sshType.get();
            }

            @Override
            public int getSshConnectionTimeout() {
                return DEFAULT_SSH_CONNECTION_TIMEOUT;
            }
        };

        final VaultInfo vaultInfo = new VaultInfo(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "test-token", null, null);
        client = new TestHvClient(vaultInfo, configurationService);
    }

    /**
     * Verify supported sizes reach Vault and incompatible sizes use the
     * selected type's default, including when the type is configured.
     *
     * @throws Exception
     *     If the Vault request fails.
     */
    @Test
    public void testSshQueryParameters() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ssh").put("path", "ssh/");

        assertEquals("private", client.getSecret(
                "vault://ssh/issue/role/private_key?key_bits=384&key_type=ec",
                "user", "valid", null).get(5, TimeUnit.SECONDS));
        assertEquals("ec", sshRequest.get().get("key_type").asText());
        assertEquals("384", sshRequest.get().get("key_bits").asText());

        assertEquals("private", client.getSecret(
                "vault://ssh/issue/role/private_key?key_type=rsa&key_bits=384",
                "user", "invalid", null).get(5, TimeUnit.SECONDS));
        assertEquals("rsa", sshRequest.get().get("key_type").asText());
        assertEquals("4096", sshRequest.get().get("key_bits").asText());

        assertEquals("private", client.getSecret(
                "vault://ssh/issue/role/private_key?key_type=rsa&key_bits=3072",
                "user", "rsa-3072", null).get(5, TimeUnit.SECONDS));
        assertEquals("rsa", sshRequest.get().get("key_type").asText());
        assertEquals("3072", sshRequest.get().get("key_bits").asText());

        assertEquals("private", client.getSecret(
                "vault://ssh/issue/role/private_key?key_bits=521",
                "user", "default", null).get(5, TimeUnit.SECONDS));
        assertEquals("ec", sshRequest.get().get("key_type").asText());
        assertEquals("521", sshRequest.get().get("key_bits").asText());

        sshType.set(HvSshKeys.RSA);
        assertEquals("private", client.getSecret(
                "vault://ssh/issue/role/private_key?key_bits=3072",
                "user", "changed-default", null).get(5, TimeUnit.SECONDS));
        assertEquals("rsa", sshRequest.get().get("key_type").asText());
        assertEquals("3072", sshRequest.get().get("key_bits").asText());
    }

    /**
     * Verify both mapped and dynamic SSH tokens use the supplied connection
     * tokens, including modifiers and escaped literals.
     */
    @Test
    public void testSshPrincipalUsesConnectionTokens() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ssh").put("path", "ssh/");
        final HvSecretService service = createSecretService();
        final UserContext context = createUserContext();
        final GuacamoleConfiguration config = new GuacamoleConfiguration();
        final String notation = "vault://ssh/issue/role/private_key";
        config.setParameter("username", "${GUAC_USERNAME:LOWER}");
        config.setParameter("private-key", "${" + notation + "}");
        final TokenFilter filter = new TokenFilter(Map.of(
                "GUAC_USERNAME", "Login-User", "DOMAIN", "example"));

        assertEquals("private", service.getTokens(context, null, config, filter)
                .get(notation).get(5, TimeUnit.SECONDS));
        assertEquals("login-user",
                sshRequest.get().get("valid_principals").asText());

        sshRequest.set(null);
        config.setParameter("username", "prefix-${DOMAIN}-$${LITERAL}-${GUAC_USERNAME}");
        final VaultSecretService mappedService = service;
        assertEquals("private", mappedService.getValue(context, null, notation, config, filter)
                .get(5, TimeUnit.SECONDS));
        assertEquals("prefix-example-${LITERAL}-Login-User",
                sshRequest.get().get("valid_principals").asText());

        filter.setToken("GUAC_USERNAME", "Other-User");
        sshRequest.set(null);
        assertEquals("private", mappedService.getValue(context, null, notation, config, filter)
                .get(5, TimeUnit.SECONDS));
        assertEquals("prefix-example-${LITERAL}-Other-User",
                sshRequest.get().get("valid_principals").asText());
    }

    /**
     * Verify a Vault-backed username, including one with a nested placeholder,
     * is resolved before the certificate without blocking the call that starts
     * the lookups.
     */
    @Test
    public void testSshPrincipalUsesVaultUsername() throws Exception {
        client.multipleEngines = true;
        final HvSecretService service = createSecretService();
        final GuacamoleConfiguration config = new GuacamoleConfiguration();
        final String usernameToken = "vault://secret/{HOSTNAME}/item";
        final String privateToken = "vault://ssh/issue/role/private_key";
        final String publicToken = "vault://ssh/issue/role/signed_key";
        config.setParameter("hostname", "records");
        config.setParameter("username", "prefix-${" + usernameToken + ":UPPER}-${GUAC_USERNAME}");
        config.setParameter("private-key", "${" + privateToken + "}");
        config.setParameter("public-key", "${" + publicToken + "}");
        final TokenFilter filter = new TokenFilter(Map.of("GUAC_USERNAME", "login"));

        final Map<String, Future<String>> tokens = service.getTokens(
                createUserContext(), null, config, filter);
        assertTrue(requestReceived.await(5, TimeUnit.SECONDS));
        assertFalse(tokens.get(privateToken).isDone());
        assertFalse(requestPaths.contains("/v1/ssh/issue/role"));
        allowResponse.countDown();

        assertEquals("item-value", tokens.get(usernameToken).get(5, TimeUnit.SECONDS));
        assertEquals("private", tokens.get(privateToken).get(5, TimeUnit.SECONDS));
        assertEquals("certificate", tokens.get(publicToken).get(5, TimeUnit.SECONDS));
        assertEquals("prefix-ITEM-VALUE-login",
                sshRequest.get().get("valid_principals").asText());
        final TokenFilter connectionFilter = new TokenFilter(filter.getTokens());
        connectionFilter.setToken(usernameToken, tokens.get(usernameToken).get());
        assertEquals(connectionFilter.filter(config.getParameter("username")),
                sshRequest.get().get("valid_principals").asText());
        assertEquals(1, secretRequestCount.get());
        assertEquals(1, requestPaths.stream()
                .filter("/v1/ssh/issue/role"::equals).count());
        assertEquals(null, filter.getToken(usernameToken));
    }

    /**
     * Verify a failed username lookup prevents a certificate request.
     */
    @Test
    public void testFailedVaultUsernamePreventsCertificateRequest() throws Exception {
        client.multipleEngines = true;
        failFirstSecretRequest.set(true);
        allowResponse.countDown();
        final GuacamoleConfiguration config = new GuacamoleConfiguration();
        final String privateToken = "vault://ssh/issue/role/private_key";
        config.setParameter("username", "${vault://secret/records/item}");
        config.setParameter("private-key", "${" + privateToken + "}");

        final Map<String, Future<String>> tokens = createSecretService().getTokens(
                createUserContext(), null, config, new TokenFilter());
        assertThrows(ExecutionException.class,
                () -> tokens.get(privateToken).get(5, TimeUnit.SECONDS));
        assertFalse(requestPaths.contains("/v1/ssh/issue/role"));
    }

    /**
     * Verify a certificate cannot be used as its own principal.
     */
    @Test
    public void testCertificateCannotBeItsOwnPrincipal() throws Exception {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ssh").put("path", "ssh/");
        final GuacamoleConfiguration config = new GuacamoleConfiguration();
        final String privateToken = "vault://ssh/issue/role/private_key";
        config.setParameter("username", "${" + privateToken + "}");
        config.setParameter("private-key", "${" + privateToken + "}");

        final Map<String, Future<String>> tokens = createSecretService().getTokens(
                createUserContext(), null, config, new TokenFilter());
        assertThrows(ExecutionException.class,
                () -> tokens.get(privateToken).get(5, TimeUnit.SECONDS));
        assertFalse(requestPaths.contains("/v1/ssh/issue/role"));
    }

    /**
     * Verify unresolved username tokens do not reach Vault for certificates,
     * while lookups that do not need a principal remain available.
     */
    @Test
    public void testUnresolvedUsernameOnlyBlocksSshCertificates() throws Exception {
        final HvSecretService service = createSecretService();
        final UserContext context = createUserContext();
        final GuacamoleConfiguration config = new GuacamoleConfiguration();
        final TokenFilter filter = new TokenFilter();
        final String notation = "vault://ssh/issue/role/private_key";
        config.setParameter("username", "${vault://ldap/library/accounts/username}");
        config.setParameter("private-key", "${" + notation + "}");
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ssh").put("path", "ssh/");

        final ExecutionException mappedError = assertThrows(ExecutionException.class,
                () -> service.getValue(context, null, notation, config, filter)
                        .get(5, TimeUnit.SECONDS));
        assertTrue(mappedError.getCause().getMessage().contains("unresolved token"));
        config.setParameter("username", "${vault://ldap/{GUAC_USERNAME}/username}");
        final ExecutionException nestedError = assertThrows(ExecutionException.class,
                () -> service.getValue(context, null, notation, config, filter)
                        .get(5, TimeUnit.SECONDS));
        assertTrue(nestedError.getCause().getMessage().contains("unresolved token"));
        config.setParameter("username", "${MISSING}");
        final ExecutionException dynamicError = assertThrows(ExecutionException.class,
                () -> service.getTokens(context, null, config, filter).get(notation)
                        .get(5, TimeUnit.SECONDS));
        assertTrue(dynamicError.getCause().getMessage().contains("unresolved token"));
        assertFalse(requestPaths.contains("/v1/ssh/issue/role"));

        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "kv_1").put("path", "secret/");
        allowResponse.countDown();
        assertEquals("item-value", service.getValue(context, null,
                "vault://secret/records/item", config, filter).get(5, TimeUnit.SECONDS));
    }

    private HvSecretService createSecretService() {
        return new HvSecretService(new HvClientProvider(configurationService,
                vaultInfo -> { throw new AssertionError("Unexpected client creation"); }) {
            @Override
            public HvClient getAppHvClient() {
                return null;
            }

            @Override
            public List<HvClient> getHvClients(final UserContext context,
                    final Connectable connectable) {
                return List.of(client);
            }
        });
    }

    private UserContext createUserContext() {
        final User user = (User) Proxy.newProxyInstance(User.class.getClassLoader(),
                new Class<?>[] { User.class }, (proxy, method, args) -> {
                    if ("getIdentifier".equals(method.getName()))
                        return "different-context-user";
                    throw new UnsupportedOperationException(method.getName());
                });
        return (UserContext) Proxy.newProxyInstance(UserContext.class.getClassLoader(),
                new Class<?>[] { UserContext.class }, (proxy, method, args) -> {
                    if ("self".equals(method.getName()))
                        return user;
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * Verify the assisted factory injects the configured global service.
     *
     * @throws Exception
     *     If the client cannot be constructed.
     */
    @Test
    public void testFactoryInjectsGlobalConfiguration() throws Exception {
        final HvClientProvider.HvClientFactory factory = Guice.createInjector(
                new AbstractModule() {
                    @Override
                    protected void configure() {
                        bind(HvConfigurationService.class).toProvider(() -> configurationService);
                        install(new FactoryModuleBuilder()
                                .implement(HvClient.class, HvClient.class)
                                .build(HvClientProvider.HvClientFactory.class));
                    }
                }).getInstance(HvClientProvider.HvClientFactory.class);

        final int previousReads = connectionTimeoutReads.get();
        final VaultInfo vaultInfo = new VaultInfo(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "test-token", null, null);
        try (HvClient factoryClient = factory.create(vaultInfo)) {
            assertEquals(previousReads + 1, connectionTimeoutReads.get());
        }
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
                "vault://secret/records/item", "user", "shared-key", null)
                .get(5, TimeUnit.SECONDS));
        assertEquals("other-value", client.getSecret(
                "vault://secret/records/other", "user", "shared-key", null)
                .get(5, TimeUnit.SECONDS));

        assertEquals("Expected the cached record to avoid a second request: " + requestPaths,
                1, secretRequestCount.get());
    }

    /**
     * Verify a lookup is bounded by the request timeout rather than by the
     * cache lifetime.
     *
     * @throws Exception
     *     If the lookup does not complete.
     */
    @Test
    public void testLookupOutlivesShortCacheLifetime() throws Exception {
        cacheLifetime.set(100);
        final java.util.concurrent.CompletableFuture<String> secret = client.getSecret(
                "vault://secret/records/item", "user", "slow-key", null);
        assertTrue(requestReceived.await(5, TimeUnit.SECONDS));
        Thread.sleep(500);
        assertFalse(secret.isDone());
        allowResponse.countDown();
        assertEquals("item-value", secret.get(5, TimeUnit.SECONDS));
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
                "vault://secret/records/item", "user", "shared-key", null);
        assertTrue("Expected first lookup to reach the Vault server",
                requestReceived.await(5, TimeUnit.SECONDS));

        final java.util.concurrent.CompletableFuture<String> second = client.getSecret(
                "vault://secret/records/other", "user", "shared-key", null);
        allowResponse.countDown();

        assertEquals("item-value", first.get(5, TimeUnit.SECONDS));
        assertEquals("other-value", second.get(5, TimeUnit.SECONDS));
        assertEquals("Expected concurrent lookups to share one request: " + requestPaths,
                1, secretRequestCount.get());
    }

    /**
     * Verify non-LDAP requests with different cache keys remain independent.
     *
     * @throws Exception
     *     If a lookup does not complete.
     */
    @Test
    public void testDistinctNonLdapKeysWithinConnection() throws Exception {
        final GuacamoleTunnel connected = HvConnectionScope.connect(() -> {
            try {
                final HvConnectionScope scope = HvConnectionScope.current();
                final java.util.concurrent.CompletableFuture<String> first = client.getSecret(
                        "vault://secret/records/item", "user", "first-key", scope);
                assertTrue(requestReceived.await(5, TimeUnit.SECONDS));
                final java.util.concurrent.CompletableFuture<String> second = client.getSecret(
                        "vault://secret/records/item", "user", "second-key", scope);
                allowResponse.countDown();
                assertEquals("item-value", first.get(5, TimeUnit.SECONDS));
                assertEquals("item-value", second.get(5, TimeUnit.SECONDS));
                return tunnel();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GuacamoleException("Interrupted resolving secrets", e);
            }
            catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                throw new GuacamoleException("Unable to resolve secrets", e);
            }
        });
        assertEquals(2, secretRequestCount.get());
        connected.close();
    }

    /**
     * Verify a failed unrelated request does not fail a distinct cache key.
     *
     * @throws Exception
     *     If the second lookup does not complete.
     */
    @Test
    public void testDistinctNonLdapKeyRetriesAfterFailure() throws Exception {
        failFirstSecretRequest.set(true);
        final GuacamoleTunnel connected = HvConnectionScope.connect(() -> {
            try {
                final HvConnectionScope scope = HvConnectionScope.current();
                final java.util.concurrent.CompletableFuture<String> first = client.getSecret(
                        "vault://secret/records/item", "user", "first-key", scope);
                assertTrue(requestReceived.await(5, TimeUnit.SECONDS));
                final java.util.concurrent.CompletableFuture<String> second = client.getSecret(
                        "vault://secret/records/item", "user", "second-key", scope);
                allowResponse.countDown();
                assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
                assertEquals("item-value", second.get(5, TimeUnit.SECONDS));
                return tunnel();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GuacamoleException("Interrupted resolving secrets", e);
            }
            catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                throw new GuacamoleException("Unable to resolve secrets", e);
            }
        });
        assertEquals(2, secretRequestCount.get());
        connected.close();
    }

    /**
     * Verify concurrent connections own distinct checkouts.
     *
     * @throws Exception
     *     If connection setup or check-in fails.
     */
    @Test
    public void testConcurrentLdapConnections() throws Exception {
        useLdap();
        final ExecutorService executor = Executors.newFixedThreadPool(2);
        final CountDownLatch ready = new CountDownLatch(2);
        final AtomicReference<String> firstAccount = new AtomicReference<>();
        final AtomicReference<String> secondAccount = new AtomicReference<>();
        try {
            final java.util.concurrent.Future<GuacamoleTunnel> first = executor.submit(
                    () -> connectLdap(firstAccount, ready));
            final java.util.concurrent.Future<GuacamoleTunnel> second = executor.submit(
                    () -> connectLdap(secondAccount, ready));
            final GuacamoleTunnel firstTunnel = first.get(5, TimeUnit.SECONDS);
            final GuacamoleTunnel secondTunnel = second.get(5, TimeUnit.SECONDS);
            assertFalse(firstAccount.get().equals(secondAccount.get()));
            assertEquals(2, ldapCheckouts.get());
            assertEquals("60s", new ObjectMapper().readTree(checkoutRequest.get()).get("ttl").asText());

            firstTunnel.close();
            assertEquals(firstAccount.get(), checkedIn.poll(5, TimeUnit.SECONDS));
            assertTrue(secondTunnel.isOpen());
            assertTrue(checkedIn.isEmpty());
            secondTunnel.close();
            assertEquals(secondAccount.get(), checkedIn.poll(5, TimeUnit.SECONDS));
        }
        finally {
            executor.shutdownNow();
        }
    }

    /**
     * Verify the HashiCorp wrapper supplies its scope to base token injection.
     *
     * @throws Exception
     *     If token resolution or connection setup fails.
     */
    @Test
    public void testConnectionWrapperScopesMappedAndDynamicTokens() throws Exception {
        useLdap();
        final HvConfigurationService configuration = new HvConfigurationService();
        final HvClientProvider provider = new HvClientProvider(configuration,
                vaultInfo -> { throw new AssertionError("Unexpected client creation"); }) {
            @Override
            public HvClient getAppHvClient() {
                return null;
            }

            @Override
            public List<HvClient> getHvClients(final UserContext context,
                    final Connectable connectable) {
                return List.of(client);
            }
        };
        final HvSecretService service = new HvSecretService(provider);
        final User user = (User) Proxy.newProxyInstance(User.class.getClassLoader(),
                new Class<?>[] { User.class }, (proxy, method, args) -> {
                    if ("getIdentifier".equals(method.getName()))
                        return "guac-user";
                    throw new UnsupportedOperationException(method.getName());
                });
        final UserContext context = (UserContext) Proxy.newProxyInstance(
                UserContext.class.getClassLoader(), new Class<?>[] { UserContext.class },
                (proxy, method, args) -> {
                    if ("self".equals(method.getName()))
                        return user;
                    throw new UnsupportedOperationException(method.getName());
                });
        final GuacamoleConfiguration config = new GuacamoleConfiguration();
        config.setParameter("username", "connection-user");
        config.setParameter("password", "${vault://ldap/library/accounts/password}");
        final Connection underlying = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("getConfiguration".equals(method.getName()))
                        return config;
                    if ("connect".equals(method.getName()))
                        return tunnel();
                    throw new UnsupportedOperationException(method.getName());
                });
        final Connection injecting = new TokenInjectingConnection(underlying) {
            @Override
            protected void addTokens(final Map<String, String> tokens) throws GuacamoleException {
                try {
                    final java.util.concurrent.Future<String> mapped = service.getValue(
                            context, underlying, "vault://ldap/library/accounts/username");
                    final Map<String, java.util.concurrent.Future<String>> dynamic =
                            service.getTokens(context, underlying, config, new TokenFilter());
                    assertEquals("service-user-1", mapped.get(5, TimeUnit.SECONDS));
                    assertEquals("secret", dynamic.get("vault://ldap/library/accounts/password")
                            .get(5, TimeUnit.SECONDS));
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new GuacamoleException("Interrupted resolving tokens", e);
                }
                catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                    throw new GuacamoleException("Unable to resolve tokens", e);
                }
            }
        };

        final GuacamoleTunnel connected = new HvConnection(injecting).connect(null, Map.of());
        assertEquals(1, ldapCheckouts.get());
        assertTrue(checkedIn.isEmpty());
        connected.close();
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
    }

    /**
     * Verify a checkout remains shared throughout a long connection attempt.
     *
     * @throws Exception
     *     If token resolution fails.
     */
    @Test
    public void testCheckoutOutlivesGeneralCacheLifetime() throws Exception {
        useLdap();
        cacheLifetime.set(500);
        final GuacamoleTunnel connected = HvConnectionScope.connect(() -> {
            assertEquals("service-user-1", readLdap("username", "first-key"));
            try {
                Thread.sleep(700);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GuacamoleException("Interrupted waiting for cache expiry", e);
            }
            assertEquals("secret", readLdap("password", "second-key"));
            return tunnel();
        });
        assertEquals(1, ldapCheckouts.get());
        connected.close();
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
    }

    /**
     * Verify nested connections share one scope and clean up only on close.
     *
     * @throws Exception
     *     If connection setup fails.
     */
    @Test
    public void testNestedConnectionScopes() throws Exception {
        useLdap();
        final GuacamoleTunnel connected = HvConnectionScope.connect(() -> {
            final HvConnectionScope outer = HvConnectionScope.current();
            readLdap("username", "first-key");
            return HvConnectionScope.connect(() -> {
                assertTrue(outer == HvConnectionScope.current());
                assertEquals("secret", readLdap("password", "second-key"));
                return tunnel();
            });
        });
        assertEquals(1, ldapCheckouts.get());
        assertTrue(HvConnectionScope.current() == null);
        connected.close();
        connected.close();
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
        assertTrue(checkedIn.isEmpty());
    }

    /**
     * Verify connection-group wrappers establish a checkout scope.
     *
     * @throws Exception
     *     If connection setup fails.
     */
    @Test
    public void testConnectionGroupScopesCheckout() throws Exception {
        useLdap();
        final ConnectionGroup group = (ConnectionGroup) Proxy.newProxyInstance(
                ConnectionGroup.class.getClassLoader(), new Class<?>[] { ConnectionGroup.class },
                (proxy, method, args) -> {
                    if ("connect".equals(method.getName())) {
                        assertEquals("service-user-1", readLdap("username", "key"));
                        return tunnel();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        final GuacamoleTunnel connected = new HvConnectionGroup(group).connect(null, Map.of());
        connected.close();
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
    }

    /**
     * Verify a cached checkout is not reused after its granted TTL.
     *
     * @throws Exception
     *     If token resolution fails.
     */
    @Test
    public void testExpiredCheckoutIsNotReused() throws Exception {
        useLdap();
        ldapLeaseDuration.set(1);
        assertThrows(GuacamoleException.class, () -> HvConnectionScope.connect(() -> {
            assertEquals("service-user-1", readLdap("username", "first-key"));
            try {
                Thread.sleep(1100);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GuacamoleException("Interrupted waiting for lease expiry", e);
            }
            ldapLeaseDuration.set(30);
            readLdap("username", "second-key");
            return tunnel();
        }));
        assertEquals(1, ldapCheckouts.get());
        assertTrue(checkedIn.isEmpty());
    }

    /**
     * Verify a checkout is not returned when the tunnel fails to close.
     *
     * @throws Exception
     *     If the test fails.
     */
    @Test
    public void testFailedTunnelCloseDoesNotCheckIn() throws Exception {
        final AtomicBoolean checkedInAccount = new AtomicBoolean();
        final UUID id = UUID.randomUUID();
        final GuacamoleTunnel connected = HvConnectionScope.connect(() -> {
            HvConnectionScope.current().register(new HvConnectionScope.Checkout(
                    java.time.Instant.now().plusSeconds(30), () -> checkedInAccount.set(true)));
            return (GuacamoleTunnel) Proxy.newProxyInstance(GuacamoleTunnel.class.getClassLoader(),
                    new Class<?>[] { GuacamoleTunnel.class }, (proxy, method, args) -> {
                        if ("close".equals(method.getName()))
                            throw new GuacamoleException("close failed");
                        if ("getUUID".equals(method.getName()))
                            return id;
                        throw new UnsupportedOperationException(method.getName());
                    });
        });
        assertThrows(GuacamoleException.class, connected::close);
        assertFalse(checkedInAccount.get());
    }

    /**
     * Verify a nested tunnel is closed before a failed attempt is checked in.
     *
     * @throws Exception
     *     If the test fails.
     */
    @Test
    public void testFailedOuterConnectionClosesNestedTunnel() throws Exception {
        final GuacamoleTunnel nested = tunnel();
        final AtomicBoolean checkedInAccount = new AtomicBoolean();
        assertThrows(GuacamoleException.class, () -> HvConnectionScope.connect(() -> {
            HvConnectionScope.current().register(new HvConnectionScope.Checkout(
                    java.time.Instant.now().plusSeconds(30), () -> {
                        assertFalse(nested.isOpen());
                        checkedInAccount.set(true);
                    }));
            HvConnectionScope.connect(() -> nested);
            throw new GuacamoleException("outer connection failed");
        }));
        assertFalse(nested.isOpen());
        assertTrue(checkedInAccount.get());
    }

    /**
     * Verify a tunnel is closed if a lease expires during connection setup.
     *
     * @throws Exception
     *     If the test fails.
     */
    @Test
    public void testExpiredCheckoutClosesNewTunnel() throws Exception {
        final GuacamoleTunnel underlying = tunnel();
        assertThrows(GuacamoleException.class, () -> HvConnectionScope.connect(() -> {
            HvConnectionScope.current().register(new HvConnectionScope.Checkout(
                    java.time.Instant.now().minusSeconds(1), () -> {
                        throw new AssertionError("Expired checkout must not be checked in");
                    }));
            return underlying;
        }));
        assertFalse(underlying.isOpen());
    }

    /**
     * Verify failed setup releases its checkout.
     *
     * @throws Exception
     *     If the expected check-in is not received.
     */
    @Test
    public void testFailedConnectionReleasesCheckout() throws Exception {
        useLdap();
        assertThrows(GuacamoleException.class, () -> HvConnectionScope.connect(() -> {
            readLdap("username", "key");
            throw new GuacamoleException("Connection failed");
        }));
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
    }

    /**
     * Verify a checkout completing after a lookup timeout is checked in.
     *
     * @throws Exception
     *     If the timeout or check-in does not occur.
     */
    @Test
    public void testLateCheckoutIsReleased() throws Exception {
        useLdap();
        requestTimeout.set(1000);
        final CountDownLatch gate = new CountDownLatch(1);
        allowCheckout.set(gate);
        try {
            assertThrows(GuacamoleException.class, () -> HvConnectionScope.connect(() -> {
                readLdap("username", "key");
                return tunnel();
            }));
            assertTrue(checkoutReceived.await(5, TimeUnit.SECONDS));
        }
        finally {
            gate.countDown();
        }
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
    }

    /**
     * Verify a late failed lookup is released even when the attempt succeeds.
     *
     * @throws Exception
     *     If the timeout or check-in does not occur.
     */
    @Test
    public void testLateCheckoutAfterSuccessfulAttempt() throws Exception {
        useLdap();
        requestTimeout.set(1000);
        final CountDownLatch gate = new CountDownLatch(1);
        allowCheckout.set(gate);
        final GuacamoleTunnel connected;
        try {
            connected = HvConnectionScope.connect(() -> {
                assertThrows(GuacamoleException.class, () -> readLdap("username", "key"));
                return tunnel();
            });
        }
        finally {
            gate.countDown();
        }
        assertEquals("service-user-1", checkedIn.poll(5, TimeUnit.SECONDS));
        assertTrue(connected.isOpen());
        connected.close();
        assertTrue(checkedIn.isEmpty());
    }

    /**
     * Verify an unscoped checkout and invalid lease duration are rejected.
     *
     * @throws Exception
     *     If test setup fails.
     */
    @Test
    public void testInvalidLdapCheckout() throws Exception {
        useLdap();
        final ExecutionException unscoped = assertThrows(ExecutionException.class,
                () -> client.getSecret("vault://ldap/library/accounts/username", "user", "key", null)
                        .get(5, TimeUnit.SECONDS));
        assertTrue(unscoped.getCause().getMessage().contains("require a connection attempt"));
        assertEquals(0, ldapCheckouts.get());

        ldapLeaseDuration.set(0);
        final GuacamoleException invalid = assertThrows(GuacamoleException.class,
                () -> HvConnectionScope.connect(() -> {
                    readLdap("username", "key");
                    return tunnel();
                }));
        assertTrue(invalid.getCause().getMessage().contains("no positive lease duration"));
    }

    private void useLdap() {
        client.engine = new ObjectMapper().createObjectNode()
                .put("type", "ldap").put("path", "ldap/");
    }

    private GuacamoleTunnel connectLdap(final AtomicReference<String> account,
            final CountDownLatch ready) throws GuacamoleException {
        return HvConnectionScope.connect(() -> {
            account.set(readLdap("username", "first-key"));
            assertEquals("secret", readLdap("password", "second-key"));
            ready.countDown();
            try {
                if (!ready.await(5, TimeUnit.SECONDS))
                    throw new GuacamoleException("Other connection did not reach checkout");
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GuacamoleException("Interrupted waiting for connection", e);
            }
            return tunnel();
        });
    }

    private String readLdap(final String field, final String key) throws GuacamoleException {
        try {
            return client.getSecret("vault://ldap/library/accounts/" + field,
                    "user", key, HvConnectionScope.current()).get(5, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GuacamoleException("Interrupted retrieving LDAP secret", e);
        }
        catch (ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new GuacamoleException("LDAP lookup failed", e.getCause());
        }
    }

    private GuacamoleTunnel tunnel() {
        final AtomicBoolean open = new AtomicBoolean(true);
        final UUID id = UUID.randomUUID();
        return (GuacamoleTunnel) Proxy.newProxyInstance(GuacamoleTunnel.class.getClassLoader(),
                new Class<?>[] { GuacamoleTunnel.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "close": open.set(false); return null;
                        case "isOpen": return open.get();
                        case "getUUID": return id;
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static class TestHvClient extends HvClient {

        private boolean multipleEngines;
        private JsonNode engine = new ObjectMapper().createObjectNode()
                .put("type", "kv_1")
                .put("path", "secret/");

        TestHvClient(final VaultInfo vaultInfo,
                final HvConfigurationService configurationService)
                throws GuacamoleException {
            super(vaultInfo, configurationService);
        }

        @Override
        public JsonNode getSecretsEngine(final String path) {
            if (multipleEngines && path.startsWith("ssh/"))
                return new ObjectMapper().createObjectNode()
                        .put("type", "ssh").put("path", "ssh/");
            return engine;
        }

    }

}
