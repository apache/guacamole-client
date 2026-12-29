/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 with the License.  You may obtain a copy of the License at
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.auth.Connection;
import org.apache.guacamole.net.auth.ConnectionGroup;
import org.apache.guacamole.net.auth.Directory;
import org.apache.guacamole.net.auth.Identifiable;
import org.apache.guacamole.net.auth.User;
import org.apache.guacamole.net.auth.UserContext;
import org.apache.guacamole.vault.hv.HvAuthenticationProvider;
import org.apache.guacamole.vault.hv.conf.HvAttributeService;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.apache.guacamole.vault.hv.conf.VaultInfo;
import org.apache.guacamole.vault.hv.user.HvDirectory;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests Vault client selection from connection group ancestry.
 */
public class HvClientProviderTest {

    @After
    public void shutDownVaultClients() {
        HvClientProvider.shutdown();
    }

    /**
     * Verify authentication provider shutdown closes cached Vault clients.
     *
     * @throws GuacamoleException
     *     If the provider or Vault client cannot be created.
     */
    @Test
    public void testAuthenticationProviderShutdown() throws GuacamoleException {
        final HvAuthenticationProvider authProvider = new HvAuthenticationProvider();
        final AtomicInteger closes = new AtomicInteger();
        final Map<String, String> attributes = new HashMap<>();
        attributes.put(HvAttributeService.HV_URI_ATTRIBUTE, "https://vault.example");
        attributes.put(HvAttributeService.HV_TOKEN_ATTRIBUTE, "test-token");
        final ConnectionGroup group = createGroup(attributes, null);
        final UserContext userContext = createUserContext(createDirectory(
                Collections.singletonMap("group", group), new ArrayList<>()));
        final HvConfigurationService configurationService = createConfigurationService();
        final HvClientProvider provider = new HvClientProvider(
                configurationService, vaultInfo -> {
                    try {
                        return new TestHvClient(vaultInfo, configurationService) {
                            @Override
                            public void close() {
                                closes.incrementAndGet();
                                super.close();
                            }
                        };
                    }
                    catch (GuacamoleException e) {
                        throw new AssertionError("Could not create test Vault client", e);
                    }
                });

        assertNotNull(provider.getConnectionGroupHvClient(userContext, createConnection("group")));
        authProvider.shutdown();
        authProvider.shutdown();
        assertEquals(1, closes.get());
        assertThrows(GuacamoleException.class,
                () -> provider.getConnectionGroupHvClient(userContext, createConnection("group")));
    }

