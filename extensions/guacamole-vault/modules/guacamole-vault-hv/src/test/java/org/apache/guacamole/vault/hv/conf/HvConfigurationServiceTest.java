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

package org.apache.guacamole.vault.hv.conf;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService.VaultInfo;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

/**
 * Tests identity semantics for Vault configurations.
 */
public class HvConfigurationServiceTest {

    /**
     * Verify token-authenticated configurations are identified by URI and token.
     */
    @Test
    public void testTokenConfigurationIdentity() {
        final URI uri = URI.create("https://vault.example");
        final VaultInfo first = new HvConfigurationService().new VaultInfo(
                uri, "token-one", "ignored-user", "ignored-password");
        final VaultInfo equivalent = new HvConfigurationService().new VaultInfo(
                uri, "token-one", "different-user", "different-password");
        final VaultInfo differentToken = new HvConfigurationService().new VaultInfo(
                uri, "token-two", null, null);
        final VaultInfo differentUri = new HvConfigurationService().new VaultInfo(
                URI.create("https://other.example"), "token-one", null, null);

        assertEquals(first, equivalent);
        assertEquals(first.hashCode(), equivalent.hashCode());
        assertNotEquals(first, differentToken);
        assertNotEquals(first, differentUri);

        final Map<VaultInfo, String> clientCache = new HashMap<>();
        clientCache.put(first, "cached-client");
        assertEquals("cached-client", clientCache.get(equivalent));
    }

    /**
     * Verify username/password configurations are identified by URI and credentials.
     */
    @Test
    public void testUsernamePasswordConfigurationIdentity() {
        final URI uri = URI.create("https://vault.example");
        final VaultInfo withoutToken = new HvConfigurationService().new VaultInfo(
                uri, null, "service-user", "service-password");
        final VaultInfo withBlankToken = new HvConfigurationService().new VaultInfo(
                uri, " ", "service-user", "service-password");
        final VaultInfo differentUser = new HvConfigurationService().new VaultInfo(
                uri, null, "other-user", "service-password");
        final VaultInfo differentPassword = new HvConfigurationService().new VaultInfo(
                uri, null, "service-user", "other-password");
        final VaultInfo differentUri = new HvConfigurationService().new VaultInfo(
                URI.create("https://other.example"), null,
                "service-user", "service-password");

        assertEquals(withoutToken, withBlankToken);
        assertEquals(withoutToken.hashCode(), withBlankToken.hashCode());
        assertNotEquals(withoutToken, differentUser);
        assertNotEquals(withoutToken, differentPassword);
        assertNotEquals(withoutToken, differentUri);
    }

}
