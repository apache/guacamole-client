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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.ClientAuthentication;
import org.springframework.vault.support.VaultToken;

/**
 * A Spring Vault {@link ClientAuthentication} implementation that reads
 * authentication tokens from Vault Agent sink files.
 */
public final class FileTokenAuthentication implements ClientAuthentication {

    /**
     * Permissions that would allow other users to access the token sink.
     */
    private static final Set<PosixFilePermission> FORBIDDEN_PERMISSIONS =
            Collections.unmodifiableSet(EnumSet.of(
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_WRITE,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_WRITE,
                    PosixFilePermission.OTHERS_EXECUTE));

    /**
     * The path to the file containing the token
     */
    private final Path tokenPath;

    /**
     * An instantiator for a Token Authentication class where the token
     * is reread from a file on renewal requests. This allows integration
     * with a VaultAgent for complex authentication methods
     *
     * @param tokenPath
     *     A path to a readable file containing the token
     */
    public FileTokenAuthentication(final String tokenPath) {
        this.tokenPath = Path.of(tokenPath);
    }

    /**
     * Returns the current token.
     *
     * @return
     *     The current Vault token.
     */
    @Override
    public VaultToken login() {
        if (Files.isSymbolicLink(tokenPath)) {
            throw new VaultException("Refusing to use symbolic link for token sink file: " + tokenPath);
        }

        if (!Files.isRegularFile(tokenPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new VaultException("Token sink path must be a regular file: " + tokenPath);
        }

        try {
            final Set<PosixFilePermission> permissions =
                    Files.getPosixFilePermissions(tokenPath, LinkOption.NOFOLLOW_LINKS);

            if (!permissions.contains(PosixFilePermission.OWNER_READ)
                    || !Collections.disjoint(permissions, FORBIDDEN_PERMISSIONS)) {
                throw new VaultException(
                        "Token sink file must be readable only by its owner: " + tokenPath);
            }

            try (InputStream input = Files.newInputStream(tokenPath,
                    StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                final String token = new String(input.readAllBytes(), StandardCharsets.UTF_8).trim();
                if (token.isEmpty()) {
                    throw new VaultException("Token sink file is empty: " + tokenPath);
                }

                return VaultToken.of(token);
            }
        } catch (IOException e) {
            throw new VaultException("Cannot read or inspect Vault token sink: " + tokenPath, e);
        }
        catch (UnsupportedOperationException e) {
            throw new VaultException(
                    "Cannot verify permissions for Vault token sink: " + tokenPath, e);
        }
    }
}
