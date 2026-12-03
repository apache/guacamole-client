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

import org.apache.guacamole.vault.hv.vault.TtlAwareSessionManager.TokenInfo;
import org.junit.Test;
import org.springframework.vault.VaultException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests parsing token TTL and renewal metadata.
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

}
