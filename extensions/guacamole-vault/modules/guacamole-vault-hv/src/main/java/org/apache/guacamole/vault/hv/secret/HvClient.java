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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.inject.assistedinject.Assisted;
import com.google.inject.assistedinject.AssistedInject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.vault.hv.conf.HvConfigurationService;
import org.apache.guacamole.vault.hv.conf.VaultInfo;
import org.apache.guacamole.vault.hv.user.HvConnectionScope;
import org.apache.guacamole.vault.hv.vault.FileTokenAuthentication;
import org.apache.guacamole.vault.hv.vault.UsernamePasswordAuthentication;
import org.apache.guacamole.vault.hv.vault.UsernamePasswordAuthenticationOptions;
import org.apache.guacamole.vault.hv.vault.TtlAwareSessionManager;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.vault.authentication.ClientAuthentication;
import org.springframework.vault.authentication.TokenAuthentication;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultKeyValueOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.VaultException;
import org.springframework.vault.support.VaultResponse;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client which retrieves records from HashiCorp Vault.
 */
public class HvClient implements AutoCloseable {

    /**
     * Name of the Guacamole token to resolve on a HashiCorp Vault (secret path
     * is set in the token modifier).
     */
    public static final String VAULT_TOKEN_PREFIX = "vault://";

    /**
     * Supported top-level parameters, their values, and the additional
     * parameters and values permitted by each value.
     */
    public static final Map<String, Map<String, Map<String, Set<String>>>> VAULT_QUERY_PARAMS = Map.of(
            HvSshKeys.VAULT_SSH_KEY_TYPE, Map.of(
                    HvSshKeys.RSA, Map.of(HvSshKeys.VAULT_SSH_KEY_BITS, Set.of("2048", "3072", "4096")),
                    HvSshKeys.EC, Map.of(HvSshKeys.VAULT_SSH_KEY_BITS, Set.of("256", "384", "521")),
                    HvSshKeys.ED25519, Map.of()));

    /**
     * The path prefix for the path-help REST API in the Vault
     */
    private static final String VAULT_PATH_HELP = "/sys/internal/ui/mounts/";

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(HvClient.class);

    /**
     * Counter used to give renewal threads distinct names.
     */
    private static final AtomicInteger VAULT_RENEWAL_THREAD_ID = new AtomicInteger();

    /**
     * Lock protecting access to the shared Vault renewal scheduler.
     */
    private static final Object VAULT_RENEWAL_SCHEDULER_LOCK = new Object();

    /**
     * Shared scheduler for token renewal across all Vault clients.
     */
    private static ThreadPoolTaskScheduler vaultRenewalScheduler;

    /**
     * ObjectMapper for this class.
     */
    private final ObjectMapper objectMapper;

    /**
     * All in-flight HTTP requests to Vault, it prevents multiple queries
     * on the same path.
     */
    private final ConcurrentMap<String, SecretRequest> inFlightRequests = new ConcurrentHashMap<>();

    /**
     * Cache of secrets recently fetched
     */
    private final Cache<String, SecretRecord> cache;

    /**
     * Vault template that will be used with all of the mount paths
     */
    private final VaultTemplate vaultTemplate;

    /**
     * Session manager responsible for renewing this client's Vault token.
     */
    private final TtlAwareSessionManager sessionManager;

    /**
     * The HV configuration associated with this client instance.
     */
    private final VaultInfo vaultInfo;

    /**
     * Global settings shared by Vault clients.
     */
    private final HvConfigurationService confService;

    /**
     * Parsed components of a Vault secret notation.
     */
    static final class VaultNotation {

        final String path;
        final String secret;
        final String query;

        private VaultNotation(final String path, final String secret, final String query) {
            this.path = path;
            this.secret = secret;
            this.query = query;
        }

    }

    /**
     * A secret record and its LDAP checkout, if applicable.
     */
    public static final class SecretRecord {
        private final JsonNode data;
        private final HvConnectionScope.Checkout checkout;
        private final String cacheKey;
        private final String username;

        private SecretRecord(final JsonNode data, final HvConnectionScope.Checkout checkout) {
            this(data, checkout, null, null);
        }

        private SecretRecord(final JsonNode data, final HvConnectionScope.Checkout checkout,
                final String cacheKey, final String username) {
            this.data = data;
            this.checkout = checkout;
            this.cacheKey = cacheKey;
            this.username = username;
        }

