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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.vault.VaultException;
import org.springframework.vault.support.VaultToken;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * Tests security checks for Vault token sink files.
 */
public class FileTokenAuthenticationTest {

    /**
     * Verify that an owner-only token file is accepted.
     *
     * @throws IOException
     *     If the temporary file cannot be created or configured.
     */
    @Test
    public void testAcceptsOwnerOnlyFile() throws IOException {
        final Path tokenFile = createPosixTokenFile(EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));

        try {
            assertEquals("s.test-token", new FileTokenAuthentication(
                    tokenFile.toString()).login().getToken());
        }
        finally {
            Files.deleteIfExists(tokenFile);
        }
    }

    /**
     * Verify that a group-readable token file is rejected.
     *
     * @throws IOException
     *     If the temporary file cannot be created or configured.
     */
    @Test
    public void testRejectsGroupReadableFile() throws IOException {
        final Path tokenFile = createPosixTokenFile(EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ));

        try {
            assertThrows(VaultException.class,
                    () -> new FileTokenAuthentication(tokenFile.toString()).login());
        }
        finally {
            Files.deleteIfExists(tokenFile);
        }
    }

    /**
     * Verify that a world-writable token file is rejected.
     *
     * @throws IOException
     *     If the temporary file cannot be created or configured.
     */
    @Test
    public void testRejectsWorldWritableFile() throws IOException {
        final Path tokenFile = createPosixTokenFile(EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OTHERS_WRITE));

        try {
            assertThrows(VaultException.class,
                    () -> new FileTokenAuthentication(tokenFile.toString()).login());
        }
        finally {
            Files.deleteIfExists(tokenFile);
        }
    }

    /**
     * Verify that an empty token sink is rejected.
     *
     * @throws IOException
     *     If the temporary file cannot be created or configured.
     */
    @Test
    public void testRejectsEmptyToken() throws IOException {
        final Path tokenFile = createPosixTokenFile(EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));

        try {
            Files.write(tokenFile, new byte[0]);
            assertThrows(VaultException.class,
                    () -> new FileTokenAuthentication(tokenFile.toString()).login());
        }
        finally {
            Files.deleteIfExists(tokenFile);
        }
    }

    /**
     * Verify that a symbolic link is rejected.
     *
     * @throws IOException
     *     If a link cannot be created or cleaned up.
     */
    @Test
    public void testRejectsSymbolicLink() throws IOException {
        final Path directory = Files.createTempDirectory("vault-token-test");
        final Path target = directory.resolve("target");
        final Path link = directory.resolve("link");

        try {
            Files.write(target, "s.test-token".getBytes(StandardCharsets.UTF_8));
            try {
                Files.createSymbolicLink(link, target);
            }
            catch (UnsupportedOperationException | SecurityException e) {
                Assume.assumeNoException(e);
            }
            catch (IOException e) {
                Assume.assumeNoException(e);
            }

            assertThrows(VaultException.class,
                    () -> new FileTokenAuthentication(link.toString()).login());
        }
        finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(target);
            Files.deleteIfExists(directory);
        }
    }

    private Path createPosixTokenFile(final Set<PosixFilePermission> permissions)
            throws IOException {
        final Path temporaryDirectory = Path.of(System.getProperty("java.io.tmpdir"));
        Assume.assumeTrue("POSIX file permissions are not supported",
                Files.getFileStore(temporaryDirectory).supportsFileAttributeView("posix"));

        final Path tokenFile = Files.createTempFile("vault-token-test", ".txt");
        Files.write(tokenFile, "s.test-token".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(tokenFile, permissions);
        return tokenFile;
    }

}
