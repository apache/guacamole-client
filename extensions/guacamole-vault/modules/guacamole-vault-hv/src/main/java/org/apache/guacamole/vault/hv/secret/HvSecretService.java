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

import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.auth.Connectable;
import org.apache.guacamole.net.auth.Connection;
import org.apache.guacamole.net.auth.UserContext;
import org.apache.guacamole.protocol.GuacamoleConfiguration;
import org.apache.guacamole.token.GuacamoleTokenUndefinedException;
import org.apache.guacamole.token.TokenFilter;
import org.apache.guacamole.vault.hv.user.HvConnectionScope;
import org.apache.guacamole.vault.secret.VaultSecretService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Service that retrieves secrets from OpenBao or HashiCorp Vault. Vault
 * configuration may be supplied globally through {@code guacamole.properties},
 * through a connection group attribute, or through user attributes.
 */
@Singleton
public class HvSecretService implements VaultSecretService {

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(HvSecretService.class);

    /**
     * Matches HashiCorp Vault tokens, including supported token modifiers.
     */
    private static final Pattern VAULT_TOKEN_PATTERN = Pattern.compile(
            "\\$\\{(" + HvClient.VAULT_TOKEN_PREFIX +
            "(?:[^{}:]|:(?!(?:LOWER|UPPER|OPTIONAL)(?=\\}))|\\{(?:[^{}]|\\{[^{}]*\\})*\\})+" +
            ")(:(?:(LOWER|UPPER|OPTIONAL))(?=\\}))?\\}");

    /**
     * Provider for HV client instances.
     */
    private final HvClientProvider hvClientProvider;

    /**
     * Public constructor for Guice, so that we can instantiate the existing
     * Vault clients early, to avoid problems with expiring tokens
     *
     * @param hvClientFactory
     *      Factory for creating HV client instances
     */
    @Inject
    public HvSecretService(final HvClientProvider hvClientProvider) {
        this.hvClientProvider = hvClientProvider;

        // Instantiate the HvClient early to start Token renewal of main Vault account.
        // FIXME: Don't have access to the root ConnectionGroup here, so can't instantiate
        // the per ConnectionGroup vaults, which MUST have a non expiring means of
        // authentication to avoid issues
        try {
            hvClientProvider.getAppHvClient();
        }
        catch (GuacamoleException e) {
            logger.error("Can't initialize HvClient : {}", e.getMessage());
        }
    }

    /**
     * As vault notation is essentially a URL, encode all components
     * using standard URL escaping.
     *
     * @param nameComponent
     *     The token to be canonicalized
     *
     * @return
     *     The canonicalized token
     */
    @Override
    public String canonicalize(final String nameComponent) {

        // As HV notation is essentially a URL, encode all components
        // using standard URL escaping
        return URLEncoder.encode(nameComponent, StandardCharsets.UTF_8);
    }

    /**
     * Helper function for prepareToken that that decides if a sub-token
     * exists in the token and if it should be replaced
     *
     * @param oldtoken
     *      The token string potentially containing a sub-token to replace
     *
     * @param value
     *      The value to replace the placeholder with
     *
     * @param placeholder
     *      The sub-token value to look for. For example "{USERNAME}"
     *
     * @param filter
     *      A TokenFilter to use of the value if the sub-token itself is a token
     *
     *  @return
     *      The token with the sub-token replaced with its value
     */
    private String applyToken(final String oldtoken, String value,
            final String placeholder, final TokenFilter filter) {
        String token = oldtoken;

        // FIXME There is an edge case for tokens like
        //     vault://ldap/$${USERNAME}/{USERNAME}/password
        // This seems a pretty unlikely case, so don't treat.
        if (value != null && !value.isEmpty()) {
            value = filter.filter(value);
            if (!value.contains("${") && token.contains(placeholder) && !token.contains("$$" + placeholder)) {
                token = token.replace(placeholder, canonicalize(value));
            }
        }
        return token;
    }

