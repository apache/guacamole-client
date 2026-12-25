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

package org.apache.guacamole.vault.hv.conf;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.net.URI;
import java.util.Objects;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.environment.Environment;
import org.apache.guacamole.properties.BooleanGuacamoleProperty;
import org.apache.guacamole.properties.IntegerGuacamoleProperty;
import org.apache.guacamole.properties.StringGuacamoleProperty;
import org.apache.guacamole.properties.URIGuacamoleProperty;
import org.apache.guacamole.vault.conf.VaultConfigurationService;
import org.apache.guacamole.vault.hv.secret.HvSshKeys;

/**
 * Service class for retrieving configuration information for OpenBao or
 * HashiCorp Vault.
 */
@Singleton
public class HvConfigurationService extends VaultConfigurationService {

    /**
     * The default cache lifetime in milliseconds.
     */
    public static final int DEFAULT_CACHE_LIFETIME = 5000;

    /**
     * The default request timeout in milliseconds.
     */
    public static final int DEFAULT_REQUEST_TIMEOUT = 5000;

    /**
     * The default connection timeout in milliseconds.
     */
    public static final int DEFAULT_CONNECTION_TIMEOUT = 10_000;

    /**
     * The default validity period of generated SSH certificates, in seconds.
     */
    public static final int DEFAULT_SSH_CONNECTION_TIMEOUT = 1800;

    /**
     * The default requested LDAP service account checkout lifetime, in seconds.
     */
    public static final int DEFAULT_LDAP_SERVICE_TTL = 7200;

    /**
     * The default Vault token renewal delay in milliseconds. Expiring tokens
     * will be renewed at least this long before expiration.
     */
    public static final int DEFAULT_TOKEN_RENEWAL_DELAY = 10_000;

    /**
     * The default ssh certificate type.
     */
    public static final String DEFAULT_SSH_TYPE = HvSshKeys.ED25519;

    /**
     * The default of whether to accept user configurations or not.
     */
    public static final Boolean DEFAULT_ALLOW_USER_CONFIG = false;

    /**
     * The name of the file containing the YAML mapping of connection
     * parameter tokens to secrets within HashiCorp Vault.
     */
    private static final String TOKEN_MAPPING_FILENAME = "vault-token-mapping.yml";

    /**
     * The name of the properties file containing Guacamole configuration
     * properties whose values are the names of corresponding secrets within
     * HashiCorp Vault.
     */
    private static final String PROPERTIES_FILENAME = "guacamole.properties.vlt";

    /**
     * The URI of the HashiCorp Vault or OpenBao server to use.
     */
    private static final URIGuacamoleProperty VAULT_URI =
            new URIGuacamoleProperty() {

        @Override
        public String getName() { return "vault-uri"; }
    };

    /**
     * The authentication token to use to access the vault.
     */
    private static final StringGuacamoleProperty VAULT_TOKEN =
            new StringGuacamoleProperty() {

        @Override
        public String getName() { return "vault-token"; }
    };

    /**
     * The authentication username to use to access the Vault in place of a token.
     */
    private static final StringGuacamoleProperty VAULT_USERNAME =
            new StringGuacamoleProperty() {

        @Override
        public String getName() { return "vault-username"; }
    };

    /**
     * The authentication password to use to access the Vault in place of a token.
     */
    private static final StringGuacamoleProperty VAULT_PASSWORD =
            new StringGuacamoleProperty() {

        @Override
        public String getName() { return "vault-password"; }
    };

    /**
     * The maximum time that the cached data is considered valid in ms.
     */
    private static final IntegerGuacamoleProperty VAULT_CACHE_LIFETIME =
            new IntegerGuacamoleProperty() {

        @Override
        public String getName() { return "vault-cache-lifetime"; }
    };

    /**
     * The maximum time that a request to the vault server can take in ms.
     */
    private static final IntegerGuacamoleProperty VAULT_REQUEST_TIMEOUT =
            new IntegerGuacamoleProperty() {

        @Override
        public String getName() { return "vault-request-timeout"; }
    };

    /**
     * The maximum time that a connection to the vault server can take in ms.
     */
    private static final IntegerGuacamoleProperty VAULT_CONNECTION_TIMEOUT =
            new IntegerGuacamoleProperty() {

        @Override
        public String getName() { return "vault-connection-timeout"; }
    };

    /**
     * The maximum time that an ssh signed certificate is considered to be valid.
     */
    private static final IntegerGuacamoleProperty VAULT_SSH_CONNECTION_TIMEOUT =
            new IntegerGuacamoleProperty() {

        @Override
        public String getName() { return "vault-ssh-connection-timeout"; }
    };

