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

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.ClientAuthentication;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.authentication.VaultLoginException;
import org.springframework.vault.client.VaultHttpHeaders;
import org.springframework.vault.support.VaultResponse;
import org.springframework.vault.support.VaultToken;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestOperations;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A Vault token manager that automatically handles token renewal and
 * re-authentication. This manager is TTL-aware and will:
 *
 * - Proactively renew renewable tokens before they expire
 * - Re-authenticate non-renewable tokens before they expire
 * - Skip renewal for tokens with TTL=0 (non-expiring tokens)
 * - Handle both LoginToken and VaultToken types.
 */
public final class TtlAwareSessionManager implements SessionManager {

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(TtlAwareSessionManager.class);

    /**
     * The client authentication method used to obtain new tokens.
     */
    private final ClientAuthentication clientAuthentication;

    /**
     * HTTP client
     */
    private final RestOperations restOperations;

    /**
     * Spring-managed scheduler for renewal tasks.
     */
    private final TaskScheduler scheduler;

    /**
     * The delay (in milliseconds) before token expiration when renewal
     * should occur.
     */
    private final long renewalDelayMillis;

    /**
     * Lock protecting renewal scheduling state.
     */
    private final Object renewalLock = new Object();

    /**
     * Currently scheduled renewal task, if any. Access is protected by
     * renewalLock.
     */
    private ScheduledFuture<?> scheduledRenewal;

    /**
     * Generation identifying the current token and its renewal task.
     * Access is protected by renewalLock.
     */
    private long renewalGeneration;

    /**
     * Whether this session manager has been closed.
     * Access is protected by renewalLock.
     */
    private boolean closed;

    /**
     * The current token.
     */
    private final AtomicReference<VaultToken> token = new AtomicReference<>();

    /**
     * Creates a new TTL-aware Vault session manager. Need to stay with
     * spring-vault 2.3.x at the moment until migration to Tomcat10 of
     * Guacamole. The lifecycleAwareSessionManager of version 2.3 is
     * not functional. If updating to a future version of spring-vault
     * this could extend the LifecycleAwareSessionManager and delegate
     * most of the work to it. Expired or non renewable tokens would still
     * need to be treated here
     *
     * @param clientAuthentication
     *     The authentication method to use for obtaining tokens.
     *
     * @param restOperations
     *     A RestOperations configured for the Vault endpoint.
     *
     * @param scheduler
     *     Spring TaskScheduler used for renewal scheduling.
     *
     * @param renewalDelayMillis
     *     The delay (in milliseconds) before token expiration when renewal
     *     should occur.
     */
    public TtlAwareSessionManager(
            final ClientAuthentication clientAuthentication,
            final RestOperations restOperations,
            final TaskScheduler scheduler,
            final long renewalDelayMillis) {

        this.clientAuthentication = clientAuthentication;
        this.restOperations = restOperations;
        this.scheduler = scheduler;
        this.renewalDelayMillis = renewalDelayMillis;

        // Obtain the initial token and schedule its renewal
        try {
            final VaultToken token = clientAuthentication.login();
            if (token != null && !token.getToken().isEmpty()) {
                scheduleRenewal(token);
                logger.info("TtlAwareSessionManager initialized with renewal delay of {} ms", renewalDelayMillis);
            }
        }
        catch (VaultLoginException e) {
            // An Authentication exception at this point is non recoverable
            logger.error("Non recoverable error initializing TtlAwareSessionManager : {}", e.getMessage());
        }
        catch (VaultException e) {
            // Recoverable error: reschedule authentication
            scheduleRenewal(null);
        }
    }

    /**
     * Closes the session token manager and cleans up resources.
     * Cancels any pending renewal tasks.
     *
     * Note: TaskScheduler is container-managed and must not be shut down here.
     */
    public void close() {
        logger.debug("Closing TtlAwareSessionManager");
        synchronized (renewalLock) {
            closed = true;
            renewalGeneration++;
            cancelScheduledRenewalLocked();
        }
    }

    /**
     * Cancels the scheduled renewal task. renewalLock must be held.
     */
    private void cancelScheduledRenewalLocked() {
        if (scheduledRenewal != null) {
            scheduledRenewal.cancel(false);
            scheduledRenewal = null;
        }
    }

