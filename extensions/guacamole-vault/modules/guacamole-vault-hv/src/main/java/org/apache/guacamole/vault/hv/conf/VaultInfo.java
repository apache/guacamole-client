/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.guacamole.vault.hv.conf;

import java.net.URI;
import java.util.Objects;
import org.apache.guacamole.GuacamoleException;

/**
 * Connection and authentication settings associated with a Vault client.
 */
public class VaultInfo {

    /**
     * The Vault server URI.
     */
    private final URI uri;

    /**
     * The Vault authentication token.
     */
    private final String token;

    /**
     * The Vault authentication username.
     */
    private final String username;

    /**
     * The Vault authentication password.
     */
    public final String password;

    /**
     * Creates a container for Vault-specific connection and authentication.
     *
     * @param uri
     *     The Vault server URI.
     *
     * @param token
     *     The authentication token, or {@code null} if username/password
     *     authentication is used.
     *
     * @param username
     *     The authentication username, or {@code null} if token
     *     authentication is used.
     *
     * @param password
     *     The authentication password, or {@code null} if token
     *     authentication is used.
     */
    public VaultInfo(final URI uri, final String token, final String username,
            final String password) {
        this.uri = uri;
        this.token = token;
        this.username = username;
        this.password = password;
    }

    /**
     * Returns the URI of the HashiCorp Vault or OpenBao server to use.
     *
     * @return
     *     The server URI.
     */
    public URI getVaultUri() throws GuacamoleException {
        return uri;
    }

    /**
     * Returns the authentication token used to access the Vault.
     *
     * @return
     *     The authentication token.
     */
    public String getVaultToken() throws GuacamoleException {
        return token;
    }

    /**
     * Returns the authentication username used to access the Vault.
     *
     * @return
     *     The authentication username.
     */
    public String getVaultUsername() throws GuacamoleException {
        return username;
    }

    /**
     * Returns the authentication password used to access the Vault.
     *
     * @return
     *     The authentication password.
     */
    public String getVaultPassword() throws GuacamoleException {
        return password;
    }

    @Override
    public boolean equals(final Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }

        final VaultInfo that = (VaultInfo) object;
        if (token == null || token.isBlank()) {
            return Objects.equals(uri, that.uri) &&
                    Objects.equals(username, that.username) &&
                    Objects.equals(password, that.password);
        }
        else {
            return Objects.equals(uri, that.uri) &&
                    Objects.equals(token, that.token);
        }
    }

    @Override
    public int hashCode() {
        if (token == null || token.isBlank()) {
            return Objects.hash(uri, username, password);
        }
        else {
            return Objects.hash(uri, token);
        }
    }

    /**
     * Returns whether the connection or authentication settings are invalid.
     *
     * @return
     *     {@code true} if the URI is missing or neither a token nor a username
     *     and password are configured.
     */
    public boolean isVaultInfoInvalid() {
        return uri == null || uri.toString().isBlank() ||
            ((token == null || token.isBlank()) &&
            (username == null || username.isBlank() ||
             password == null || password.isBlank()));
    }

}