    /**
     * Verify that a group without a Vault URI does not stop parent traversal.
     *
     * @throws GuacamoleException
     *     If the provider cannot inspect the connection group hierarchy.
     */
    @Test
    public void testMissingChildUriContinuesToParent() throws GuacamoleException {
        final List<String> requestedGroups = new ArrayList<>();
        final ConnectionGroup child = createGroup(Collections.emptyMap(), "parent");
        final Map<String, String> parentAttributes = new HashMap<>();
        parentAttributes.put(HvAttributeService.HV_URI_ATTRIBUTE, "https://vault.example");
        final ConnectionGroup parent = createGroup(parentAttributes, null);

        final Directory<ConnectionGroup> underlyingDirectory = createDirectoryProxy(
                (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        final String identifier = (String) args[0];
                        requestedGroups.add(identifier);
                        if ("child".equals(identifier)) {
                            return child;
                        }
                        if ("parent".equals(identifier)) {
                            return parent;
                        }
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        final UserContext userContext = createUserContext(underlyingDirectory);

        final Connection connection = createProxy(
                Connection.class, (proxy, method, args) -> {
                    if ("getParentIdentifier".equals(method.getName())) {
                        return "child";
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        final HvConfigurationService configurationService = new HvConfigurationService();
        final HvClientProvider provider = new HvClientProvider(
                configurationService, vaultInfo -> {
                    throw new AssertionError("Invalid VaultInfo must not create a client");
                });

        assertNull(provider.getConnectionGroupHvClient(userContext, connection));
        assertTrue("Expected traversal to request the parent group",
                requestedGroups.contains("parent"));
    }

    /**
     * Verify traversal stops when a group cycle is encountered.
     *
     * @throws GuacamoleException
     *     If the provider cannot inspect the connection group hierarchy.
     */
    @Test
    public void testParentCycleTerminatesTraversal() throws GuacamoleException {
        final List<String> requestedGroups = new ArrayList<>();
        final Map<String, ConnectionGroup> groups = new HashMap<>();
        groups.put("group-a", createGroup(Collections.emptyMap(), "group-b"));
        groups.put("group-b", createGroup(Collections.emptyMap(), "group-a"));

        final Directory<ConnectionGroup> underlyingDirectory = createDirectory(
                groups, requestedGroups);
        final UserContext userContext = createUserContext(underlyingDirectory);
        final Connection connection = createConnection("group-a");
        final HvClientProvider provider = new HvClientProvider(
                createConfigurationService(), vaultInfo -> {
                    throw new AssertionError("A cycle without Vault settings must not create a client");
                });

        assertNull(provider.getConnectionGroupHvClient(userContext, connection));
        assertEquals(Arrays.asList("group-a", "group-b"), requestedGroups);
    }

    /**
     * Verify the nearest configured group is selected instead of its parent.
     *
     * @throws GuacamoleException
     *     If the provider cannot inspect the connection group hierarchy.
     */
    @Test
    public void testNearestConfiguredGroupTakesPrecedence() throws GuacamoleException {
        final List<String> requestedGroups = new ArrayList<>();
        final List<VaultInfo> createdVaultInfos = new ArrayList<>();

        final Map<String, String> childAttributes = new HashMap<>();
        childAttributes.put(HvAttributeService.HV_URI_ATTRIBUTE, "https://child.example");
        childAttributes.put(HvAttributeService.HV_TOKEN_ATTRIBUTE, "child-token");
        final Map<String, String> parentAttributes = new HashMap<>();
        parentAttributes.put(HvAttributeService.HV_URI_ATTRIBUTE, "https://parent.example");
        parentAttributes.put(HvAttributeService.HV_TOKEN_ATTRIBUTE, "parent-token");

        final Map<String, ConnectionGroup> groups = new HashMap<>();
        groups.put("child", createGroup(childAttributes, "parent"));
        groups.put("parent", createGroup(parentAttributes, null));

        final Directory<ConnectionGroup> underlyingDirectory = createDirectory(
                groups, requestedGroups);
        final UserContext userContext = createUserContext(underlyingDirectory);
        final Connection connection = createConnection("child");
        final HvConfigurationService configurationService = createConfigurationService();
        final HvClientProvider provider = new HvClientProvider(configurationService,
                vaultInfo -> {
                    createdVaultInfos.add(vaultInfo);
                    try {
                        return new TestHvClient(vaultInfo, configurationService);
                    }
                    catch (GuacamoleException e) {
                        throw new AssertionError("Could not create test Vault client", e);
                    }
                });

        assertNotNull(provider.getConnectionGroupHvClient(userContext, connection));
        assertEquals(Arrays.asList("child"), requestedGroups);
        assertEquals(1, createdVaultInfos.size());
        assertEquals(URI.create("https://child.example"),
                createdVaultInfos.get(0).getVaultUri());
    }

    /**
     * Verify user Vault configuration is rejected when disabled globally.
     *
     * @throws GuacamoleException
     *     If the provider cannot inspect the configuration.
     */
    @Test
    public void testUserVaultConfigRequiresGlobalOptIn() throws GuacamoleException {
        final Map<String, String> connectableAttributes = new HashMap<>();
        connectableAttributes.put(HvAttributeService.HV_USER_CONFIG_ENABLED_ATTRIBUTE,
                HvAttributeService.TRUTH_VALUE);
        final ConnectionGroup connectable = createGroup(connectableAttributes, null);
        final HvClientProvider provider = new HvClientProvider(
                createConfigurationService(false), vaultInfo -> {
                    throw new AssertionError("Disabled user configuration must not create a client");
                });

        assertNull(provider.getUserHvClient(null, connectable));
    }

    /**
     * Verify user Vault configuration is rejected unless enabled for the connectable.
     *
     * @throws GuacamoleException
     *     If the provider cannot inspect the configuration.
     */
    @Test
    public void testUserVaultConfigRequiresConnectableOptIn() throws GuacamoleException {
        final ConnectionGroup connectable = createGroup(Collections.emptyMap(), null);
        final HvClientProvider provider = new HvClientProvider(
                createConfigurationService(true), vaultInfo -> {
                    throw new AssertionError("Connectable without opt-in must not create a client");
                });

        assertNull(provider.getUserHvClient(null, connectable));
    }

    /**
     * Verify user Vault settings are loaded when both opt-in gates are enabled.
     *
     * @throws GuacamoleException
     *     If the provider cannot inspect the configuration.
     */
    @Test
    public void testUserVaultConfigLoadsWhenBothOptInsAreEnabled()
            throws GuacamoleException {
        final Map<String, String> connectableAttributes = new HashMap<>();
        connectableAttributes.put(HvAttributeService.HV_USER_CONFIG_ENABLED_ATTRIBUTE,
                HvAttributeService.TRUTH_VALUE);
        final ConnectionGroup connectable = createGroup(connectableAttributes, null);

        final Map<String, String> userAttributes = new HashMap<>();
        userAttributes.put(HvAttributeService.HV_URI_ATTRIBUTE, "https://user.example");
        userAttributes.put(HvAttributeService.HV_TOKEN_ATTRIBUTE, "user-token");
        final User user = createProxy(User.class, (proxy, method, args) -> {
            if ("getIdentifier".equals(method.getName())) {
                return "test-user";
            }
            if ("getAttributes".equals(method.getName())) {
                return userAttributes;
            }
            throw new UnsupportedOperationException(method.getName());
        });

        final Directory<User> underlyingUserDirectory = createDirectoryProxy(
                (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        assertEquals("test-user", args[0]);
                        return user;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        final HvDirectory<User> userDirectory = new HvDirectory<User>(underlyingUserDirectory) {
            @Override
            protected User wrap(final User underlyingUser) {
                return underlyingUser;
            }
        };
        final UserContext userContext = createProxy(UserContext.class, (proxy, method, args) -> {
            if ("self".equals(method.getName())) {
                return user;
            }
            if ("getUserDirectory".equals(method.getName())) {
                return userDirectory;
            }
            throw new UnsupportedOperationException(method.getName());
        });

        final List<VaultInfo> createdVaultInfos = new ArrayList<>();
        final HvConfigurationService configurationService = createConfigurationService(true);
        final HvClientProvider provider = new HvClientProvider(configurationService,
                vaultInfo -> {
                    createdVaultInfos.add(vaultInfo);
                    try {
                        return new TestHvClient(vaultInfo, configurationService);
                    }
                    catch (GuacamoleException e) {
                        throw new AssertionError("Could not create test Vault client", e);
                    }
                });

        assertNotNull(provider.getUserHvClient(userContext, connectable));
        assertEquals(1, createdVaultInfos.size());
        assertEquals(URI.create("https://user.example"),
                createdVaultInfos.get(0).getVaultUri());
    }

    private UserContext createUserContext(
            final Directory<ConnectionGroup> underlyingDirectory) {
        final HvDirectory<ConnectionGroup> connectionGroupDirectory =
                new HvDirectory<ConnectionGroup>(underlyingDirectory) {
                    @Override
                    protected ConnectionGroup wrap(final ConnectionGroup group) {
                        return group;
                    }
                };

        return createProxy(UserContext.class, (proxy, method, args) -> {
            if ("getConnectionGroupDirectory".equals(method.getName())) {
                return connectionGroupDirectory;
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private Directory<ConnectionGroup> createDirectory(
            final Map<String, ConnectionGroup> groups, final List<String> requestedGroups) {
        return createDirectoryProxy((proxy, method, args) -> {
            if ("get".equals(method.getName())) {
                final String identifier = (String) args[0];
                requestedGroups.add(identifier);
                return groups.get(identifier);
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private Connection createConnection(final String parentIdentifier) {
        return createProxy(Connection.class, (proxy, method, args) -> {
            if ("getParentIdentifier".equals(method.getName())) {
                return parentIdentifier;
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private ConnectionGroup createGroup(final Map<String, String> attributes,
            final String parentIdentifier) {
        return createProxy(ConnectionGroup.class, (proxy, method, args) -> {
            if ("getAttributes".equals(method.getName())) {
                return attributes;
            }
            if ("getParentIdentifier".equals(method.getName())) {
                return parentIdentifier;
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private HvConfigurationService createConfigurationService() {
        return createConfigurationService(false);
    }

    private HvConfigurationService createConfigurationService(
            final boolean allowUserConfig) {
        return new HvConfigurationService() {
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
            public boolean allowUserConfig() {
                return allowUserConfig;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private <T extends Identifiable> Directory<T> createDirectoryProxy(
            final InvocationHandler handler) {
        return (Directory<T>) Proxy.newProxyInstance(
                Directory.class.getClassLoader(), new Class<?>[] { Directory.class }, handler);
    }

    private <T> T createProxy(final Class<T> type, final InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private static class TestHvClient extends HvClient {

        TestHvClient(final VaultInfo vaultInfo,
                final HvConfigurationService configurationService) throws GuacamoleException {
            super(vaultInfo, configurationService);
        }

    }

}
