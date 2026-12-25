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

package org.apache.guacamole.vault.hv.user;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.DelegatingGuacamoleTunnel;
import org.apache.guacamole.net.GuacamoleTunnel;
import org.apache.guacamole.vault.hv.secret.HvClient;

/**
 * Associates Vault LDAP service account checkouts with a single connection
 * attempt and the resulting tunnel. Nested connection wrappers on the same
 * thread share the scope. Checkout records are retained during setup so that
 * repeated lookups can reuse the same account. Normally, the check-in
 * operations are retained until the tunnel is closed, though failed or late
 * lookups may release their checkouts earlier.
 *
 * <p>If setup fails or returns no tunnel, any tracked tunnels are closed
 * before the checkouts are released. For a successful connection, release
 * occurs after the tracked tunnels have been closed. If a tracked tunnel
 * cannot be closed, scope release is not performed at that point. A checkout
 * that has already expired is not checked in.</p>
 *
 * <p>Expiry is checked during secret resolution and when setup completes, and
 * determines whether check-in is attempted on release. It does not schedule
 * termination of an established session or check-in when the TTL expires.
 * The expiry information could support such termination and check-in as part
 * of global Guacamole session lifecycle management, but implementing that
 * here alone would not provide the necessary global treatment.</p>
 */
public final class HvConnectionScope {

    /**
     * The scope of the connection being established on the current thread.
     */
    private static final ThreadLocal<HvConnectionScope> CURRENT = new ThreadLocal<>();

    /**
     * Identifier used to distinguish this attempt's scoped keys.
     */
    private final String id = UUID.randomUUID().toString();

    /**
     * Checkouts associated with this attempt and awaiting release.
     */
    private final List<Checkout> checkouts = new ArrayList<>();

    /**
     * Checkout records stored by client identity and scoped key during setup.
     */
    private final Map<HvClient, Map<String, HvClient.SecretRecord>> records = new IdentityHashMap<>();

    /**
     * Tunnels established during this attempt, indexed by tunnel UUID.
     */
    private final Map<UUID, GuacamoleTunnel> tunnels = new LinkedHashMap<>();

    /**
     * Whether connection setup has completed successfully.
     */
    private boolean connected;

    /**
     * Whether this scope has been released.
     */
    private boolean closed;

    /**
     * An operation that establishes a tunnel.
     */
    @FunctionalInterface
    public interface Connect {

        /**
         * Establishes a tunnel.
         *
         * @return
         *     The connected tunnel, or null if no tunnel was established.
         *
         * @throws GuacamoleException
         *     If the connection fails.
         */
        GuacamoleTunnel connect() throws GuacamoleException;
    }