        private boolean matches(final String key, final String user) {
            return Objects.equals(cacheKey, key) && Objects.equals(username, user);
        }
    }

    /**
     * An in-flight request and the cache identity of its initiating lookup.
     */
    private static final class SecretRequest {
        private final String cacheKey;
        private final String username;
        private final CompletableFuture<SecretRecord> response;

        private SecretRequest(final String cacheKey, final String username,
                final CompletableFuture<SecretRecord> response) {
            this.cacheKey = cacheKey;
            this.username = username;
            this.response = response;
        }

        private boolean matches(final String key, final String user) {
            return Objects.equals(cacheKey, key) && Objects.equals(username, user);
        }
    }

    /**
     * Parses a Vault notation and verifies that it contains a path and secret.
     *
     * @param notation
     *     The Vault notation to parse.
     *
     * @return
     *     The parsed path, secret, and optional query.
     *
     * @throws GuacamoleException
     *     If the notation is malformed.
     */
    static VaultNotation parseNotation(final String notation) throws GuacamoleException {
        if (notation == null || !notation.startsWith(VAULT_TOKEN_PREFIX)) {
            throw new GuacamoleException("Invalid Vault notation: expected "
                    + "vault://<path>/<secret>[?options]");
        }

        final int queryStart = notation.indexOf('?', VAULT_TOKEN_PREFIX.length());
        final int notationEnd = queryStart < 0 ? notation.length() : queryStart;
        final int separator = notation.lastIndexOf('/', notationEnd - 1);

        if (separator <= VAULT_TOKEN_PREFIX.length() || separator == notationEnd - 1) {
            throw new GuacamoleException("Invalid Vault notation: expected "
                    + "vault://<path>/<secret>[?options]");
        }

        final String path = notation.substring(VAULT_TOKEN_PREFIX.length(), separator);
        final String secret = notation.substring(separator + 1, notationEnd);
        if (path.isBlank() || secret.isBlank()) {
            throw new GuacamoleException("Invalid Vault notation: path and secret "
                    + "must not be blank");
        }

        final String query = queryStart < 0 ? "" : notation.substring(queryStart + 1);
        return new VaultNotation(path, secret, query);
    }

