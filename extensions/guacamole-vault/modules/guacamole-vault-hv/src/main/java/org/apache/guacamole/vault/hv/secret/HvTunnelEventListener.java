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

import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.event.ApplicationShutdownEvent;
import org.apache.guacamole.net.event.TunnelCloseEvent;
import org.apache.guacamole.net.event.TunnelConnectEvent;
import org.apache.guacamole.net.event.listener.Listener;

/**
 * Listens for tunnel connect and close events and passes them to
 * {@link HvClientProvider} to check whether they correspond to an active LDAP
 * service account connection.
 */
public class HvTunnelEventListener implements Listener {

    /**
     * Creates a new event listener.
     */
    public HvTunnelEventListener() { 
        // Constructor deliberately empty
    }

    /**
     * Updates LDAP sessions when tunnels connect or close. A connect event
     * associates a checked-out session with its tunnel so that a later close
     * event can check the session back in.
     *
     * @param event
     *     The event to handle.
     *
     * @throws GuacamoleException
     *     If handling the event fails.
     */
    @Override
    public void handleEvent(final Object event) throws GuacamoleException {
        if (event instanceof ApplicationShutdownEvent) {
            HvClientProvider.shutdown();
        }
        else if (event instanceof TunnelConnectEvent || event instanceof TunnelCloseEvent) {
            HvClientProvider.treatLdapSession(event);
        }
    }
}
