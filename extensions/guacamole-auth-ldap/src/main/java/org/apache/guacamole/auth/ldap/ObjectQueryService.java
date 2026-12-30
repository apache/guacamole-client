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

package org.apache.guacamole.auth.ldap;

import com.google.inject.Inject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.apache.directory.api.ldap.model.cursor.CursorException;
import org.apache.directory.api.ldap.model.cursor.SearchCursor;
import org.apache.directory.api.ldap.model.entry.Attribute;
import org.apache.directory.api.ldap.model.entry.Entry;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.exception.LdapInvalidAttributeValueException;
import org.apache.directory.api.ldap.model.filter.AndNode;
import org.apache.directory.api.ldap.model.filter.EqualityNode;
import org.apache.directory.api.ldap.model.filter.ExprNode;
import org.apache.directory.api.ldap.model.filter.OrNode;
import org.apache.directory.api.ldap.model.filter.PresenceNode;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.api.ldap.model.message.SearchRequest;
import org.apache.directory.api.ldap.model.message.SearchResultDone;
import org.apache.directory.api.ldap.model.message.controls.PagedResults;
import org.apache.directory.api.ldap.model.message.controls.PagedResultsImpl;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.ldap.client.api.LdapNetworkConnection;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.GuacamoleServerException;
import org.apache.guacamole.auth.ldap.conf.LDAPConfiguration;
import org.apache.guacamole.auth.ldap.conf.LDAPGuacamoleProperties;
import org.apache.guacamole.net.auth.Identifiable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Service for executing queries against an LDAP directory intended to retrieve
 * Guacamole-related objects. Referrals are automatically handled. Convenience
 * functions are provided for generating the LDAP queries typically required
 * for retrieving Guacamole objects, as well as for converting the results of a
 * query into a {@link Map} of Guacamole objects.
 */
public class ObjectQueryService {

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(ObjectQueryService.class);

    /**
     * The maximum number of results to request from the LDAP server at once.
     * If the configuration of the LDAP server being queried allows more
     * results than this, those results are retrieved as multiple pages. This
     * is the maximum number of results that Active Directory returns in
     * response to any one request by default.
     */
    private static final int PAGE_SIZE = 1000;

    /**
     * All result codes which may indicate that an LDAP server has refused to
     * perform a search only because results were requested in pages.
     */
    private static final Set<ResultCodeEnum> PAGING_REFUSED = Collections.unmodifiableSet(EnumSet.of(
        ResultCodeEnum.ADMIN_LIMIT_EXCEEDED,
        ResultCodeEnum.UNAVAILABLE_CRITICAL_EXTENSION,
        ResultCodeEnum.UNWILLING_TO_PERFORM
    ));

    /**
     * Service for connecting to LDAP directory.
     */
    @Inject
    private LDAPConnectionService ldapService;

    /**
     * Returns the identifier of the object represented by the given LDAP
     * entry. Multiple attributes may be declared as containing the identifier
     * of the object when present on an LDAP entry. If multiple such attributes
     * are present on the same LDAP entry, the value of the attribute with
     * highest priority is used. If multiple copies of the same attribute are
     * present on the same LDAPentry, the first value of that attribute is
     * used.
     *
     * @param entry
     *     The entry representing the Guacamole object whose unique identifier
     *     should be determined.
     *
     * @param attributes
     *     A collection of all attributes which may be used to specify the
     *     unique identifier of the Guacamole object represented by an LDAP
     *     entry, in order of decreasing priority.
     *
     * @return
     *     The identifier of the object represented by the given LDAP entry, or
     *     null if no attributes declared as containing the identifier of the
     *     object are present on the entry.
     * 
     * @throws LdapInvalidAttributeValueException
     *     If an error occurs retrieving the value of the identifier attribute.
     */
    public String getIdentifier(Entry entry, Collection<String> attributes) 
            throws LdapInvalidAttributeValueException {

        // Retrieve the first value of the highest priority identifier attribute
        for (String identifierAttribute : attributes) {
            Attribute identifier = entry.get(identifierAttribute);
            if (identifier != null)
                return identifier.getString();
        }

        // No identifier attribute is present on the entry
        return null;

    }