    /**
     * The requested LDAP service account checkout lifetime, in seconds.
     */
    private static final IntegerGuacamoleProperty VAULT_LDAP_SERVICE_TTL =
            new IntegerGuacamoleProperty() {

        @Override
        public String getName() { return "vault-ldap-service-ttl"; }
    };

    /**
     * The renewal delay for expiring Vault tokens in ms. Tokens will be renewed
     * prior to expiration by this delay
     */
    private static final IntegerGuacamoleProperty VAULT_TOKEN_RENEWAL_DELAY =
            new IntegerGuacamoleProperty() {

        @Override
        public String getName() { return "vault-token-renewal-delay"; }
    };

    /**
     * The type of ssh certificates that will be generated
     */
    private static final StringGuacamoleProperty VAULT_SSH_TYPE =
            new StringGuacamoleProperty() {

        @Override
        public String getName() { return "vault-ssh-type"; }
    };

    /**
     * Whether users should be able to supply their own HV configurations.
     */
    private static final BooleanGuacamoleProperty VAULT_ALLOW_USER_CONFIG = new BooleanGuacamoleProperty() {
        @Override
        public String getName() {
            return "vault-allow-user-config";
        }
    };

    /**
     * The Guacamole server environment.
     */
    @Inject
    private Environment environment;

    /**
     * Creates a new service that reads token mappings from
     * {@code vault-token-mapping.yml} and Vault-backed properties from
     * {@code guacamole.properties.vlt}. The mapping file associates connection
     * parameter tokens with secret names. The properties file provides an
     * alternative to {@code guacamole.properties} in which each property value
     * is the name of a secret containing the actual value.
     */
    public HvConfigurationService() {
        super(TOKEN_MAPPING_FILENAME, PROPERTIES_FILENAME);
    }

    /**
     * Returns the URI of the HashiCorp Vault or OpenBao server to use.
     *
     * @return
     *     The HashiCorp Vault or OpenBao server URI.
     *
     * @throws GuacamoleException
     *     If the property is not defined in {@code guacamole.properties} or
     *     the configuration cannot be parsed.
     */
    public URI getVaultUri() throws GuacamoleException {
        return environment.getRequiredProperty(VAULT_URI);
    }

    /**
     * Returns the authentication token used to access the Vault.
     *
     * @return
     *     The HashiCorp Vault or OpenBao authentication token.
     *
     * @throws GuacamoleException
     *     If the configuration cannot be parsed.
     */
    public String getVaultToken() throws GuacamoleException {
        return environment.getProperty(VAULT_TOKEN);
    }

    /**
     * Returns the authentication username used to access the Vault.
     *
     * @return
     *     The HashiCorp Vault or OpenBao authentication username.
     *
     * @throws GuacamoleException
     *     If the configuration cannot be parsed.
     */
    public String getVaultUsername() throws GuacamoleException {
        return environment.getProperty(VAULT_USERNAME);
    }

    /**
     * Returns the authentication password used to access the Vault.
     *
     * @return
     *     The HashiCorp Vault or OpenBao authentication password.
     *
     * @throws GuacamoleException
     *     If the configuration cannot be parsed.
     */
    public String getVaultPassword() throws GuacamoleException {
        return environment.getProperty(VAULT_PASSWORD);
    }

    /**
     * Returns the maximum lifetime of cached data, in milliseconds.
     *
     * @return
     *     The cache lifetime in milliseconds.
     *
     * @throws GuacamoleException
     *     If {@code guacamole.properties} cannot be parsed.
     */
    public int getVaultCacheLifetime() throws GuacamoleException {
        return environment.getProperty(VAULT_CACHE_LIFETIME, DEFAULT_CACHE_LIFETIME);
    }

