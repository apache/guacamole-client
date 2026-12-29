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

package org.apache.guacamole.auth.jdbc.user;

import com.google.common.collect.Sets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.auth.jdbc.base.EntityService;
import org.apache.guacamole.net.auth.AuthenticatedUser;
import org.apache.guacamole.net.auth.AuthenticationProvider;
import org.apache.guacamole.net.auth.Credentials;

/**
 * Associates a user with the credentials they used to authenticate, their
 * corresponding ModeledUser, and the AuthenticationProvider which produced
 * that ModeledUser.
 */
public class ModeledAuthenticatedUser extends RemoteAuthenticatedUser {

    /**
     * The ModeledUser object which is backed by the data associated with this
     * user in the database.
     */
    private final ModeledUser user;

    /**
     * The AuthenticationProvider that is associated with this user's
     * corresponding ModeledUser.
     */
    private final AuthenticationProvider modelAuthenticationProvider;

    /**
     * Service for resolving effective group memberships (including recursive
     * expansion of parent groups in the database group hierarchy) for
     * arbitrary entities.
     */
    private final EntityService entityService;

    /**
     * The connections which have been committed for use by this user in the
     * context of a balancing connection group. Balancing connection groups
     * will preferentially choose connections within this set, unless those
     * connections are not children of the group in question. If a group DOES
     * have at least one child connection within this set, no connections that
     * are not in this set will be used.
     */
    private final Map<String, String> preferredConnectionsByGroup =
            new ConcurrentHashMap<>();

    /**
     * Creates a copy of the given AuthenticatedUser which is associated with
     * the data stored in the provided ModeledUser. The AuthenticatedUser need
     * not have come from the same AuthenticationProvider which produced the
     * given ModeledUser.
     *
     * @param authenticatedUser
     *     An existing AuthenticatedUser representing the user that
     *     authenticated.
     *
     * @param modelAuthenticationProvider
     *     The AuthenticationProvider that is associated with the given user's
     *     corresponding ModeledUser.
     *
     * @param user
     *     A ModeledUser object which is backed by the data associated with
     *     this user in the database.
     *
     * @param entityService
     *     The service to use to resolve the effective group memberships of
     *     this user, including recursive expansion of parent groups in the
     *     database group hierarchy.
     */
    public ModeledAuthenticatedUser(AuthenticatedUser authenticatedUser,
            AuthenticationProvider modelAuthenticationProvider, ModeledUser user,
            EntityService entityService) {
        super(authenticatedUser.getAuthenticationProvider(), authenticatedUser.getCredentials(), authenticatedUser.getEffectiveUserGroups());
        this.modelAuthenticationProvider = modelAuthenticationProvider;
        this.user = user;
        this.entityService = entityService;
    }

    /**
     * Creates a new AuthenticatedUser associating the given user with their
     * corresponding credentials.
     *
     * @param authenticationProvider
     *     The AuthenticationProvider that has authenticated the given user
     *     and which produced the given ModeledUser.
     *
     * @param user
     *     A ModeledUser object which is backed by the data associated with
     *     this user in the database.
     *
     * @param credentials
     *     The credentials given by the user when they authenticated.
     *
     * @param entityService
     *     The service to use to resolve the effective group memberships of
     *     this user, including recursive expansion of parent groups in the
     *     database group hierarchy.
     */
    public ModeledAuthenticatedUser(AuthenticationProvider authenticationProvider,
            ModeledUser user, Credentials credentials, EntityService entityService) {
        super(authenticationProvider, credentials, user.getEffectiveUserGroups());
        this.modelAuthenticationProvider = authenticationProvider;
        this.user = user;
        this.entityService = entityService;
    }

    /**
     * Returns a ModeledUser object which is backed by the data associated with
     * this user within the database.
     *
     * @return
     *     A ModeledUser object which is backed by the data associated with
     *     this user in the database.
     */
    public ModeledUser getUser() {
        return user;
    }

    /**
     * Returns the AuthenticationProvider which produced the ModeledUser
     * retrievable via getUser(). This is not necessarily the same as the
     * AuthenticationProvider which authenticated that user, which can be
     * retrieved with getAuthenticationProvider().
     *
     * @return
     *     The AuthenticationProvider which produced the ModeledUser
     *     retrievable via getUser().
     */
    public AuthenticationProvider getModelAuthenticationProvider() {
        return modelAuthenticationProvider;
    }

    /**
     * Returns the EntityService instance this user was constructed with, which
     * is used to resolve effective group memberships (including recursive
     * expansion of parent groups in the database group hierarchy).
     *
     * @return
     *     The EntityService instance this user was constructed with.
     */
    public EntityService getEntityService() {
        return entityService;
    }

    /**
     * Returns whether the connection having the given identifier has been
     * marked as preferred for this user's current Guacamole session. A
     * preferred connection is always chosen in favor of other connections when
     * it is a child of a balancing connection group.
     *
     * @param identifier
     *     The identifier of the connection to test.
     *
     * @return
     *     true if the connection having the given identifier has been marked
     *     as preferred, false otherwise.
     */
    public boolean isPreferredConnection(String identifier) {
        return preferredConnectionsByGroup.containsValue(identifier);
    }

    /**
     * Marks the given connection as preferred for the given balancing
     * connection group. Any previously preferred connection for that group is
     * replaced, ensuring that at most one connection per group is tracked.
     *
     * @param groupIdentifier
     *     The identifier of the balancing connection group.
     *
     * @param connectionIdentifier
     *     The identifier of the connection to prefer.
     */
    public void preferConnection(String groupIdentifier, String connectionIdentifier) {
        preferredConnectionsByGroup.put(groupIdentifier, connectionIdentifier);
    }

    /**
     * Copies all per-group connection preferences from the given user into
     * this user. Called when a new ModeledAuthenticatedUser is created to
     * replace an existing one (e.g. on token refresh) so that session affinity
     * preferences established earlier in the session are not lost.
     *
     * @param other
     *     The ModeledAuthenticatedUser whose preferences should be copied.
     */
    public void copyPreferencesFrom(ModeledAuthenticatedUser other) {
        preferredConnectionsByGroup.putAll(other.preferredConnectionsByGroup);
    }

    @Override
    public String getIdentifier() {
        return user.getIdentifier();
    }

    @Override
    public void setIdentifier(String identifier) {
        user.setIdentifier(identifier);
    }


    /**
     * Returns the identifiers of all effective groups for this user, including
     * any parent groups reachable through the database group hierarchy from
     * externally-asserted memberships (e.g. SAML/SSO group claims), as well as
     * the user's own direct DB memberships (via entity_id). Skeleton users with
     * a null entity_id are also handled correctly.
     *
     * @return
     *     The set of effective groups for this user, whether inherited or
     *     direct.
     */
    @Override
    public Set<String> getEffectiveUserGroups() {
        return entityService.retrieveEffectiveGroups(user, super.getEffectiveUserGroups());
    }

    /**
     * Returns whether this user is effectively unrestricted by permissions,
     * such as a system administrator or an internal user operating via a
     * privileged UserContext. Permission inheritance via user groups is taken
     * into account.
     *
     * @return
     *     true if this user should be unrestricted by permissions, false
     *     otherwise.
     *
     * @throws GuacamoleException
     *     If an error occurs while determining whether permission restrictions
     *     apply to the user.
     */
    public boolean isPrivileged() throws GuacamoleException {
        return getUser().isPrivileged();
    }
    
}
