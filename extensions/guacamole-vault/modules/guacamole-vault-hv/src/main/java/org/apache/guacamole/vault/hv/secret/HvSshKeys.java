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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.GeneralSecurityException;
import java.security.spec.ECGenParameterSpec;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A class that uses Apache MINA SSHD to generate temporary SSH keys and
 * corresponding public keys. It supports RSA, ECDSA, and ED25519 keys.
 */
public class HvSshKeys {
    /**
     * The value of {@code vault-ssh-type} to use for RSA certificates.
     */
    public static final String RSA = "rsa";

    /**
     * The value of {@code vault-ssh-type} to use for ED25519 certificates.
     */
    public static final String ED25519 = "ed25519";

    /**
     * The value of {@code vault-ssh-type} to use for EC (ECDSA with a NIST
     * P-256, P-384, or P-521 curve) certificates.
     */
    public static final String EC = "ec";

    /**
     * A token query parameter that modifies the SSH key type.
     */
    public static final String VAULT_SSH_KEY_TYPE = "key_type";

    /**
     * A token query parameter that modifies the SSH key size.
     */
    public static final String VAULT_SSH_KEY_BITS = "key_bits";

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(HvSshKeys.class);

    /**
     * The OpenSSH-encoded private SSH key.
     */
    private final String privateSsh;

    /**
     * The OpenSSH-encoded public SSH key.
     */
    public final String publicSsh;

    /**
     * Creates SSH keys using the configured default type and size.
     */
    public HvSshKeys() {
        this(HvConfigurationService.DEFAULT_SSH_TYPE, 0);
    }

    /**
     * Creates SSH keys of the specified type and size.
     *
     * @param type
     *     The SSH key type to generate: {@code rsa}, {@code ec}, or
     *     {@code ed25519}.
     *
     * @param keyBits
     *     The key size in bits. This parameter applies to RSA and EC keys.
     *
     * @throws IllegalArgumentException
     *     If the key type is not supported.
     *
     * @throws IllegalStateException
     *     If key generation or serialization fails.
     */
    public HvSshKeys(final String type, final int keyBits) {
        final KeyPair keyPair;

        if (RSA.equals(type)) {
            keyPair = generateRsa(keyBits);
        }
        else if (ED25519.equals(type)) {
            keyPair = generateEd25519WithFallback();
        }
        else if (EC.equals(type)) {
            keyPair = generateECWithFallback(keyBits);
        }
        else {
            throw new IllegalArgumentException("Unrecognized SSH encryption : "+ type);
        }

        try {
            this.publicSsh = PublicKeyEntry.toString(keyPair.getPublic());
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            final OpenSSHKeyPairResourceWriter writer =
                    new OpenSSHKeyPairResourceWriter();
            writer.writePrivateKey(keyPair, null, null, baos);
            this.privateSsh =
                    baos.toString(StandardCharsets.UTF_8);
        }
        catch (IOException | GeneralSecurityException | IllegalStateException e) {
            throw new IllegalStateException("Failed to serialize SSH keypair", e);
        }
    }

    /**
     * Generate a ed25519 key-pair
     *
     * @return
     *      A java.security.KeyPair containing the ed25519 key pair or RSA if failure
     */
    private KeyPair generateEd25519WithFallback() {
        KeyPair keyPair;
        try {
            final KeyPairGenerator keyPairGenerator = SecurityUtils.getKeyPairGenerator("EdDSA");
            keyPair = keyPairGenerator.generateKeyPair();
        }
        catch (GeneralSecurityException e) {
            logger.warn("Ed25519 not available via SSHD EdDSA. Falling back to RSA : {}", e.getMessage());
            keyPair = generateRsa(4096);
        }

        return keyPair;
    }

    /**
     * Generate a ec256 (NIST P-256 curve) key-pair
     *
     * @return
     *      A java.security.KeyPair containing the ec256 key pair or RSA if failure
     */
    private KeyPair generateECWithFallback(final int keyBits) {
        KeyPair keyPair;
        try {
            final KeyPairGenerator keyPairGenerator = SecurityUtils.getKeyPairGenerator("EC");

            final ECGenParameterSpec ecSpec;
            if (keyBits == 384)
                // EC384 = secp384r1 (aka NIST P-384)
                ecSpec = new ECGenParameterSpec("secp384r1");
            else if (keyBits == 521)
                // EC521 = secp521r1 (aka NIST P-521)
                ecSpec = new ECGenParameterSpec("secp521r1");
            else
                // EC256 = secp256r1 (aka NIST P-256)
                ecSpec = new ECGenParameterSpec("secp256r1");

            keyPairGenerator.initialize(ecSpec);

            keyPair = keyPairGenerator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            logger.warn("EC not available via SSHD ECDSA (NIST P-256, P-384 or P-521). Falling back to RSA : {}", e.getMessage());
            keyPair = generateRsa(4096);
        }

        return keyPair;
    }

    /**
     * Generate an RSA key-pair, defaulting to 4096 bits for unsupported sizes.
     *
     * @param keyBits
     *      The requested key size in bits.
     *
     * @return
     *      A java.security.KeyPair containing the RSA key pair
     *
     * @throws IllegalStateException
     *      If the RSA key could not be returned
     */
    private KeyPair generateRsa(final int keyBits) {
        try {
            final KeyPairGenerator keyPairGenerator =
                    SecurityUtils.getKeyPairGenerator("RSA");
            keyPairGenerator.initialize(keyBits == 2048 || keyBits == 3072 ? keyBits : 4096);
            return keyPairGenerator.generateKeyPair();
        }
        catch (GeneralSecurityException e) {
            logger.debug("Failed to generate RSA SSH keypair", e);
            throw new IllegalStateException("Failed to generate RSA SSH keypair: " + e.getMessage());
        }
    }

    /**
     * Returns the generated SSH public certificate
     *
     * @return
     *     The public key in OpenSSH format.
     */
     public String getPublic() {
         return publicSsh;
     }

    /**
     * Returns the generated SSH private key
     *
     * @return
     *     The private key in OpenSSH format.
     */
     public String getPrivate() {
         return privateSsh;
     }
}