    /**
     * Before going further replace the arguments "{GUAC_USERNAME}","{USERNAME}",
     * "{HOSTNAME}", "{GATEWAY_USERNAME}" and "{GATEWAY_HOSTNAME}" in the token with
     * values supplied in the parameters.
     *
     * @param oldtoken
     *     A token that might or might not include sub-tokens to be replaced
     *
     * @param userContext
     *     The user context from which the connectable originated.
     *
     * @param config
     *     The configuration of the Guacamole connection for which tokens are
     *     being generated. This configuration may be empty or partial,
     *     depending on the underlying implementation.
     *
     * @return
     *     A token with the sub-tokens included replaced.
     */
    private String prepareToken(final String oldtoken, final UserContext userContext,
            final GuacamoleConfiguration config, final TokenFilter filter) {
        String token = oldtoken;

        final String guacUsername = userContext == null ? "" : userContext.self().getIdentifier();
        token = applyToken(token, guacUsername, "{GUAC_USERNAME}", filter);
        token = applyToken(token, config.getParameter("hostname"), "{HOSTNAME}", filter);
        token = applyToken(token, config.getParameter("username"), "{USERNAME}", filter);
        token = applyToken(token, config.getParameter("gateway-hostname"), "{GATEWAY}", filter);
        token = applyToken(token, config.getParameter("gateway-username"), "{GATEWAY_USER}", filter);

        return token;
    }

    /**
     * Returns a Future which eventually completes with the value of the secret
     * having the given name. If no such secret exists, the Future will be
     * completed with null.
     *
     * @param userContext
     *     The user context from which the connectable originated.
     *
     * @param connectable
     *     The connection or connection group for which the tokens are being replaced.
     *
     * @param token
     *     The name of the secret to retrieve.
     *
     * @return
     *     A Future which completes with value of the secret having the given
     *     name. If no such secret exists, the Future will be completed with
     *     null. If an error occurs asynchronously which prevents retrieval of
     *     the secret, that error will be exposed through an ExecutionException
     *     when an attempt is made to retrieve the value from the Future.
     *
     * @throws GuacamoleException
     *     If the secret cannot be retrieved due to an error.
     */
    @Override
    public Future<String> getValue(final UserContext userContext,
            final Connectable connectable, final String name) throws GuacamoleException {
        final GuacamoleConfiguration config = connectable instanceof Connection
                ? ((Connection) connectable).getConfiguration() : null;
        return getValue(userContext, connectable, name, config, new TokenFilter());
    }