    /**
     * Starts a new token generation, canceling any renewal task associated
     * with the previous generation.
     *
     * @param token
     *     The token to install, or null if authentication should be retried.
     *
     * @return
     *     The new generation, or -1 if this manager is closed.
     */
    private long beginGeneration(final VaultToken token) {
        synchronized (renewalLock) {
            if (closed) {
                return -1;
            }

            if (token != null && !token.getToken().isEmpty()) {
                this.token.set(token);
            }

            renewalGeneration++;
            cancelScheduledRenewalLocked();
            return renewalGeneration;
        }
    }

    /**
     * Schedules a renewal task for the given token if it has a TTL > 0.
     * For renewable tokens, this will attempt to renew the token. For
     * non-renewable tokens, this will re-authenticate to get a new token.
     *
     * @param token
     *     The token to schedule renewal for.
     */
    private void scheduleRenewal(final VaultToken token) {
        final long generation = beginGeneration(token);
        if (generation >= 0) {
            scheduleRenewal(token, null, generation);
        }
    }

    /**
     * Schedules a renewal task for a specific token generation.
     *
     * @param token
     *     The token to schedule renewal for.
     *
     * @param knownTokenInfo
     *     Token information already retrieved for the token, or null if it
     *     must be looked up.
     *
     * @param generation
     *     The generation to which the scheduled task belongs.
     */
    private void scheduleRenewal(final VaultToken token, final TokenInfo knownTokenInfo,
            final long generation) {
        if (token == null || token.getToken().isEmpty()) {
            // Vault not ready or available ? Try again in 10 seconds
            logger.debug("Null token detected. Vault not ready ? Rescheduling authentication");
            scheduleAt(generation, Instant.now().plusMillis(10_000));
        }
        else { 
            try {
                final TokenInfo tokenInfo = knownTokenInfo != null
                        ? knownTokenInfo : getTokenInfo(token);

                // Skip scheduling if TTL is 0 (non-expiring token)
                if (tokenInfo.ttlSeconds == 0) {
                    logger.info("Skipping renewal scheduling for non-expiring token");
                    return;
                }

                final long delay = calculateDelayUntilRenewal(tokenInfo.ttlSeconds);

                if (delay <= 0) {
                    // Schedule immediate renewal to avoid re-entering this method.
                    logger.debug("Token is past renewal threshold, scheduling renewal immediately");
                    scheduleAt(generation, Instant.now());
                }
                else {
                    logger.debug("Scheduling token renewal in {} ms", delay);
                    scheduleAt(generation, Instant.now().plusMillis(delay));
                }
            }
            catch (VaultException e) {
                logger.warn("Failed to get token information, retrying authentication: {}", e.getMessage());
                scheduleAt(generation, Instant.now());
            }
        }
    }

    /**
     * Schedules work only if the associated generation is still current.
     *
     * @param generation
     *     The generation to which the task belongs.
     *
     * @param when
     *     The time at which the task should run.
     */
    private void scheduleAt(final long generation, final Instant when) {
        synchronized (renewalLock) {
            if (closed || generation != renewalGeneration) {
                return;
            }

            scheduledRenewal = scheduler.schedule(
                    () -> renewTokenAsync(generation), when);
        }
    }

    /**
     * Stops scheduling if the given generation is still current.
     *
     * @param generation
     *     The generation to stop.
     */
    private void stopScheduling(final long generation) {
        synchronized (renewalLock) {
            if (closed || generation != renewalGeneration) {
                return;
            }

            renewalGeneration++;
            cancelScheduledRenewalLocked();
        }
    }

    /**
     * Installs a token only if the renewal attempt that produced it is still
     * current, then schedules renewal using the already-known token information.
     *
     * @param token
     *     The token to install.
     *
     * @param tokenInfo
     *     Information about the token.
     *
     * @param expectedGeneration
     *     The generation that must still be current.
     */
    private void installTokenAndSchedule(final VaultToken token, final TokenInfo tokenInfo,
            final long expectedGeneration) {
        final long generation;

        synchronized (renewalLock) {
            if (closed || expectedGeneration != renewalGeneration) {
                return;
            }

            this.token.set(token);
            renewalGeneration++;
            cancelScheduledRenewalLocked();
            generation = renewalGeneration;
        }

        scheduleRenewal(token, tokenInfo, generation);
    }