    /**
     * Generates a properly-escaped LDAP query which finds all objects which
     * match the given LDAP filter and which have at least one of the given
     * attributes set to the specified value.
     *
     * @param filter
     *     The LDAP filter to apply to reduce the results of the query in
     *     addition to testing the values of the given attributes.
     *
     * @param attributes
     *     A collection of all attributes to test for equivalence to the given
     *     value, in order of decreasing priority.
     *
     * @param attributeValue
     *     The value that the resulting LDAP query should search for within the
     *     attributes of objects within the LDAP directory. If null, the
     *     resulting LDAP query will search for the presence of at least one of
     *     the given attributes on each object, regardless of the value of
     *     those attributes.
     *
     * @return
     *     An LDAP query which will search for arbitrary LDAP objects having at
     *     least one of the given attributes set to the specified value.
     */
    public ExprNode generateQuery(ExprNode filter,
            Collection<String> attributes, String attributeValue) {

        // Build LDAP query for objects having at least one attribute and with
        // the given search filter
        AndNode searchFilter = new AndNode();
        searchFilter.addNode(filter);

        // If no attributes provided, we're done.
        if (attributes.size() < 1)
            return searchFilter;

        // Include all attributes within OR clause
        OrNode attributeFilter = new OrNode();

        // If value is defined, check each attribute for that value.
        if (attributeValue != null) {
            attributes.forEach(attribute ->
                attributeFilter.addNode(new EqualityNode(attribute,
                        attributeValue))
            );
        }
        
        // If no value is defined, just check for presence of attribute.
        else {
            attributes.forEach(attribute ->
                attributeFilter.addNode(new PresenceNode(attribute))
            );            
        }

        searchFilter.addNode(attributeFilter);

        logger.trace("Sending LDAP filter: \"{}\"", searchFilter.toString());
        
        return searchFilter;

    }

    /**
     * Returns the cookie that must be sent to the LDAP server to retrieve the
     * page of search results following the page that ended with the given
     * response.
     *
     * @param response
     *     The response received from the LDAP server after all results within
     *     the current page, or null if there was no such response.
     *
     * @return
     *     The cookie that must be sent to retrieve the next page of results,
     *     or null if there are no further pages, including if the results were
     *     not paged at all.
     */
    private byte[] getNextPageCookie(SearchResultDone response) {

        if (response == null)
            return null;

        PagedResults paging = (PagedResults) response.getControl(PagedResults.OID);
        if (paging == null)
            return null;

        // Any cookie sent with an error does not refer to a further page
        if (response.getLdapResult().getResultCode() != ResultCodeEnum.SUCCESS)
            return null;

        // The absence of further pages is represented by an empty cookie
        byte[] cookie = paging.getCookie();
        return cookie != null && cookie.length > 0 ? cookie : null;

    }

