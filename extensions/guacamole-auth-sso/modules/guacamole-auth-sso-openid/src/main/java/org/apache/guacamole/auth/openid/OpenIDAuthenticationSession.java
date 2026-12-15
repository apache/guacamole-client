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

package org.apache.guacamole.auth.openid;

import org.apache.guacamole.net.auth.AuthenticationSession;

/**
 * Representation of an in-progress OpenID authentication attempt.
 */
public class OpenIDAuthenticationSession extends AuthenticationSession {

    /**
     * Creates a new AuthenticationSession representing an in-progress OpenID
     * authentication attempt.
     *
     * @param expires
     *     The number of milliseconds that may elapse before this session must
     *     be considered invalid.
     */
    public OpenIDAuthenticationSession(long expires) {
        super(expires);
    }

    /**
     * Store in PKCE verifier in the AuthenticationSession session map.
     *
     * @param verifier
     *     The PKCE challenge verifier to be stored
     */
    public void putVerifier(String verifier) {
        put("verifier", verifier);
    }

    /**
     * Returns the stored PKCE verifier
     *
     * @return
     *     The PKCE verifier
     */
    public String getVerifier() {
        return getString("verifier");
    }
}

