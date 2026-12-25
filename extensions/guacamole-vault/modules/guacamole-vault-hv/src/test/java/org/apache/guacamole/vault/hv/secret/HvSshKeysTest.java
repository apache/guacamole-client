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

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests generation of supported SSH key types and sizes.
 */
public class HvSshKeysTest {

    /**
     * Verify RSA keys are generated at the requested supported sizes.
     */
    @Test
    public void testRsaKeySizes() {
        assertRsaKeySize(2048);
        assertRsaKeySize(3072);
        assertRsaKeySize(4096);
    }

    /**
     * Verify EC keys use the requested supported NIST curves.
     */
    @Test
    public void testEcKeySizes() {
        assertEcCurve(256, "nistp256");
        assertEcCurve(384, "nistp384");
        assertEcCurve(521, "nistp521");
    }

    /**
     * Verify an Ed25519 request generates Ed25519, or the documented RSA fallback.
     */
    @Test
    public void testEd25519KeyGeneration() {
        final HvSshKeys keys = new HvSshKeys(HvSshKeys.ED25519, 0);
        final String keyType = keys.getPublic().split("\\s+")[0];

        assertTrue("Expected an Ed25519 key or the documented RSA fallback",
                "ssh-ed25519".equals(keyType) || "ssh-rsa".equals(keyType));

        if ("ssh-rsa".equals(keyType)) {
            assertEquals(4096, getRsaModulusBitLength(keys));
        }
    }

    private void assertRsaKeySize(final int expectedBits) {
        final HvSshKeys keys = new HvSshKeys(HvSshKeys.RSA, expectedBits);

        assertEquals("ssh-rsa", keys.getPublic().split("\\s+")[0]);
        assertEquals(expectedBits, getRsaModulusBitLength(keys));
    }

    private void assertEcCurve(final int keyBits, final String curve) {
        final HvSshKeys keys = new HvSshKeys(HvSshKeys.EC, keyBits);
        final String[] fields = keys.getPublic().split("\\s+");
        final ByteBuffer keyBlob = decodePublicKey(fields[1]);

        assertEquals("ecdsa-sha2-" + curve, fields[0]);
        assertEquals(fields[0], readSshString(keyBlob));
        assertEquals(curve, readSshString(keyBlob));
    }

    private int getRsaModulusBitLength(final HvSshKeys keys) {
        final String[] fields = keys.getPublic().split("\\s+");
        final ByteBuffer keyBlob = decodePublicKey(fields[1]);

        assertEquals("ssh-rsa", readSshString(keyBlob));
        readSshBytes(keyBlob);
        return new BigInteger(1, readSshBytes(keyBlob)).bitLength();
    }

    private ByteBuffer decodePublicKey(final String encodedKey) {
        return ByteBuffer.wrap(Base64.getDecoder().decode(encodedKey));
    }

    private String readSshString(final ByteBuffer buffer) {
        return new String(readSshBytes(buffer), StandardCharsets.UTF_8);
    }

    private byte[] readSshBytes(final ByteBuffer buffer) {
        final byte[] value = new byte[buffer.getInt()];
        buffer.get(value);
        return value;
    }

}
