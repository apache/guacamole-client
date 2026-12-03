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

package org.apache.guacamole.vault.hv.secret;

import org.apache.guacamole.GuacamoleException;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * Tests parsing and validation of Vault secret notations.
 */
public class HvClientVaultNotationTest {

    /**
     * Verify that path, secret, and query are parsed from a valid notation.
     *
     * @throws GuacamoleException
     *     If the valid notation is unexpectedly rejected.
     */
    @Test
    public void testParseNotation() throws GuacamoleException {
        final HvClient.VaultNotation notation = HvClient.parseNotation(
                "vault://ssh/sign/role/private_key?key_type=ec&key_bits=384");

        assertEquals("ssh/sign/role", notation.path);
        assertEquals("private_key", notation.secret);
        assertEquals("key_type=ec&key_bits=384", notation.query);
    }

    /**
     * Verify that malformed or incomplete notations are rejected.
     */
    @Test
    public void testRejectInvalidNotation() {
        final String[] invalidNotations = {
            null,
            "ssh/sign/role/private_key",
            "vault://private_key",
            "vault:///private_key",
            "vault://ssh/sign/role/",
            "vault://ssh?key_type=ec/private_key"
        };

        for (final String notation : invalidNotations) {
            assertThrows(GuacamoleException.class,
                    () -> HvClient.parseNotation(notation));
        }
    }

}