    /**
     * Contains token information extracted from Vault responses.
     */
    public static class TokenInfo {
        /** The time-to-live of a token*/
        public final long ttlSeconds;
        /** Whether the token is renewable or not */
        public final boolean renewable;

        /**
         * Constructor for token information extrcted from Vault responses
         *
         * @param ttlSeconds
         *     The number of second till the token expires, or zero is non expirying
         *
         * @param renewable
         *     Boolean flag of whether the token is renewable
         */
        public TokenInfo(final long ttlSeconds, final boolean renewable) {
            this.ttlSeconds = ttlSeconds;
            this.renewable = renewable;
        }
    }

    /**
     * Gets token information (TTL and renewable status) from the given VaultToken.
     * If the token is already a LoginToken, extracts info from it.
     * Otherwise, looks up the token to get its information.
     *
     * @param token The VaultToken to get information for.
     *
     * @return TokenInfo containing TTL and renewable status.
     *
     * @throws VaultException If the token lookup fails.
     */
    private TokenInfo getTokenInfo(final VaultToken token) {
        if (token instanceof LoginToken) {
            final LoginToken loginToken = (LoginToken) token;
            final Duration leaseDuration = loginToken.getLeaseDuration();
            if (leaseDuration != null) {
                if (leaseDuration.isNegative()) {
                    throw new VaultException("Token lookup failed: negative lease duration");
                }

                final long ttlSeconds = leaseDuration.isZero()
                        ? 0
                        : Math.max(1, leaseDuration.getSeconds());
                final boolean isRenewable = loginToken.isRenewable();

                logger.debug("Token is already a LoginToken. TTL: {}, Renewable: {}", ttlSeconds, isRenewable);
                return new TokenInfo(ttlSeconds, isRenewable);
            }
        }

        logger.debug("Looking up token information");

        final HttpHeaders headers = new HttpHeaders();
        headers.set("X-Vault-Token", token.getToken());
        final HttpEntity<String> requestEntity = new HttpEntity<>(headers);

        final ResponseEntity<Map<String, Object>> response;
        try {
            response = restOperations.exchange(
                    "/auth/token/lookup-self",
                    HttpMethod.GET,
                    requestEntity,
                    new ParameterizedTypeReference<Map<String, Object>>() {}
            );
        }
        catch (RestClientException e) {
            throw new VaultException("Vault request failed: " + e.getMessage(), e);
        }

        final Map<String, Object> responseBody =
                Optional.ofNullable(response)
                        .map(ResponseEntity::getBody)
                        .orElseThrow(() ->
                                new VaultException("Failed to lookup token: no response data")
                        );

        final TokenInfo tokenInfo = parseLookupTokenInfo(responseBody);

        logger.debug("Token lookup successful. TTL: {}, Renewable: {}",
                tokenInfo.ttlSeconds, tokenInfo.renewable);
        return tokenInfo;
    }     

    /**
     * Parses token metadata from Vault's nested response or OpenBao's
     * top-level lookup-self response.
     *
     * @param responseBody
     *     The response body returned by the lookup-self endpoint.
     *
     * @return
     *     The parsed token TTL and renewable status.
     *
     * @throws VaultException
     *     If the TTL or renewable status is missing or invalid.
     */
    static TokenInfo parseLookupTokenInfo(final Map<String, Object> responseBody) {
        final Object dataValue = responseBody.get("data");
        final Map<?, ?> data = dataValue instanceof Map
                ? (Map<?, ?>) dataValue : null;

        final Object ttlValue;
        if (data != null && data.containsKey("ttl")) {
            ttlValue = data.get("ttl");
        }
        else if (data != null && data.containsKey("lease_duration")) {
            ttlValue = data.get("lease_duration");
        }
        else if (responseBody.containsKey("lease_duration")) {
            ttlValue = responseBody.get("lease_duration");
        }
        else {
            ttlValue = responseBody.get("ttl");
        }

        final Object renewableValue = data != null && data.containsKey("renewable")
                ? data.get("renewable")
                : responseBody.get("renewable");

        return parseTokenInfo(ttlValue, renewableValue,
                "Failed to lookup token", "TTL");
    }

