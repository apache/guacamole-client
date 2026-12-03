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
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.auth.Connection;
import org.apache.guacamole.net.auth.ConnectionGroup;
import org.apache.guacamole.net.auth.Directory;
import org.apache.guacamole.net.auth.UserContext;
import org.apache.guacamole.vault.hv.conf.HvAttributeService;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService.VaultInfo;
import org.apache.guacamole.vault.hv.user.HvDirectory;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
                        return new TestHvClient(vaultInfo);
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
        };
    }

    @SuppressWarnings("unchecked")
    private Directory<ConnectionGroup> createDirectoryProxy(final InvocationHandler handler) {
        return (Directory<ConnectionGroup>) Proxy.newProxyInstance(
                Directory.class.getClassLoader(), new Class<?>[] { Directory.class }, handler);
    }

    private <T> T createProxy(final Class<T> type, final InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private static class TestHvClient extends HvClient {

        TestHvClient(final VaultInfo vaultInfo) throws GuacamoleException {
            super(vaultInfo);
        }

    }

}
