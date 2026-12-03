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
import java.util.ArrayList;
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
import org.apache.guacamole.vault.hv.user.HvDirectory;
import org.junit.Test;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests Vault client selection from connection group ancestry.
 */
public class HvClientProviderTest {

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

        final HvDirectory<ConnectionGroup> connectionGroupDirectory =
                new HvDirectory<ConnectionGroup>(underlyingDirectory) {
                    @Override
                    protected ConnectionGroup wrap(final ConnectionGroup group) {
                        return group;
                    }
                };

        final UserContext userContext = createProxy(
                UserContext.class, (proxy, method, args) -> {
                    if ("getConnectionGroupDirectory".equals(method.getName())) {
                        return connectionGroupDirectory;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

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

    @SuppressWarnings("unchecked")
    private Directory<ConnectionGroup> createDirectoryProxy(final InvocationHandler handler) {
        return (Directory<ConnectionGroup>) Proxy.newProxyInstance(
                Directory.class.getClassLoader(), new Class<?>[] { Directory.class }, handler);
    }

    private <T> T createProxy(final Class<T> type, final InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] { type }, handler));
    }

}