    /**
     * Executes an arbitrary LDAP query using the given connection, returning a
     * list of all results. Only objects beneath the given base DN are
     * included in the search.
     *
     * @param config
     *     The configuration of the LDAP server being queried.
     *
     * @param ldapConnection
     *     The current connection to the LDAP server, associated with the
     *     current user.
     *
     * @param baseDN
     *     The base DN to search using the given LDAP query.
     *
     * @param query
     *     The LDAP query to execute.
     * 
     * @param searchHop
     *     The current level of referral depth for this search, used for
     *     limiting the maximum depth to which referrals can go.
     * 
     * @param attributes
     *     A collection of the names of attributes that should be retrieved
     *     from LDAP entries returned by the search, or null if all available
     *     attributes should be returned.
     *
     * @return
     *     A list of all results accessible to the user currently bound under
     *     the given LDAP connection.
     *
     * @throws GuacamoleException
     *     If an error occurs executing the query, or if configuration
     *     information required to execute the query cannot be read from
     *     guacamole.properties.
     */
    public List<Entry> search(LDAPConfiguration config,
            LdapNetworkConnection ldapConnection, Dn baseDN, ExprNode query,
            int searchHop, Collection<String> attributes)
            throws GuacamoleException {

        // Refuse to follow referrals if limit has been reached
        int maxHops = config.getMaxReferralHops();
        if (searchHop >= maxHops) {
            logger.debug("Refusing to follow further referrals as the maximum "
                    + "number of referral hops ({}) has been reached. LDAP "
                    + "search results may be incomplete. If further referrals "
                    + "should be followed, consider setting the \"{}\" "
                    + "property to a larger value.", maxHops, LDAPGuacamoleProperties.LDAP_MAX_REFERRAL_HOPS.getName());
            return Collections.emptyList();
        }

        logger.debug("Searching \"{}\" for objects matching \"{}\".", baseDN, query);

        // Search within subtree of given base DN
        SearchRequest request = ldapService.getSearchRequest(config, baseDN, query);
        if (attributes != null)
            request.addAttributes(attributes.toArray(new String[0]));

        // Request results in pages if more results are allowed than the server
        // may be willing to return in response to a single request
        int maxResults = config.getMaxResults();
        PagedResults paging = null;
        if (maxResults == 0 || maxResults > PAGE_SIZE) {
            paging = new PagedResultsImpl();
            paging.setSize(PAGE_SIZE);
            request.addControl(paging);
        }

        // Produce list of all entries in the search result, automatically
        // following referrals if configured to do so
        List<Entry> entries = new ArrayList<>();
        int received = 0;
        boolean searchAgain;
        do {
            try (SearchCursor results = ldapConnection.search(request)) {

                while (results.next()) {

                    // Add entry directly if no referral is involved
                    if (results.isEntry()) {
                        entries.add(results.getEntry());
                        received++;
                    }

                    // If a referral must be followed to obtain further results,
                    // retrieval of those results depends on whether such referral
                    // following is enabled
                    else if (results.isReferral()) {

                        // Follow received referrals only if configured to do so
                        if (request.isFollowReferrals()) {
                            for (String url : results.getReferral().getLdapUrls()) {

                                // Connect to referred LDAP server to retrieve further results, ensuring the network
                                // connection is always closed when it will no longer be used
                                try (LdapNetworkConnection referralConnection = ldapService.bindAs(config, url, ldapConnection)) {
                                    if (referralConnection != null) {
                                        logger.debug("Following referral to \"{}\"...", url);
                                        entries.addAll(search(config, referralConnection, baseDN, query, searchHop + 1, attributes));
                                    }
                                    else
                                        logger.debug("Could not bind with LDAP "
                                                + "server indicated by referral "
                                                + "URL \"{}\".", url);
                                }
                                catch (GuacamoleException e) {
                                    logger.warn("Referral to \"{}\" could not be followed: {}", url, e.getMessage(), e);
                                }

                            }
                        }

                        // Log if referrals may be applicable but they aren't being
                        // followed
                        else
                            logger.debug("Referrals to one or more other LDAP "
                                    + "servers were received but are being "
                                    + "ignored because following of referrals is "
                                    + "not enabled. If referrals must be "
                                    + "followed, consider setting the \"{}\" "
                                    + "property to \"true\".", LDAPGuacamoleProperties.LDAP_FOLLOW_REFERRALS.getName());

                    }

                }

                SearchResultDone done = results.getSearchResultDone();
                ResultCodeEnum result = done != null ? done.getLdapResult().getResultCode() : null;
                boolean limitReached = maxResults != 0 && received >= maxResults;

                // Continue with the next page, if any, without exceeding the
                // configured maximum number of results
                byte[] cookie = getNextPageCookie(done);
                searchAgain = cookie != null && !limitReached;
                if (searchAgain) {
                    paging.setCookie(cookie);
                    if (maxResults != 0)
                        paging.setSize(Math.min(PAGE_SIZE, maxResults - received));
                }

                // Search without paging if the server refuses paged searches
                // (OpenLDAP, for example, can be configured to do so)
                else if (paging != null && entries.isEmpty() && PAGING_REFUSED.contains(result)) {
                    logger.debug("Paged search of \"{}\" was refused by the LDAP "
                            + "server ({}). Retrying without paging.", baseDN, result);
                    request.removeControl(paging);
                    paging = null;
                    searchAgain = true;
                }

                // Warn if the server failed to provide all pages
                else if (paging != null && !limitReached && received > 0
                        && result != ResultCodeEnum.SUCCESS)
                    logger.warn("LDAP search results for \"{}\" are incomplete. "
                            + "The LDAP server stopped after {} result(s): {}",
                            baseDN, received, result);

                // Do not continue if the connection has been lost, as the LDAP
                // API would silently reconnect without binding again
                if (searchAgain && !ldapConnection.isConnected()) {
                    logger.warn("LDAP search results for \"{}\" are incomplete. "
                            + "The connection to the LDAP server was lost "
                            + "after {} result(s).", baseDN, received);
                    searchAgain = false;
                }

            }
            catch (CursorException | IOException | LdapException e) {
                throw new GuacamoleServerException("Unable to query list of "
                        + "objects from LDAP directory: " + e.getMessage(), e);
            }
        } while (searchAgain);

        return entries;

    }

