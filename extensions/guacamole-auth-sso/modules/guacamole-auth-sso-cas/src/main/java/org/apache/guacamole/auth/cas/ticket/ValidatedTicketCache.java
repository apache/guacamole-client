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

package org.apache.guacamole.auth.cas.ticket;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.inject.Singleton;
import java.util.concurrent.TimeUnit;

/**
 * In-memory record of the CAS tickets that this Guacamole instance has
 * successfully validated. A ticket that the CAS server rejects is only treated
 * as a stale, resubmitted ticket (and answered with a redirect to CAS for a
 * new ticket) if it is recorded here. A ticket that was never validated by
 * this instance, such as a fresh ticket that CAS rejects because of a
 * configuration problem, is therefore never answered with a redirect, which
 * rules out a redirect loop between Guacamole and CAS.
 */
@Singleton
public class ValidatedTicketCache {

    /**
     * How long a validated ticket is remembered, in days. A browser tab may
     * resubmit its ticket long after the login, for example after a laptop
     * has been asleep over a weekend.
     */
    private static final long TICKET_LIFETIME_DAYS = 7;

    /**
     * The maximum number of tickets remembered. Each entry is a short string,
     * so this bounds memory use to a few megabytes.
     */
    private static final long MAX_TICKETS = 100000;

    /**
     * The validated tickets. Values are unused.
     */
    private final Cache<String, Boolean> tickets = CacheBuilder.newBuilder()
            .expireAfterWrite(TICKET_LIFETIME_DAYS, TimeUnit.DAYS)
            .maximumSize(MAX_TICKETS)
            .build();

    /**
     * Records that the given ticket has been successfully validated by the
     * CAS server.
     *
     * @param ticket
     *     The validated ticket.
     */
    public void add(String ticket) {
        tickets.put(ticket, Boolean.TRUE);
    }

    /**
     * Returns whether the given ticket has previously been successfully
     * validated by this Guacamole instance.
     *
     * @param ticket
     *     The ticket to look up.
     *
     * @return
     *     true if the ticket was validated earlier, false otherwise.
     */
    public boolean contains(String ticket) {
        return tickets.getIfPresent(ticket) != null;
    }

}