    @Override
    public Future<String> getValue(final UserContext userContext,
            final Connectable connectable, final String name,
            final GuacamoleConfiguration configuration, final TokenFilter filter)
            throws GuacamoleException {
        final GuacamoleConfiguration config = configuration == null
                ? new GuacamoleConfiguration() : configuration;

        // An ordered array of non null HvClients
        final List<HvClient> clients = hvClientProvider.getHvClients(userContext, connectable);
        if (clients.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // Include both the Guacamole user and resolved connection username in
        // the key so certificates are not shared across different principals.
        final String username = resolveUsername(config, filter);
        final String usernameKey = username == null
                ? "unresolved:" + config.getParameter("username")
                : "resolved:" + username;
        final String guacUsername = userContext.self().getIdentifier() == null ? "" : userContext.self().getIdentifier();
        final String finalName = prepareToken(name.replaceFirst(":(LOWER|UPPER|OPTIONAL)$", ""),
                userContext, config, new TokenFilter());
        final HvClient.VaultNotation notation = HvClient.parseNotation(finalName);
        final String key = guacUsername.length() + ":" + guacUsername + "-" +
                usernameKey.length() + ":" + usernameKey + "-" +
                HvClient.VAULT_TOKEN_PREFIX + notation.path;

        return resolveSecret(clients, finalName, username, key, HvConnectionScope.current());
    }

    /**
     * Returns a Future which eventually completes with the value of the secret
     * having the given name. If no such secret exists, the Future will be
     * completed with null. The secrets retrieved from this method are independent
     * of the context of the particular connection being established, or any
     * associated user context.
     *
     * @param token
     *     The name of the secret to retrieve.
     *
     * @return
     *     A Future which completes with value of the secret having the given
     *     name. If no such secret exists, the Future will be completed with
     *     null. If an error occurs asynchronously which prevents retrieval of
     *     the secret, that error will be exposed through an ExecutionException
     *     when an attempt is made to retrieve the value from the Future.
     *
     * @throws GuacamoleException
     *     If the secret cannot be retrieved due to an error.
     */
    @Override
    public Future<String> getValue(final String token) throws GuacamoleException {
        // Ensure modifiers are removed
        final String name = token.replaceFirst(":(LOWER|UPPER|OPTIONAL)$", "");
        final HvClient.VaultNotation notation = HvClient.parseNotation(name);

        final HvClient client = hvClientProvider.getAppHvClient();
        if (client != null) {
            return client.getSecret(name, "",
                    HvClient.VAULT_TOKEN_PREFIX + notation.path, null);
        }
        else {
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Returns a map of token names to corresponding Futures which eventually
     * complete with the value of that token, where each token is dynamically
     * defined based on connection parameters.
     *
     * @param userContext
     *     The user context from which the connectable originated.
     *
     * @param connectable
     *     The connection or connection group for which the tokens are being replaced.
     *
     * @param config
     *     The configuration of the Guacamole connection for which tokens are
     *     being generated. This configuration may be empty or partial,
     *     depending on the underlying implementation.
     *
     * @param filter
     *     A TokenFilter instance that applies any tokens already available to
     *     be applied to the configuration of the Guacamole connection. These
     *     tokens will consist of tokens already supplied to connect().
     *
     * @return
     *     A map of token names to their corresponding future values, where
     *     each token and value may be dynamically determined based on the
     *     connection configuration.
     *
     * @throws GuacamoleException
     *     If an error occurs producing the tokens and values required for the
     *     given configuration.
     */
    @Override
    public Map<String, Future<String>> getTokens(final UserContext userContext,
            final Connectable connectable, final GuacamoleConfiguration config,
            final TokenFilter filter) throws GuacamoleException {

        final Map<String, Future<String>> tokens = new ConcurrentHashMap<>();

        // An ordered array of non null HvClients
        final List<HvClient> clients = hvClientProvider.getHvClients(userContext, connectable);
        if (clients.isEmpty()) {
            return tokens;
        }

        if (config == null)
            return tokens;

        // To keep the tokens for the same connection associated with each other in the
        // cache, for tokens that might create a confusion, we cache them with a shared
        // key
        final String key = UUID.randomUUID().toString();
        final HvConnectionScope scope = HvConnectionScope.current();

        // Retrieve Vault tokens in the username before requesting certificates.
        final Map<String, CompletableFuture<String>> usernameTokens = new ConcurrentHashMap<>();
        final String configuredUsername = config.getParameter("username");
        if (configuredUsername != null) {
            final Matcher matcher = VAULT_TOKEN_PATTERN.matcher(configuredUsername);
            while (matcher.find()) {
                if (matcher.start() > 0 && configuredUsername.charAt(matcher.start() - 1) == '$')
                    continue;

                final String notation = matcher.group(1);
                // TokenFilter cannot substitute names containing nested placeholders.
                if (notation.contains("{") || usernameTokens.containsKey(notation))
                    continue;

                final String finalName = prepareToken(notation, userContext, config, filter);
                final HvClient.VaultNotation vaultNotation = HvClient.parseNotation(finalName);
                usernameTokens.put(notation, resolveSecret(clients, finalName,
                        resolveUsername(config, filter),
                        key + HvClient.VAULT_TOKEN_PREFIX + vaultNotation.path, scope));
            }
        }

        final TokenFilter initialFilter = new TokenFilter(filter.getTokens());
        final CompletableFuture<TokenFilter> resolvedFilter = CompletableFuture
                .allOf(usernameTokens.values().toArray(new CompletableFuture<?>[0]))
                .thenApply(ignored -> {
                    usernameTokens.forEach((name, value) -> {
                        final String resolved = value.join();
                        if (resolved != null)
                            initialFilter.setToken(name, resolved);
                    });
                    return initialFilter;
                });

        final Map<String, String> parameters = config.getParameters();
        for (final Map.Entry<String, String> entry : parameters.entrySet()) {
            final Matcher tokenMatcher = VAULT_TOKEN_PATTERN.matcher(entry.getValue());
            while (tokenMatcher.find()) {
                final String notation = tokenMatcher.group(1);
                final CompletableFuture<String> usernameToken = usernameTokens.get(notation);
                if (usernameToken != null) {
                    tokens.put(notation, usernameToken);
                    continue;
                }

                tokens.put(notation, resolvedFilter.thenCompose(resolved -> {
                    try {
                        final String finalName = prepareToken(notation, userContext, config, resolved);
                        final HvClient.VaultNotation vaultNotation = HvClient.parseNotation(finalName);
                        return resolveSecret(clients, finalName, resolveUsername(config, resolved),
                                key + HvClient.VAULT_TOKEN_PREFIX + vaultNotation.path, scope);
                    }
                    catch (GuacamoleException e) {
                        return CompletableFuture.failedFuture(e);
                    }
                }));
            }
        }

        // Don't print secret values even at debug level. Still needed for testing
        // so keep it in comments. Please note the v.get() will cause this code to
        // wait for completion of the Future values.
        //logger.debug("Returning {} Vault tokens:", tokens.size());
        //tokens.forEach((k, v) -> {
        //    try {
        //        logger.debug("    {} : {}", k, v.get());
        //    } catch (Exception e) {
        //        logger.debug("    {} => ERROR: {}", k, e.getMessage());
        //    }});

        // Simpler, innocuous debugging message
        logger.debug("Returning {} Vault tokens: {}", tokens.size(), tokens.keySet());

        return tokens;

    }

    /**
     * Resolves the configured connection username using the provided tokens.
     * Token modifiers and escaped tokens are handled by the filter.
     *
     * @param config
     *     The connection configuration containing the username parameter.
     *
     * @param filter
     *     The filter containing the tokens available for the username.
     *
     * @return
     *     The resolved username, an empty string if no username is configured,
     *     or null if a required token is unresolved. A null result prevents SSH
     *     certificate generation but does not prevent other secret lookups.
     */
    private String resolveUsername(final GuacamoleConfiguration config,
            final TokenFilter filter) {
        final String username = config.getParameter("username");
        if (username == null)
            return "";

        // TokenFilter does not recognize Vault tokens containing nested
        // placeholders, and would otherwise leave them undetected.
        final Matcher matcher = VAULT_TOKEN_PATTERN.matcher(username);
        while (matcher.find()) {
            if (matcher.group(1).contains("{")
                    && (matcher.start() == 0 || username.charAt(matcher.start() - 1) != '$'))
                return null;
        }

        try {
            return filter.filterStrict(username);
        }
        catch (GuacamoleTokenUndefinedException e) {
            return null;
        }
    }

    /**
     * Given a list of possible HvClients, attempt to resolve a secret in order.
     * The next client is tried only if the previous lookup fails exceptionally;
     * a successful lookup, including one returning no value, takes precedence.
     *
     * @param clients
     *     An ordered list of clients, with application-wide configuration first,
     *     followed by connection-group and user-specific configurations.
     *
     * @param finalName
     *     The Vault notation of the secret to retrieve.
     *
     * @param username
     *     The resolved connection username, or null if it contains an
     *     unresolved token.
     *
     * @param key
     *     A pseudo-unique key used to cache secrets for the same connection,
     *     even if the Vault token itself is not unique.
     *
     * @param scope
     *     The connection attempt, or null outside connection setup.
     *
     * @return
     *     A Future which completes with the value of the secret represented by
     *     the given HV notation, or null if there is no such secret.
     */
    private CompletableFuture<String> resolveSecret(final List<HvClient> clients, final String finalName,
            final String username, final String key, final HvConnectionScope scope) {
        if (clients.isEmpty()) {
            return CompletableFuture.<String>completedFuture(null);
        }
        CompletableFuture<String> secret;
        try {
            secret = clients.get(0).getSecret(finalName, username, key, scope);
        }
        catch (GuacamoleException e) {
            secret = CompletableFuture.failedFuture(e);
        }

        for (int i = 1; i < clients.size(); i++) {
            final HvClient client = clients.get(i);
            secret = secret.handle((value, ex) -> {
                if (ex == null) {
                    return CompletableFuture.completedFuture(value);
                }

                try {
                    return client.getSecret(finalName, username, key, scope);
                }
                catch (GuacamoleException e) {
                    return CompletableFuture.<String>failedFuture(e);
                }
            }).thenCompose(Function.identity());
        }

        return secret;
    }
}
