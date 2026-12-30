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

import com.google.inject.Guice;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.directory.api.ldap.model.cursor.SearchCursor;
import org.apache.directory.api.ldap.model.entry.DefaultEntry;
import org.apache.directory.api.ldap.model.entry.Entry;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.filter.PresenceNode;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.api.ldap.model.message.SearchRequest;
import org.apache.directory.api.ldap.model.message.SearchResultDone;
import org.apache.directory.api.ldap.model.message.SearchResultDoneImpl;
import org.apache.directory.api.ldap.model.message.SearchResultEntry;
import org.apache.directory.api.ldap.model.message.SearchResultEntryImpl;
import org.apache.directory.api.ldap.model.message.controls.PagedResults;
import org.apache.directory.api.ldap.model.message.controls.PagedResultsImpl;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.ldap.client.api.LdapNetworkConnection;
import org.apache.directory.ldap.client.api.SearchCursorImpl;
import org.apache.directory.ldap.client.api.future.SearchFuture;
import org.apache.guacamole.auth.ldap.conf.DefaultLDAPConfiguration;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Tests that verify ObjectQueryService retrieves all allowed search results,
 * regardless of how many of those results the LDAP server is willing to return
 * in response to a single request.
 */
public class ObjectQueryServiceTest {

    /**
     * The number of entries present within the simulated LDAP directory.
     */
    private static final int ENTRIES = 2500;

    /**
     * The maximum number of entries that the simulated LDAP server will return
     * in response to a single request, as enforced by default by Active
     * Directory.
     */
    private static final int SERVER_LIMIT = 1000;

    /**
     * The degree to which a simulated LDAP server supports paged searches. If
     * DISCONNECTS, the server supports paged searches but closes the
     * connection after the first page.
     */
    private enum PagingSupport { SUPPORTED, IGNORED, REFUSED, DISCONNECTS }

    /**
     * Connection to a simulated LDAP server which returns no more than
     * SERVER_LIMIT entries in response to any one request.
     */
    private static class TestConnection extends LdapNetworkConnection {

        /**
         * The degree to which this server supports paged searches.
         */
        private final PagingSupport support;

        /**
         * The number of search requests received.
         */
        private int requests = 0;

        /**
         * Creates a new connection to a simulated LDAP server.
         *
         * @param support
         *     The degree to which the server supports paged searches.
         */
        private TestConnection(PagingSupport support) {
            this.support = support;
        }

        @Override
        public boolean isConnected() {
            return support != PagingSupport.DISCONNECTS || requests == 0;
        }

        @Override
        public SearchCursor search(SearchRequest request) throws LdapException {

            requests++;

            SearchFuture future = new SearchFuture(this, requests);
            SearchResultDone done = new SearchResultDoneImpl(requests);
            PagedResults paging = (PagedResults) request.getControl(PagedResults.OID);

            int start = 0;
            int end = Math.min(ENTRIES, SERVER_LIMIT);
            if (request.getSizeLimit() != 0)
                end = (int) Math.min(end, request.getSizeLimit());

            ResultCodeEnum result = end < ENTRIES
                    ? ResultCodeEnum.SIZE_LIMIT_EXCEEDED : ResultCodeEnum.SUCCESS;

            if (paging != null && support == PagingSupport.REFUSED) {
                end = 0;
                result = ResultCodeEnum.ADMIN_LIMIT_EXCEEDED;
            }

            // The cookie sent by this server is simply the index of the first
            // entry of the next page
            else if (paging != null && support != PagingSupport.IGNORED) {

                byte[] cookie = paging.getCookie();
                if (cookie != null && cookie.length > 0)
                    start = Integer.parseInt(new String(cookie, StandardCharsets.US_ASCII));

                end = Math.min(ENTRIES, start + Math.min(paging.getSize(), SERVER_LIMIT));
                result = ResultCodeEnum.SUCCESS;

                PagedResults response = new PagedResultsImpl();
                response.setCookie(end < ENTRIES
                        ? Integer.toString(end).getBytes(StandardCharsets.US_ASCII)
                        : new byte[0]);
                done.addControl(response);

            }

            try {
                for (int i = start; i < end; i++) {
                    SearchResultEntry entry = new SearchResultEntryImpl(requests);
                    entry.setEntry(new DefaultEntry("uid=" + i + ",dc=example,dc=net"));
                    future.set(entry);
                }
                done.getLdapResult().setResultCode(result);
                future.set(done);
            }
            catch (InterruptedException e) {
                throw new LdapException(e);
            }

            return new SearchCursorImpl(future, 5, TimeUnit.SECONDS);

        }

    }

    /**
     * Searches the simulated LDAP directory, verifying that the expected
     * entries are returned, in order and without duplicates, and that the
     * expected number of requests were needed to do so.
     *
     * @param support
     *     The degree to which the LDAP server supports paged searches.
     *
     * @param maxResults
     *     The configured maximum number of search results.
     *
     * @param expectedEntries
     *     The number of entries that should be returned.
     *
     * @param expectedRequests
     *     The number of requests that should be sent to the LDAP server.
     *
     * @throws Exception
     *     If the search unexpectedly fails.
     */
    private void verifySearch(PagingSupport support, int maxResults,
            int expectedEntries, int expectedRequests) throws Exception {

        ObjectQueryService queryService = Guice.createInjector()
                .getInstance(ObjectQueryService.class);

        TestConnection connection = new TestConnection(support);
        List<Entry> entries = queryService.search(new DefaultLDAPConfiguration() {

            @Override
            public int getMaxResults() {
                return maxResults;
            }

        }, connection, new Dn("dc=example,dc=net"), new PresenceNode("uid"), 0,
                Collections.singletonList("uid"));

        assertEquals(expectedEntries, entries.size());
        for (int i = 0; i < expectedEntries; i++)
            assertEquals("uid=" + i + ",dc=example,dc=net", entries.get(i).getDn().getName());

        assertEquals(expectedRequests, connection.requests);

    }

    /**
     * Verifies that all results are retrieved if the configured maximum allows
     * this, even if there are more results than the server will return in
     * response to a single request.
     */
    @Test
    public void testAllPagesRetrieved() throws Exception {
        verifySearch(PagingSupport.SUPPORTED, 5000, ENTRIES, 3);
        verifySearch(PagingSupport.SUPPORTED, ENTRIES, ENTRIES, 3);
        verifySearch(PagingSupport.SUPPORTED, 0, ENTRIES, 3);
    }

    /**
     * Verifies that the configured maximum number of results is not exceeded.
     */
    @Test
    public void testMaxResultsEnforced() throws Exception {
        verifySearch(PagingSupport.SUPPORTED, 300, 300, 1);
        verifySearch(PagingSupport.SUPPORTED, 1000, 1000, 1);
        verifySearch(PagingSupport.SUPPORTED, 1001, 1001, 2);
        verifySearch(PagingSupport.SUPPORTED, 2000, 2000, 2);
    }

    /**
     * Verifies that servers which do not support or do not allow paging still
     * return as many results as they would for a normal search.
     */
    @Test
    public void testPagingUnavailable() throws Exception {
        verifySearch(PagingSupport.IGNORED, 5000, SERVER_LIMIT, 1);
        verifySearch(PagingSupport.REFUSED, 5000, SERVER_LIMIT, 2);
    }

    /**
     * Verifies that no further pages are requested once the connection has
     * been lost, as those requests would be sent over a new connection that is
     * not bound as any user.
     */
    @Test
    public void testConnectionLost() throws Exception {
        verifySearch(PagingSupport.DISCONNECTS, 5000, SERVER_LIMIT, 1);
    }

}