    /**
     * Parses token lifetime and renewal metadata from a Vault response.
     *
     * @param ttlValue
     *     The TTL value returned by Vault.
     *
     * @param renewableValue
     *     The renewable status returned by Vault.
     *
     * @param operation
     *     Description of the operation being parsed, for error reporting.
     *
     * @param ttlFieldName
     *     Name of the TTL field in the response.
     *
     * @return
     *     The validated token information.
     *
     * @throws VaultException
     *     If either field is missing, invalid, or the TTL is negative.
     */
    static TokenInfo parseTokenInfo(final Object ttlValue, final Object renewableValue,
            final String operation, final String ttlFieldName) {

        if (!(ttlValue instanceof Number)) {
            throw new VaultException(operation + ": missing or invalid " + ttlFieldName);
        }

        final long ttlSeconds = ((Number) ttlValue).longValue();
        if (ttlSeconds < 0) {
            throw new VaultException(operation + ": negative " + ttlFieldName);
        }

        if (!(renewableValue instanceof Boolean)) {
            throw new VaultException(operation + ": missing or invalid renewable status");
        }

        return new TokenInfo(ttlSeconds, (Boolean) renewableValue);
    }

    /**
     * Calculates the delay until the token should be renewed.
     *
     * @param ttlSeconds The token's TTL in seconds.
     *
     * @return The delay in milliseconds until renewal should occur.
     */
    private long calculateDelayUntilRenewal(final long ttlSeconds) {
        if (ttlSeconds <= 0) {
            return 0;
        }

        final long ttlMillis = TimeUnit.SECONDS.toMillis(ttlSeconds);
        final long leadMillis = Math.min(
                Math.max(0L, renewalDelayMillis),
                ttlMillis / 2);
        final long delay = ttlMillis - leadMillis;

        logger.debug("Calculated renewal delay: {} ms for token with TTL: {} seconds", delay, ttlSeconds);

        return delay;
    }

    /**
     * Asynchronously renews the current token. For renewable tokens,
     * attempts to renew via the Vault API. For non-renewable tokens,
     * re-authenticates to get a new token.
     */
    private void renewTokenAsync(final long generation) {
        final VaultToken currentToken;
        synchronized (renewalLock) {
            if (closed || generation != renewalGeneration) {
                return;
            }

            scheduledRenewal = null;
            currentToken = token.get();
        }

        if (currentToken == null || currentToken.getToken().isEmpty()) {
            logger.debug("No current token to renew, attempting re-authentication");
            attemptLogin(generation);
            return;
        }

        TokenInfo tokenInfo;

        try {
            tokenInfo = getTokenInfo(currentToken);
        }
        catch (VaultException e) {
            logger.debug("Token lookup fail, attempting re-authentication : " + e.getMessage());
            attemptLogin(generation);
            return;
        }
        catch (ClassCastException | IllegalArgumentException e) {
            logger.error("Non-recoverable error during token lookup: {}", e.getMessage());
            stopScheduling(generation);
            return;
        }

        if (tokenInfo.ttlSeconds == 0) {
            logger.info("Token TTL is zero. Stop renewal for non-expiring tokens");
            stopScheduling(generation);
            return;
        }

        if (!isCurrentGeneration(generation)) {
            return;
        }

        final VaultToken newToken;

        if (tokenInfo.renewable) {
            try {
                logger.debug("Renewing token");
                newToken = renewToken(currentToken);
            }
            catch (VaultException e) {
                logger.warn("Token renewal failed, re-authenticating: {}", e.getMessage());
                attemptLogin(generation);
                return;
            }
            catch (ClassCastException | IllegalArgumentException e) {
                logger.error("Non-recoverable error during token renewal: {}", e.getMessage());
                stopScheduling(generation);
                return;
            }
        }
        else {
            logger.debug("Re-authenticating for non-renewable token");
            attemptLogin(generation);
            return;
        }

        if (!isCurrentGeneration(generation)) {
            return;
        }

        try {
            tokenInfo = getTokenInfo(newToken);
        }
        catch (VaultException e) {
            logger.debug("Token lookup fail, attempting re-authentication : " + e.getMessage());
            attemptLogin(generation);
            return;
        }
        catch (ClassCastException | IllegalArgumentException e) {
            logger.error("Non-recoverable error during token renewal: {}", e.getMessage());
            stopScheduling(generation);
            return;
        }

        if (tokenInfo.ttlSeconds == 0) {
            logger.info("Renewed token has TTL zero. Stopping renewal for non-expiring token");
            installTokenAndSchedule(newToken, tokenInfo, generation);
            return;
        }

        final long delay = calculateDelayUntilRenewal(tokenInfo.ttlSeconds);
        if (delay <= 0) {
            // Token is already past renewal threshold; renew immediately
            logger.info("Token is past renewal threshold during renewal, re-authenticating");
            attemptLogin(generation);
            return;
        }

        logger.debug("Successfully renewed the token");
        installTokenAndSchedule(newToken, tokenInfo, generation);
    }