    /**
     * Returns the maximum duration of a request to the Vault server, in
     * milliseconds.
     *
     * @return
     *     The request timeout in milliseconds.
     *
     * @throws GuacamoleException
     *     If {@code guacamole.properties} cannot be parsed.
     */
    public int getRequestTimeout() throws GuacamoleException {
        return environment.getProperty(VAULT_REQUEST_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * Returns the maximum duration of a connection to the Vault server, in
     * milliseconds.
     *
     * @return
     *     The connection timeout in milliseconds.
     *
     * @throws GuacamoleException
     *     If {@code guacamole.properties} cannot be parsed.
     */
    public int getConnectionTimeout() throws GuacamoleException {
        return environment.getProperty(VAULT_CONNECTION_TIMEOUT, DEFAULT_CONNECTION_TIMEOUT);
    }

    /**
     * Returns the renewal delay, in milliseconds, for an expiring token. A token
     * is renewed this long before it expires.
     *
     * @return
     *     The renewal delay in milliseconds.
     *
     * @throws GuacamoleException
     *     If {@code guacamole.properties} cannot be parsed.
     */
    public int getTokenRenewalDelay() throws GuacamoleException {
        return environment.getProperty(VAULT_TOKEN_RENEWAL_DELAY, DEFAULT_TOKEN_RENEWAL_DELAY);
    }

    /**
     * Returns the SSH key type to generate: {@code rsa} for RSA keys,
     * {@code ec} for ECDSA keys, or {@code ed25519}.
     *
     * @return
     *     The SSH key type to use.
     *
     * @throws GuacamoleException
     *     If {@code guacamole.properties} cannot be parsed or the configured
     *     key type is unsupported.
     */
    public String getSshType() throws GuacamoleException {
        final String type = environment.getProperty(VAULT_SSH_TYPE, DEFAULT_SSH_TYPE);
        if (! HvSshKeys.RSA.equals(type) && ! HvSshKeys.ED25519.equals(type) && ! HvSshKeys.EC.equals(type)) {
            throw new GuacamoleException("Only ssh certificate types 'rsa' (2048, 3072 or 4096-bit), 'ec' (256, 384 or 521-bit) and 'ed25519' are supported");
        }
        return type;
    }

    /**
     * Returns the validity period of a signed SSH certificate, in seconds.
     *
     * @return
     *     The certificate validity period in seconds.
     *
     * @throws GuacamoleException
     *     If {@code guacamole.properties} cannot be parsed.
     */
    public int getSshConnectionTimeout() throws GuacamoleException {
        return environment.getProperty(VAULT_SSH_CONNECTION_TIMEOUT, DEFAULT_SSH_CONNECTION_TIMEOUT);
    }

    /**
     * Returns the requested LDAP service account checkout lifetime, in seconds.
     * Vault may grant a shorter lifetime. The {@code vault-ldap-service-ttl}
     * property defaults to 7200 seconds and must be positive.
     *
     * @return
     *     The requested checkout lifetime in seconds.
     *
     * @throws GuacamoleException
     *     If the property cannot be parsed or is not positive.
     */
    public int getVaultLdapServiceTTL() throws GuacamoleException {
        final int ttl = environment.getProperty(VAULT_LDAP_SERVICE_TTL, DEFAULT_LDAP_SERVICE_TTL);
        if (ttl <= 0)
            throw new GuacamoleException("vault-ldap-service-ttl must be positive");
        return ttl;
    }

    /**
     * Returns whether user-level Vault configuration is enabled. If enabled,
     * users' Vault configurations may supply secrets. If disabled, user-level
     * configuration is neither exposed in the UI nor used for secret lookup.
     *
     * @return
     *     {@code true} if user-specific Vault configuration is enabled;
     *     {@code false} otherwise.
     *
     * @throws GuacamoleException
     *     If the value specified within guacamole.properties cannot be
     *     parsed.
     */
    public boolean allowUserConfig() throws GuacamoleException {
        return environment.getProperty(VAULT_ALLOW_USER_CONFIG, DEFAULT_ALLOW_USER_CONFIG);
    }

    /**
     * Usernames are not split for HashiCorp Vault authentication.
     *
     * @return
     *     {@code false}.
     */
    @Override
    public boolean getSplitWindowsUsernames() throws GuacamoleException {
        // Not needed for Hashicorp/OpenBao - return false
        return false;
    }

    /**
     * User records are not matched by domain for HashiCorp Vault authentication.
     *
     * @return
     *     {@code false}.
     */
    @Override
    public boolean getMatchUserRecordsByDomain() throws GuacamoleException {
        // Not needed for Hashicorp/OpenBao - return false
        return false;
    }
    
    /**
     * Configuration values associated with a Vault client instance.
     */
    public class VaultInfo {
        
        /** 
          * The Vault-specific {@code vault-uri} value.
          */
        private final URI uri;          

        /** 
         * The Vault-specific {@code vault-token} value.
         */
        private final String token;

        /** 
         * The Vault-specific {@code vault-username} value.
         */
        private final String username;

        /**
         * The Vault-specific {@code vault-password} value.
         */
        public final String password;

        /**
         * Creates a container for Vault-specific configuration options.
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
        public VaultInfo(final URI uri, final String token, final String username, final String password) {
            this.uri = uri;
            this.token = token;
            this.username = username;
            this.password = password;
        }

        /**
         * Returns the URI of the HashiCorp Vault or OpenBao server to use.
         *
         * @return
         *     The HashiCorp Vault or OpenBao server URI.
         */
        public URI getVaultUri() throws GuacamoleException {
            return uri;
        }
     
        /**
         * Returns the authentication token used to access the Vault.
         *
         * @return
         *     The HashiCorp Vault or OpenBao authentication token.
         */
        public String getVaultToken() throws GuacamoleException {
            return token;
        }

        /**
         * Returns the authentication username used to access the Vault.
         *
         * @return
         *     The HashiCorp Vault or OpenBao authentication username.
         */
        public String getVaultUsername() throws GuacamoleException {
            return username;
        }

        /**
         * Returns the authentication password used to access the Vault.
         *
         * @return
         *     The HashiCorp Vault or OpenBao authentication password.
         */
        public String getVaultPassword() throws GuacamoleException {
            return password;
        }
        
        /**
         * Returns the maximum lifetime of cached data, in milliseconds.
         *
         * @return
         *     The cache lifetime in milliseconds.
         *
         * @throws GuacamoleException
         *     If {@code guacamole.properties} cannot be parsed.
         */
        public int getVaultCacheLifetime() throws GuacamoleException {
            return HvConfigurationService.this.getVaultCacheLifetime();
        }

        /**
         * Returns the maximum duration of a request to the Vault server, in
         * milliseconds.
         *
         * @return
         *     The request timeout in milliseconds.
         *
         * @throws GuacamoleException
         *     If {@code guacamole.properties} cannot be parsed.
         */
        public int getRequestTimeout() throws GuacamoleException {
            return HvConfigurationService.this.getRequestTimeout();
        }

        /**
         * Returns the maximum duration of a connection to the Vault server, in
         * milliseconds.
         *
         * @return
         *     The connection timeout in milliseconds.
         *
         * @throws GuacamoleException
         *     If {@code guacamole.properties} cannot be parsed.
         */
        public int getConnectionTimeout() throws GuacamoleException {
            return HvConfigurationService.this.getConnectionTimeout();
        }

        /**
         * Returns the renewal delay, in milliseconds, for an expiring token.
         * A token is renewed this long before it expires.
         *
         * @return
         *     The renewal delay in milliseconds.
         *
         * @throws GuacamoleException
         *     If {@code guacamole.properties} cannot be parsed.
         */
        public int getTokenRenewalDelay() throws GuacamoleException {
            return HvConfigurationService.this.getTokenRenewalDelay();
        }

        /**
         * Returns the type of SSH certificate key to generate: {@code rsa} for
         * a 4096-bit RSA key, {@code ec} for an ECDSA key, or {@code ed25519}.
         *
         * @return
         *     The SSH key type to use.
         *
         * @throws GuacamoleException
         *     If {@code guacamole.properties} cannot be parsed.
         */
        public String getSshType() throws GuacamoleException {
            return HvConfigurationService.this.getSshType();
        }

        /**
         * Returns the validity period of a signed SSH certificate, in seconds.
         *
         * @return
         *     The certificate validity period in seconds.
         *
         * @throws GuacamoleException
         *     If {@code guacamole.properties} cannot be parsed.
         */
        public int getSshConnectionTimeout() throws GuacamoleException {
            return HvConfigurationService.this.getSshConnectionTimeout();
        }

        /**
         * Returns the requested LDAP service account checkout lifetime, in
         * seconds. Vault may grant a shorter lifetime.
         *
         * @return
         *     The requested checkout lifetime in seconds.
         *
         * @throws GuacamoleException
         *     If the property cannot be parsed or is not positive.
         */
        public int getVaultLdapServiceTTL() throws GuacamoleException {
            return HvConfigurationService.this.getVaultLdapServiceTTL();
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
            // If Token non null it is used for the connection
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
            // Only hash the values that can be different
            if (token == null || token.isBlank()) {
                return Objects.hash(uri, username, password);
            }
            else {
                return Objects.hash(uri, token);
            }
        }

        /**
         * Returns true if the VaultInfo configuration seems valid
         *
         * @return
         *      True is the value in non null, URI is set and at least one of
         *      token or username/password is set
         */
        public boolean isVaultInfoInvalid() {
            return uri == null || uri.toString().isBlank() ||
                ((token == null || token.isBlank()) &&
                (username == null || username.isBlank() ||
                 password == null || password.isBlank()));
        }
    }
}
