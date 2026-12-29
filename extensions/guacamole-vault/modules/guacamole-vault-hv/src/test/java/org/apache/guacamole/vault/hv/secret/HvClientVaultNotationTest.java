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

import java.util.Map;
import java.util.Set;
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

    /**
     * Verify dependent key sizes are validated against the selected type,
     * independently of query order.
     *
     * @throws GuacamoleException
     *     If parsing unexpectedly fails.
     */
    @Test
    public void testQueryParameters() throws GuacamoleException {
        assertEquals(Map.of("key_type", "ec", "key_bits", "384"),
                parseQuery("key_bits=384&key_type=ec", HvSshKeys.RSA));
        assertEquals(Map.of("key_type", "rsa", "key_bits", "2048"),
                parseQuery("key_type=rsa&key_bits=2048", HvSshKeys.EC));
        assertEquals(Map.of("key_type", "rsa"),
                parseQuery("key_type=rsa&key_bits=384", HvSshKeys.EC));
        assertEquals(Map.of("key_type", "ec"),
                parseQuery("key_type=ec&key_bits=4096", HvSshKeys.RSA));
        assertEquals(Map.of("key_type", "ec"),
                parseQuery("key_type=ec&key_bits=3072", HvSshKeys.RSA));
        assertEquals(Map.of("key_type", "ed25519"),
                parseQuery("key_type=ed25519&key_bits=256", HvSshKeys.EC));
        assertEquals(Map.of("key_type", "ec", "key_bits", "521"),
                parseQuery("key_type=ec&key_type=invalid&key_bits=521&key_bits=4096",
                        HvSshKeys.RSA));
        assertEquals(Map.of("key_type", "rsa", "key_bits", "4096"),
                parseQuery("key_type=ec&key_type=rsa&key_bits=4096", HvSshKeys.EC));
        for (final String bits : new String[] { "256", "384", "521" })
            assertEquals(Map.of("key_type", "ec", "key_bits", bits),
                    parseQuery("key_type=ec&key_bits=" + bits, HvSshKeys.RSA));
        for (final String bits : new String[] { "2048", "3072", "4096" })
            assertEquals(Map.of("key_type", "rsa", "key_bits", bits),
                    parseQuery("key_type=rsa&key_bits=" + bits, HvSshKeys.EC));
    }

    /**
     * Verify dependent parameters use the configured default when no valid
     * parent is supplied.
     *
     * @throws GuacamoleException
     *     If parsing unexpectedly fails.
     */
    @Test
    public void testQueryParameterDefaults() throws GuacamoleException {
        assertEquals(Map.of("key_bits", "384"), parseQuery("key_bits=384", HvSshKeys.EC));
        assertEquals(Map.of("key_bits", "3072"), parseQuery("key_bits=3072", HvSshKeys.RSA));
        assertEquals(Map.of(), parseQuery("key_bits=384", HvSshKeys.RSA));
        assertEquals(Map.of(), parseQuery("key_bits=2048", HvSshKeys.ED25519));
        assertEquals(Map.of("key_bits", "4096"),
                parseQuery("key_type=invalid&key_bits=4096", HvSshKeys.RSA));
        assertEquals(Map.of(), parseQuery("unknown=value&key_type=", HvSshKeys.EC));
        assertEquals(Map.of(), parseQuery(null, HvSshKeys.EC));
    }

    /**
     * Verify that the parser handles additional independent and dependent
     * parameter definitions without SSH-specific logic.
     *
     * @throws GuacamoleException
     *     If parsing unexpectedly fails.
     */
    @Test
    public void testGenericQueryParameters() throws GuacamoleException {
        final Map<String, Map<String, Map<String, Set<String>>>> parameters = Map.of(
                "mode", Map.of(
                        "one", Map.of("size", Set.of("small"), "color", Set.of("blue")),
                        "two", Map.of("size", Set.of("large"))),
                "format", Map.of("text", Map.of(), "binary", Map.of()));
        assertEquals(Map.of("mode", "one", "size", "small", "color", "blue", "format", "text"),
                HvClient.parseQueryParam("color=blue&format=text&size=small&mode=one",
                        parameters, Map.of()));
        assertEquals(Map.of("mode", "two", "size", "large", "format", "binary"),
                HvClient.parseQueryParam("mode=two&color=blue&size=large&format=binary",
                        parameters, Map.of()));
    }

    private Map<String, String> parseQuery(final String query, final String defaultType)
            throws GuacamoleException {
        return HvClient.parseQueryParam(query, HvClient.VAULT_QUERY_PARAMS,
                Map.of(HvSshKeys.VAULT_SSH_KEY_TYPE, () -> defaultType));
    }

}
