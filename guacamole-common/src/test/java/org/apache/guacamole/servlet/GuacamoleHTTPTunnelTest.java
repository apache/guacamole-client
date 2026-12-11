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

package org.apache.guacamole.servlet;

import org.apache.guacamole.net.SimpleGuacamoleTunnel;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests activity tracking for HTTP tunnels.
 */
public class GuacamoleHTTPTunnelTest {

    /**
     * Verifies that a new tunnel is marked as recently accessed before the
     * client sends its first read or write request.
     */
    @Test
    public void testNewTunnelHasInitialAccessTime() {
        long startTime = System.currentTimeMillis();
        GuacamoleHTTPTunnel tunnel = new GuacamoleHTTPTunnel(new SimpleGuacamoleTunnel(null));

        Assert.assertTrue("A new HTTP tunnel must have an initial access time.",
                tunnel.getLastAccessedTime() >= startTime);
    }

}