    /**
     * Executes the query which would be returned by generateQuery() using the
     * given connection, returning a list of all results. Only objects beneath
     * the given base DN are included in the search.
     *
     * @param config
     *     The configuration of the LDAP server being queried.
     *
     * @param ldapConnection
     *     The current connection to the LDAP server, associated with the
     *     current user.
     *
     * @param baseDN
     *     The base DN to search using the given LDAP query.
     *
     * @param filter
     *     The LDAP filter to apply to reduce the results of the query in
     *     addition to testing the values of the given attributes.
     *
     * @param filterAttributes
     *     A collection of all attributes to test for equivalence to the given
     *     value, in order of decreasing priority.
     *
     * @param filterValue
     *     The value that should be searched search for within the attributes
     *     of objects within the LDAP directory. If null, the search will test
     *     only for the presence of at least one of the given attributes on
     *     each object, regardless of the value of those attributes.
     * 
     * @param attributes
     *     A collection of the names of attributes that should be retrieved
     *     from LDAP entries returned by the search, or null if all available
     *     attributes should be returned.
     *
     * @return
     *     A list of all results accessible to the user currently bound under
     *     the given LDAP connection.
     *
     * @throws GuacamoleException
     *     If an error occurs executing the query, or if configuration
     *     information required to execute the query cannot be read from
     *     guacamole.properties.
     */
    public List<Entry> search(LDAPConfiguration config,
            LdapNetworkConnection ldapConnection, Dn baseDN, ExprNode filter,
            Collection<String> filterAttributes, String filterValue,
            Collection<String> attributes) throws GuacamoleException {
        ExprNode query = generateQuery(filter, filterAttributes, filterValue);
        return search(config, ldapConnection, baseDN, query, 0, attributes);
    }

    /**
     * Converts a given list of LDAP entries to a {@link Map} of Guacamole
     * objects stored by their identifiers.
     *
     * @param <ObjectType>
     *     The type of object to store within the {@link Map}.
     *
     * @param entries
     *     A list of LDAP entries to convert to Guacamole objects.
     *
     * @param mapper
     *     A mapping function which converts a given LDAP entry to its
     *     corresponding Guacamole object. If the LDAP entry cannot be
     *     converted, null should be returned.
     *
     * @return
     *     A new {@link Map} containing Guacamole object versions of each of
     *     the given LDAP entries, where each object is stored within the
     *     {@link Map} under its corresponding identifier.
     */
    public <ObjectType extends Identifiable> Map<String, ObjectType>
        asMap(List<Entry> entries, Function<Entry, ObjectType> mapper) {

        // Convert each entry to the corresponding Guacamole API object
        Map<String, ObjectType> objects = new HashMap<>(entries.size());
        for (Entry entry : entries) {

            ObjectType object = mapper.apply(entry);
            if (object == null) {
                logger.debug("Ignoring object \"{}\".", entry.getDn().toString());
                continue;
            }

            // Attempt to add object to map, warning if the object appears
            // to be a duplicate
            String identifier = object.getIdentifier();
            if (objects.putIfAbsent(identifier, object) != null)
                logger.warn("Multiple objects ambiguously map to the "
                        + "same identifier (\"{}\"). Ignoring \"{}\" as "
                        + "a duplicate.", identifier, entry.getDn().toString());

        }

        return objects;

    }

}