    /**
     * Creates the application-wide scheduler used by Vault clients.
     *
     * @return
     *     An initialized scheduler with a bounded pool of daemon threads.
     */
    private static ThreadPoolTaskScheduler createVaultRenewalScheduler() {
        final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadFactory(task -> {
            final Thread thread = new Thread(task,
                    "vault-renewal-" + VAULT_RENEWAL_THREAD_ID.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        scheduler.initialize();
        return scheduler;
    }

    /**
     * Returns the shared scheduler, creating it if necessary.
     *
     * @return
     *     The shared Vault token renewal scheduler.
     */
    private static ThreadPoolTaskScheduler getVaultRenewalScheduler() {
        synchronized (VAULT_RENEWAL_SCHEDULER_LOCK) {
            if (vaultRenewalScheduler == null) {
                vaultRenewalScheduler = createVaultRenewalScheduler();
            }

            return vaultRenewalScheduler;
        }
    }

    /**
     * Shuts down the shared scheduler after all Vault clients have been closed.
     */
    static void shutdownVaultRenewalScheduler() {
        final ThreadPoolTaskScheduler scheduler;

        synchronized (VAULT_RENEWAL_SCHEDULER_LOCK) {
            scheduler = vaultRenewalScheduler;
            vaultRenewalScheduler = null;
        }

        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    /**
     * Function to detect if the the token is in fact a readable file
     * rather than a token string
     *
     * @param token
     *     The string with the token returned from configService
     *
     * @return
     *      True is the token is a readable file
     */
    private static boolean isTokenReadableFile(final String token) {
        try {
            final Path path = Paths.get(token);
            return Files.isRegularFile(path) && Files.isReadable(path);
        }
        catch (SecurityException e) {
            // File not readbale, permission denied
            return false;
        }
    }

    /**
     * Create a new HV client based around the provided HV configuration and
     * API timeout setting.
     *
     * @param vaultInfo
     *     The HV configuration to use when retrieving properties from HV.
     *
     * @param confService
     *     The global Vault configuration service.
     */
    @AssistedInject
    public HvClient(@Assisted final VaultInfo vaultInfo,
            final HvConfigurationService confService) throws GuacamoleException {
        this.vaultInfo = vaultInfo;
        this.confService = confService;
        this.objectMapper = new ObjectMapper();

        final VaultEndpoint endpoint = VaultEndpoint.from(vaultInfo.getVaultUri().resolve("v1"));

        final SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(confService.getConnectionTimeout());
        requestFactory.setReadTimeout(confService.getRequestTimeout());

        final RestTemplate restTemplate = new RestTemplate(requestFactory);
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(
            vaultInfo.getVaultUri().resolve("v1").toString()));
        final ClientAuthentication authentication;
        final String vaultToken = vaultInfo.getVaultToken();
        final String vaultUsername = vaultInfo.getVaultUsername();
        final String vaultPassword = vaultInfo.getVaultPassword();

        if (vaultToken != null && !vaultToken.isBlank()) {
            if (isTokenReadableFile(vaultToken)) {
                authentication =
                        new FileTokenAuthentication(vaultToken);
            }
            else {
                authentication = new TokenAuthentication(vaultToken);
            }
        }
        else if (vaultUsername != null && !vaultUsername.isBlank()
                && vaultPassword != null && !vaultPassword.isBlank()) {
            final UsernamePasswordAuthenticationOptions options =
                UsernamePasswordAuthenticationOptions.builder()
                    .username(vaultUsername)
                    .password(vaultPassword)
                    .build();

            authentication =
                new UsernamePasswordAuthentication(options, endpoint, restTemplate);
        }
        else {
            logger.error("Either a vault token or Username/Password must be supplied");
            authentication = new TokenAuthentication("s.ThisTokenWontWork");
        }

        // Session manager to automatically renew tokens before expiration
        this.sessionManager = new TtlAwareSessionManager(authentication,
                restTemplate, getVaultRenewalScheduler(), confService.getTokenRenewalDelay());

        this.vaultTemplate = new VaultTemplate(endpoint, requestFactory, sessionManager);


        // Initialize the cache with maximum size of 1MB, and cache expiry with
        // forced cleanup
        // FIXME I'd really like to do something like "Array.fill(v, '\0');" in
        // the removal listener to ensure that passwords are no longer in memory.
        // However, both spring-core-vault and Guacamole store these values
        // elsewhere as immutable String values, So even if I stored them in the
        // cache as char[] copies of the password would be elsewhere as String
        // values in memory.. A VaultConverter function could deal with the
        // spring-vault-core part of the problem, but not Gaucamole.
        logger.debug("Initialize Cache with expiry of {}, {} seconds",
                confService.getVaultCacheLifetime(),
                Duration.ofMillis(confService.getVaultCacheLifetime()).toSeconds());
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMillis(confService.getVaultCacheLifetime()))
                .maximumSize(1_000_000)
                .build();
    }

    /**
     * Closes this client and cancels its scheduled token renewal.
     */
    @Override
    public void close() {
        sessionManager.close();
    }

    /**
     * Return the secret engine type and mount path using the internal Vault
     * path-help functionality, no need for access to /sys/mounts which might
     * be a security risk
     *
     * @param path
     *     The path to test for the secret engine type
     *
     * @return
     *     A Map with the secret engine type and its mount path
     */
    public JsonNode getSecretsEngine(final String path) {
        final SecretRecord cacheResponse = cache.getIfPresent(VAULT_PATH_HELP + path);
        if (cacheResponse != null) {
            return cacheResponse.data;
        }

        final VaultResponse response = vaultTemplate.read(VAULT_PATH_HELP + path);
        final Map<String, Object> data = response.getData();
        String type = String.valueOf(data.get("type"));

        if ("kv".equals(type)) {
            final String version;
            if (data.get("options") instanceof Map<?, ?>) {
                final Map<?,?> options = (Map<?,?>) data.get("options");        
                version = String.valueOf(options.get("version"));
            }
            else {
                version = null;
            }
            type = "2".equals(version) ? "kv_2" : "kv_1"; 
        }

        final JsonNode map = objectMapper.valueToTree(Map.of("type", type,
                "path", String.valueOf(data.get("path"))));
        cache.put(VAULT_PATH_HELP + path, new SecretRecord(map, null));

        return map;
    }

    /**
     * Returns the value of the secret stored in OpenBao or HashiCorp Vault.
     *
     * @param notation
     *     The HV notation of the secret to retrieve.
     *
     * @param username
     *     The resolved connection username, or null if it contains an
     *     unresolved token.
     *
     * @param key
     *     A pseudo-unique cache key that keeps secrets for the same connection
     *     together, even if the Vault token itself is not unique.
     *
     * @param scope
     *     The connection attempt, or null outside connection setup.
     *
     * @return
     *     A future that completes with the value of the secret represented by
     *     the given Vault notation, or an empty string if no such secret exists.
     *
     * @throws GuacamoleException
     *     If the Vault notation is malformed. Retrieval failures are reported
     *     through the returned future.
     */
    public CompletableFuture<String> getSecret(final String notation, final String username,
            final String key, final HvConnectionScope scope) throws GuacamoleException {
        final VaultNotation vaultNotation = parseNotation(notation);
        final Map<String, String> queryMap = parseQueryParam(vaultNotation.query,
                VAULT_QUERY_PARAMS, Map.of(HvSshKeys.VAULT_SSH_KEY_TYPE, confService::getSshType));
        final String path = vaultNotation.path;
        final String secret = vaultNotation.secret;
        final String cacheKey = queryMap.isEmpty() ? key : key + "?" + new TreeMap<>(queryMap);
        final String scopedKey = scope == null ? null : scope.key(path + "?" + new TreeMap<>(queryMap));
        SecretRecord cachedSecrets = scopedKey == null ? null : scope.getRecord(this, scopedKey);
        if (cachedSecrets != null && !cachedSecrets.checkout.isUsable())
            throw new GuacamoleException("Vault LDAP checkout expired during connection setup");
        if (cachedSecrets == null)
            cachedSecrets = cache.getIfPresent(cacheKey);

        if (cachedSecrets != null) {
            logger.debug("Using cached data for token : {}", notation);
            final JsonNode secretNode = cachedSecrets.data.get(secret);
            if (secretNode == null) {
                logger.warn("Could not find {}/{}", path, secret);
                return CompletableFuture.completedFuture("");
            }
            return CompletableFuture.completedFuture(secretNode.asText());
        }
        
        long cacheLifetimeTmp;
        try {
            cacheLifetimeTmp = (long) confService.getVaultCacheLifetime();
        }
        catch (GuacamoleException e) {
            cacheLifetimeTmp = 5000L;
        }
        final long cacheLifetime = cacheLifetimeTmp;

        // Cache miss, either get an existing in-flight request or create a new one
        final String inFlightKey = scopedKey == null ? cacheKey : scopedKey;
        final SecretRequest request = inFlightRequests.computeIfAbsent(inFlightKey, k -> {
            final HvConnectionScope.Lookup lookup = new HvConnectionScope.Lookup();
            final CompletableFuture<SecretRecord> response = CompletableFuture.supplyAsync(() -> {
                final String type = getSecretsEngine(path).get("type").asText();
                final String mountPath = getSecretsEngine(path).get("path").asText();
                final String newpath = path.substring(mountPath.length());
                logger.debug("Vault {}, {}, {}, {}, {}", type, mountPath, path, secret, queryMap.keySet());

                final SecretRecord record;
                switch (type) {
                    case "ssh":
                        // Only the SSH engine takes query arguments at the moment
                        record = new SecretRecord(getValueSSH(mountPath, newpath, username, queryMap), null);
                        break;
                    case "ldap":
                        record = getValueLDAP(mountPath, newpath, scope, lookup);
                        break;
                    case "database":
                        record = new SecretRecord(getValueDB(mountPath, newpath), null);
                        break;
                    case "kv_1":
                        record = new SecretRecord(getValueKV(mountPath, newpath, VaultKeyValueOperations.KeyValueBackend.KV_1), null);
                        break;
                    case "kv_2":
                        record = new SecretRecord(getValueKV(mountPath, newpath, VaultKeyValueOperations.KeyValueBackend.KV_2), null);
                        break;
                    default:
                       throw new IllegalArgumentException("Unknown secret engine for the token: '" + type +"'");
                }
                return record.checkout == null
                        ? new SecretRecord(record.data, null, cacheKey, username) : record;
            })
            .orTimeout(cacheLifetime, TimeUnit.MILLISECONDS)
            .whenComplete((record, ex) -> {
                if (ex != null)
                    lookup.fail();
            });
            return new SecretRequest(cacheKey, username, response);
        });

        return request.response.whenComplete((record, ex) -> {
            // Put newly received JSON data into the cache
            if (ex == null && record != null) {
                logger.debug("Putting data to cache : {}", notation);
                if (record.checkout == null && record.matches(cacheKey, username))
                    cache.put(cacheKey, record);
                else if (record.checkout != null)
                    scope.putRecord(this, scopedKey, record);
            }

            // Now that the cache is filled, this in-flight request is obsolete and 
            // must be removed
            inFlightRequests.remove(inFlightKey, request);

        }).<CompletableFuture<String>>handle((record, ex) -> {
            /*
             * Extract and return the secret
             */
            if ((ex != null && !request.matches(cacheKey, username))
                    || (record != null && record.checkout == null
                        && !record.matches(cacheKey, username))) {
                try {
                    return getSecret(notation, username, key, scope);
                }
                catch (GuacamoleException e) {
                    return CompletableFuture.failedFuture(e);
                }
            }
            if (ex != null)
                return CompletableFuture.<String>failedFuture(ex);
            if (record.checkout != null && !record.checkout.isUsable())
                throw new CompletionException(new GuacamoleException("Vault LDAP checkout has expired"));
            final JsonNode secretNode = record.data.get(secret);
            if (secretNode == null) {
                logger.warn("Could not find {}/{}", path, secret);
                return CompletableFuture.completedFuture("");
            }
            return CompletableFuture.completedFuture(secretNode.asText());
        }).thenCompose(java.util.function.Function.identity()).exceptionally(e -> {
            // Make sure that the exception is a GuacamoleException
            final Throwable cause = e.getCause();
            final String errorMessage = (cause != null) ? cause.getMessage() : "Unknown error";
            logger.warn("Vault query failed for {} with {}", path, errorMessage);

            if (cause instanceof GuacamoleException) {
                throw new CompletionException(cause);
            }

            throw new CompletionException(
                new GuacamoleException("Vault query failed for " + path + ": " + errorMessage, cause));
        });
    }

    /**
     * A lazily evaluated default value for a query parameter.
     */
    @FunctionalInterface
    interface QueryParameterDefault {
        String get() throws GuacamoleException;
    }

    /**
     * Parses supported query parameters and their dependent parameters.
     * Defaults select a branch without adding the parent to the result.
     *
     * @param query
     *     The query string extracted from the end of the token
     *
     * @param parameters
     *     The supported parameters, values, and dependent parameters.
     *
     * @param defaults
     *     Default values for parent parameters, evaluated only when needed.
     *
     * @return
     *     A map of the supported query parameters extracted from the string.
     *
     * @throws GuacamoleException
     *     If a required default cannot be obtained.
     */
    static Map<String, String> parseQueryParam(final String query,
            final Map<String, Map<String, Map<String, Set<String>>>> parameters,
            final Map<String, QueryParameterDefault> defaults) throws GuacamoleException {
        final Map<String, List<String>> supplied = new HashMap<>();
        if (query != null && !query.isBlank()) {
            for (final String pair : query.split("&")) {
                final int idx = pair.indexOf('=');
                final String key = idx > 0 ? pair.substring(0, idx) : pair;
                final String value = idx > 0 ? pair.substring(idx + 1) : "";
                supplied.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
            }
        }

        final Map<String, String> queryMap = new HashMap<>();
        final Map<String, Set<String>> allowed = new HashMap<>();
        for (final Map.Entry<String, Map<String, Map<String, Set<String>>>> parameter
                : parameters.entrySet()) {
            final String key = parameter.getKey();
            final Map<String, Map<String, Set<String>>> values = parameter.getValue();
            allowed.put(key, values.keySet());
            String value = lastValidValue(supplied.get(key), values.keySet());
            if (value != null)
                queryMap.put(key, value);
            else if (defaults.containsKey(key) && values.values().stream()
                    .anyMatch(children -> children.keySet().stream().anyMatch(supplied::containsKey)))
                value = defaults.get(key).get();

            final Map<String, Set<String>> children = value == null ? null : values.get(value);
            if (children != null)
                allowed.putAll(children);
        }

        for (final Map.Entry<String, List<String>> parameter : supplied.entrySet()) {
            final String key = parameter.getKey();
            final Set<String> valid = allowed.get(key);
            if (valid == null) {
                logger.warn("Ignoring unsupported Vault token query parameter: {}", key);
                continue;
            }

            for (final String value : parameter.getValue()) {
                if (valid.contains(value))
                    queryMap.put(key, value);
                else
                    logger.warn("Ignoring unsupported value for Vault token query parameter: {}", key);
            }
        }
        return queryMap;
    }

    /**
     * Returns the last supported value supplied for a parameter.
     */
    private static String lastValidValue(final List<String> supplied, final Set<String> valid) {
        String result = null;
        if (supplied != null) {
            for (final String value : supplied) {
                if (valid.contains(value))
                    result = value;
            }
        }
        return result;
    }

    /**
     * Retrieves a value from a key-value secret engine of a vault.
     *
     * @param mountPath
     *     The mountPath of the key-value secret engine on the vault server.
     *
     * @param path
     *     The path of the secret record
     *
     * @param type
     *     The type of key-value store. Either "kv_1" or "kv_2"
     *
     * @return
     *     The values associated with the path.
     *
     * @throws VaultException
     *     If the secrets cannot be retrieved from the Vault.
     */
    private JsonNode getValueKV(final String mountPath, final String path, final VaultKeyValueOperations.KeyValueBackend type) throws VaultException {
        final VaultKeyValueOperations kvOperations = vaultTemplate.opsForKeyValue(mountPath, type);

        // Get the values on the path and cache them
        final VaultResponse response = kvOperations.get(path);

        if (response == null || response.getData() == null)
        {
            throw new VaultException("Value not found in Vault for path: " + path);
        }

        return objectMapper.valueToTree(response.getData());
    }

    /**
     * Retrieves an ssh one-time password or signed SSH certificate
     *
     * @param mountPath
     *     The mountPath of the SSH secret engine on the vault server.
     *
     * @param path
     *     The path of the secret record representing the SSH role
     *
     * @param username
     *     The resolved connection username, or null if it contains an
     *     unresolved token.
     *
     * @return
     *     The values associated with the path.
     *
     * @throws VaultException
     *     If the secrets cannot be retrieved from the Vault.
     */
    private JsonNode getValueSSH(final String mountPath, final String path,
            final String username, final Map<String, String> queryMap) throws VaultException {
        // SSH One-time passwords
        if (path.startsWith("creds/")) {

            final VaultResponse response =
                vaultTemplate.write(mountPath + path, Map.of("ip", "0.0.0.0"));

            if (response == null || response.getData() == null) {
                throw new VaultException("No response from Vault SSH engine");
            }
            final Map<String, Object> retval = response.getData();
            retval.put("password", retval.get("key"));

            return objectMapper.valueToTree(retval);
        }

        final boolean isSign = path.startsWith("sign/");
        if (!isSign && !path.startsWith("issue/")) {
            throw new VaultException("Unknown SSH type on path: " + mountPath + path);
        }

        if (username == null) {
            throw new VaultException("The username contains an unresolved token for SSH signed certificates");
        }
        if (username.isEmpty()) {
            throw new VaultException("The username can not be empty for SSH signed certificates");
        }

        final HvSshKeys sshKeys;
        final Map<String, Object> request;
        try {
            final String sshType = queryMap.getOrDefault(HvSshKeys.VAULT_SSH_KEY_TYPE, confService.getSshType());
            final String keyBits = queryMap.getOrDefault(HvSshKeys.VAULT_SSH_KEY_BITS,
                        (HvSshKeys.EC.equals(sshType) ? "256" : "4096"));

            if (isSign) {
                sshKeys = new HvSshKeys(sshType, Integer.parseInt(keyBits));
                request = Map.of(
                        "public_key", sshKeys.getPublic(),
                        "valid_principals", username,
                        "extensions", Map.of("permit-pty", ""),
                        "ttl", confService.getSshConnectionTimeout());
            }
            else {
                sshKeys = null;
                request = Map.of(
                        "valid_principals", username,
                        "extensions", Map.of("permit-pty", ""),
                        "key_type", sshType,
                        "key_bits", keyBits,
                        "ttl", confService.getSshConnectionTimeout());
            }
        }
        catch (GuacamoleException e) {
            throw new VaultException("Error reading Vault configuration : " + e.getMessage());
        }

        final VaultResponse vaultResponse = vaultTemplate.write(mountPath + path, request);

        if (vaultResponse == null || vaultResponse.getData() == null) {
            throw new VaultException("No response from Vault SSH engine");
        }

        final Map<String, Object> data = vaultResponse.getData();
        final String signedKey = (String) data.get("signed_key");
        final String privateKey = isSign ? sshKeys.getPrivate() : (String) data.get("private_key");

        if (signedKey == null || privateKey == null) {
            throw new VaultException("Vault did not return a signed SSH certificate");
        }

        if (isSign) {
            return objectMapper.valueToTree(Map.of("private", privateKey,
                    "private_key", privateKey,
                    "public", signedKey,
                    "signed_key", signedKey,
                    "unsigned", sshKeys.getPublic()));
        }
        else {
            return objectMapper.valueToTree(Map.of("private", privateKey,
                    "private_key", privateKey,
                    "public", signedKey,
                    "signed_key", signedKey));
        }
    }

    /**
     * Retrieves a username or password from an LDAP secret engine. The type of
     * account supported might be static, dynamic or service accounts
     *
     * @param mountPath
     *     The mountPath of the LDAP secret engine on the vault server.
     *
     * @param path
     *     The path of the secret record representing the LDAP role
     *
     * @return
     *     The values associated with the path.
     *
     * @throws VaultException
     *     If the secrets cannot be retrieved from the Vault.
     */
    private SecretRecord getValueLDAP(final String mountPath, final String path,
            final HvConnectionScope scope, final HvConnectionScope.Lookup lookup) throws VaultException {
        final VaultResponse response;
        final Instant checkoutStarted = Instant.now();
        if (path.startsWith("static") || path.startsWith("creds/")) {
            response = vaultTemplate.read(mountPath + path);
        }
        else if (path.startsWith("library/")) {
            if (scope == null || !scope.isResolving())
                throw new VaultException("Vault LDAP service accounts require a connection attempt");
            try {
                response = vaultTemplate.write(mountPath + path + "/check-out",
                        Map.of("ttl", confService.getVaultLdapServiceTTL() + "s"));
            }
            catch (GuacamoleException e) {
                throw new VaultException("Error reading Vault LDAP service TTL", e);
            }
        }
        else {
           throw new VaultException("Unknown LDAP type on path: " + mountPath + path);
        }

        if (response == null || response.getData() == null) {
            throw new VaultException("No response from LDAP secrets engine");
        }

        final Map<String, Object> retval = response.getData();
        HvConnectionScope.Checkout checkout = null;
        if (path.startsWith("library/")) {
            final long ttl = response.getLeaseDuration();
            if (ttl <= 0)
                throw new VaultException("Vault LDAP checkout response has no positive lease duration");

            final Object account = retval.get("service_account_name");
            if (!(account instanceof String) || ((String) account).isBlank())
                throw new VaultException("Vault LDAP checkout response has no service account name");
            final String username = (String) account;
            retval.put("username", username);

            checkout = new HvConnectionScope.Checkout(checkoutStarted.plusSeconds(ttl), () -> {
                try {
                    getVaultRenewalScheduler().execute(() -> {
                        try {
                            vaultTemplate.write(mountPath + path + "/check-in",
                                    Map.of("service_account_names", username));
                        }
                        catch (VaultException e) {
                            logger.error("LDAP check-in failed for service account {}: {}",
                                    username, e.getMessage(), e);
                        }
                    });
                }
                catch (RejectedExecutionException e) {
                    logger.error("Unable to schedule LDAP check-in for service account {}",
                            username, e);
                }
            });
            lookup.register(scope, checkout);
        }

        return new SecretRecord(objectMapper.valueToTree(retval), checkout);
    }

    /**
     * Retrieves a username or password from a Database secret engine.
     * Before Hashicorp version 1.10 the data could only have username/password
     * After there can be additional static preconfigured fields that the vault
     * tokens might access.
     *
     * @param mountPath
     *     The mountPath of the database secret engine on the vault server.
     *
     * @param path
     *     The path of the secret record representing the LDAP role
     *
     * @return
     *     The values associated with the path.
     *
     * @throws VaultException
     *     If the secrets cannot be retrieved from the Vault.
     */
    private JsonNode getValueDB(final String mountPath, final String path) throws VaultException {
        final VaultResponse response = vaultTemplate.read(mountPath + path);

        if (response == null || response.getData() == null) {
            throw new VaultException("No response from Database secrets engine");
        }

        return objectMapper.valueToTree(response.getData());
    }
}