    /**
     * Connects within a scope shared by any nested connection wrappers. The
     * outermost invocation creates the scope, makes it current for the
     * duration of setup, and returns a tunnel that releases the checkouts
     * after the tracked tunnels are closed. If setup fails or returns null,
     * tracked tunnels are closed and checkouts are released instead, provided
     * tunnel closure succeeds. Unreleased checkouts that expire during setup
     * cause it to fail; expired checkouts are not checked in.
     *
     * @param operation
     *     The connection operation.
     *
     * @return
     *     The connected tunnel, or null if no tunnel was established.
     *
     * @throws GuacamoleException
     *     If the connection fails.
     */
    public static GuacamoleTunnel connect(final Connect operation) throws GuacamoleException {
        final HvConnectionScope existing = CURRENT.get();
        if (existing != null) {
            final GuacamoleTunnel tunnel = operation.connect();
            if (tunnel != null)
                existing.track(tunnel);
            return tunnel;
        }

        final HvConnectionScope scope = new HvConnectionScope();
        CURRENT.set(scope);
        try {
            final GuacamoleTunnel tunnel = operation.connect();
            if (tunnel == null) {
                scope.closeTunnels();
                scope.release();
                return null;
            }
            scope.track(tunnel);
            if (!scope.connected())
                throw new GuacamoleException("Vault LDAP checkout expired during connection setup");
            return new DelegatingGuacamoleTunnel(tunnel) {

                /**
                 * Whether the tracked tunnels have been closed by this wrapper.
                 */
                private boolean closed;

                @Override
                public synchronized void close() throws GuacamoleException {
                    if (closed)
                        return;
                    scope.closeTunnels();
                    closed = true;
                    scope.release();
                }
            };
        }
        catch (GuacamoleException | RuntimeException e) {
            try {
                scope.closeTunnels();
                scope.release();
            }
            catch (GuacamoleException closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
        }
        finally {
            CURRENT.remove();
        }
    }

    /**
     * Returns the scope of the connection being established on this thread.
     *
     * @return
     *     The current scope, or null outside connection setup on this thread.
     */
    public static HvConnectionScope current() {
        return CURRENT.get();
    }

    /**
     * Returns a key identifying a path within this connection attempt.
     *
     * @param path
     *     The Vault path and query.
     *
     * @return
     *     A key identifying the path within this connection attempt.
     */
    public String key(final String path) {
        return "ldap-attempt:" + id + ":" + path;
    }

    /**
     * Returns whether this connection attempt is still resolving secrets.
     *
     * @return
     *     True if secrets can still be resolved within this scope.
     */
    public synchronized boolean isResolving() {
        return !connected && !closed;
    }

    /**
     * Returns a secret record previously stored for this attempt.
     *
     * @param client
     *     The Vault client that retrieved the record.
     * @param key
     *     The record's scoped key.
     *
     * @return
     *     The record, or null if none is stored.
     */
    public synchronized HvClient.SecretRecord getRecord(final HvClient client, final String key) {
        final Map<String, HvClient.SecretRecord> clientRecords = records.get(client);
        return clientRecords == null ? null : clientRecords.get(key);
    }

    /**
     * Stores a secret record while this attempt is resolving. Records are
     * separated by client identity and discarded when setup completes or the
     * scope is released. Records submitted after setup are ignored.
     *
     * @param client
     *     The Vault client that retrieved the record.
     * @param key
     *     The record's scoped key.
     * @param record
     *     The record to store.
     */
    public synchronized void putRecord(final HvClient client, final String key,
            final HvClient.SecretRecord record) {
        if (!connected && !closed)
            records.computeIfAbsent(client, ignored -> new HashMap<>()).put(key, record);
    }

    /**
     * Marks setup as complete if no unreleased checkout has expired and
     * discards the records used during setup.
     *
     * @return
     *     True if setup was marked complete, or false if a checkout expired.
     */
    private synchronized boolean connected() {
        for (final Checkout checkout : checkouts) {
            if (!checkout.released.get() && checkout.isExpired())
                return false;
        }
        connected = true;
        records.clear();
        return true;
    }

    /**
     * Tracks a tunnel for closure before releasing the associated checkouts.
     * A tunnel with the same UUID replaces any previously tracked tunnel.
     *
     * @param tunnel
     *     The tunnel to track.
     */
    private synchronized void track(final GuacamoleTunnel tunnel) {
        tunnels.put(tunnel.getUUID(), tunnel);
    }

    /**
     * Attempts to close all tracked tunnels, removing each tunnel that closes
     * successfully. If multiple closures fail, subsequent exceptions are
     * suppressed on the first exception.
     *
     * @throws GuacamoleException
     *     If any tracked tunnel cannot be closed.
     */
    private void closeTunnels() throws GuacamoleException {
        final Map<UUID, GuacamoleTunnel> toClose;
        synchronized (this) {
            toClose = new LinkedHashMap<>(tunnels);
        }
        GuacamoleException failure = null;
        for (final Map.Entry<UUID, GuacamoleTunnel> entry : toClose.entrySet()) {
            try {
                entry.getValue().close();
                synchronized (this) {
                    tunnels.remove(entry.getKey(), entry.getValue());
                }
            }
            catch (GuacamoleException e) {
                if (failure == null)
                    failure = e;
                else
                    failure.addSuppressed(e);
            }
        }
        if (failure != null)
            throw failure;
    }

    /**
     * Associates a checkout with this attempt while it is resolving, or
     * releases it immediately if setup has completed or the scope is closed.
     *
     * @param checkout
     *     The checkout to associate.
     */
    public void register(final Checkout checkout) {
        synchronized (this) {
            if (!connected && !closed) {
                checkouts.add(checkout);
                return;
            }
        }
        checkout.release();
    }

    /**
     * Releases all associated checkouts and discards any stored records.
     * Each checkout is released at most once; expired checkouts are not
     * checked in. Releasing an already closed scope has no effect.
     */
    private void release() {
        final List<Checkout> toRelease;
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            toRelease = new ArrayList<>(checkouts);
            checkouts.clear();
            records.clear();
        }
        toRelease.forEach(Checkout::release);
    }

    /**
     * One LDAP service account checkout, its expiry, and its check-in
     * operation. Expiry is used to reject stale credentials and to avoid
     * checking in an expired checkout; it does not itself trigger release or
     * terminate a connection.
     */
    public static final class Checkout {

        /**
         * Time at which this checkout is considered expired.
         */
        private final Instant expires;

        /**
         * Operation invoked to check in an unexpired checkout on release.
         */
        private final Runnable checkin;

        /**
         * Whether release has already been attempted.
         */
        private final AtomicBoolean released = new AtomicBoolean();

        /**
         * Creates a checkout with the given expiry and check-in operation.
         *
         * @param expires
         *     When the checkout expires.
         * @param checkin
         *     The operation that initiates return of the account to Vault.
         */
        public Checkout(final Instant expires, final Runnable checkin) {
            this.expires = expires;
            this.checkin = checkin;
        }

        /**
         * Returns whether the checkout has reached its expiry time.
         *
         * @return
         *     True if the checkout has expired, false otherwise.
         */
        boolean isExpired() {
            return !Instant.now().isBefore(expires);
        }

        /**
         * Returns whether this checkout has not expired or been released.
         *
         * @return
         *     True if the checkout is usable, false otherwise.
         */
        public boolean isUsable() {
            return !released.get() && !isExpired();
        }

        /**
         * Releases this checkout at most once, invoking its check-in operation
         * only if it has not expired.
         */
        void release() {
            if (released.compareAndSet(false, true) && !isExpired())
                checkin.run();
        }
    }

    /**
     * Coordinates asynchronous checkout completion with lookup failure or
     * timeout. A checkout arriving after failure is released immediately.
     */
    public static final class Lookup {

        /**
         * The completed checkout, if one has been registered.
         */
        private Checkout checkout;

        /**
         * Whether the lookup has failed or timed out.
         */
        private boolean failed;

        /**
         * Associates a completed checkout with its attempt, unless the lookup
         * has failed, in which case the checkout is released immediately.
         *
         * @param scope
         *     The connection attempt.
         * @param result
         *     The checkout returned by Vault.
         */
        public void register(final HvConnectionScope scope, final Checkout result) {
            synchronized (this) {
                if (!failed) {
                    checkout = result;
                    scope.register(result);
                    return;
                }
            }
            result.release();
        }

        /**
         * Marks the lookup as failed and releases any associated checkout.
         * A checkout registered after failure is also released.
         */
        public void fail() {
            final Checkout result;
            synchronized (this) {
                failed = true;
                result = checkout;
            }
            if (result != null)
                result.release();
        }
    }
}