    /**
     * Renews a renewable token via the Vault API.
     *
     * @param token
     *     The token to renew.
     *
     * @return
     *      A new LoginToken with updated TTL.
     *
     * @throws VaultException
     *      If the renewal fails, but the error is recoverable. Non
     *      recoverable exceptions are bubbled up.
     */
    private LoginToken renewToken(final VaultToken token) throws VaultException {
        final VaultResponse response;
        
        try {
            response = restOperations.postForObject("/auth/token/renew-self",
                    new HttpEntity<>(VaultHttpHeaders.from(token)), VaultResponse.class);
        }
        catch (RestClientException e) {
            throw new VaultException("Vault request failed: " + e.getMessage(), e);
        }
    
        if (response == null || response.getAuth() == null) {
            throw new VaultException("Token renewal failed: no response data");
        }

        final Object renewedTokenValue = response.getAuth().get("client_token");
        if (!(renewedTokenValue instanceof String) || ((String) renewedTokenValue).isEmpty()) {
            throw new VaultException("Token renewal failed: missing or invalid token in response");
        }
        final String renewedToken = (String) renewedTokenValue;

        final TokenInfo tokenInfo = parseTokenInfo(
                response.getAuth().get("lease_duration"),
                response.getAuth().get("renewable"),
                "Token renewal failed",
                "lease duration"
        );

        final LoginToken newToken = LoginToken.builder()
                .token(renewedToken)
                .leaseDuration(Duration.ofSeconds(tokenInfo.ttlSeconds))
                .renewable(tokenInfo.renewable)
                .build();

        logger.info("Vault token renewed successfully. New TTL: {}, Renewable: {}",
                tokenInfo.ttlSeconds, tokenInfo.renewable);

        return newToken;
    }

    /*
     * Attempt a login via clientAuthentication class, and reschedule
     * in case of a recoverable failure.
     */
    private void attemptLogin(final long generation) {
        if (!isCurrentGeneration(generation)) {
            return;
        }

        try {
            VaultToken newToken = clientAuthentication.login();

            // If we have a VaultToken here the above might not throw a
            // VaultException for an invalid token. We use getTokenInfo
            // to force a VaultExpception for an invalid token, and avoid
            // an infinite loop. Since we have the token info, might as
            // well promote it to a LoginToken directly
            final TokenInfo tokenInfo = getTokenInfo(newToken);
            if (!(newToken instanceof LoginToken)) {
                newToken = LoginToken.builder()
                        .token(newToken.getToken())
                        .leaseDuration(Duration.ofSeconds(tokenInfo.ttlSeconds))
                        .renewable(tokenInfo.renewable)
                        .build();
            }

            logger.info("Vault login successful. New TTL: {}, Renewable: {}",
                    tokenInfo.ttlSeconds, tokenInfo.renewable);
            installTokenAndSchedule(newToken, tokenInfo, generation);
        }
        catch (VaultException e) {
            logger.warn("Recoverable authentication failure, rescheduling renewal : {}", e.getMessage());
            scheduleAt(generation, Instant.now().plusMillis(10_000));
        }
        catch (ClassCastException | IllegalArgumentException e) {
            logger.error("Non-recoverable authentication failure: {}", e.getMessage());
            stopScheduling(generation);
        }
    }

    /**
     * Returns the current session token.
     */
    @Override
    public VaultToken getSessionToken() {
        return this.token.get();
    }

    /**
     * Returns whether the specified renewal generation is still current.
     *
     * @param generation
     *     The generation to check.
     *
     * @return
     *     True if the generation is current and the manager is open.
     */
    private boolean isCurrentGeneration(final long generation) {
        synchronized (renewalLock) {
            return !closed && generation == renewalGeneration;
        }
    }
}
