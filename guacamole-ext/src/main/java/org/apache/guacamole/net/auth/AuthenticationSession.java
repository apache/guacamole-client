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

package org.apache.guacamole.net.auth;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Representation of an in-progress authentication attempt.
 */
public class AuthenticationSession {

    /**
     * The absolute point in time after which this authentication session is
     * invalid. This value is a UNIX epoch timestamp, as may be returned by
     * {@link System#currentTimeMillis()}.
     */
    private final long expirationTimestamp;

    /**
     * Arbitrary session data associated with this authentication session.
     */
    private final Map<String, Object> sessionData;

    /**
     * Creates a new AuthenticationSession representing an in-progress
     * authentication attempt.
     *
     * @param expires
     *     The number of milliseconds that may elapse before this session must
     *     be considered invalid.
     */
    public AuthenticationSession(long expires) {
        this(new ConcurrentHashMap<>(), expires);
    }

    /**
     * Creates a new AuthenticationSession representing an in-progress
     * authentication attempt.
     *
     * @param sessionData
     *     A map containing the session data that should be associated with
     *     this authentication session.
     *
     * @param expires
     *     The number of milliseconds that may elapse before this session will
     *     be considered invalid.
     */
    public AuthenticationSession(Map<String,Object> sessionData, long expires) {
        this.expirationTimestamp = System.currentTimeMillis() + expires;
        this.sessionData = new ConcurrentHashMap<>(sessionData);
    }

    /**
     * Returns the session data associated with this authentication session.
     *
     * @return
     *     The map containing all session-specific data.
     */
    public Map<String, Object> getSession() {
        return sessionData;
    }

    /**
     * Returns the session data object identified by the given key, or null
     * if no such object exists.
     *
     * @param key
     *     The key of the object to return in the concurrent map.
     *
     * @return
     *     The session dat a object associated with the given key, or null if
     *     no value exists for that key.
     */
    public Object get(String key) {
        return sessionData.get(key);
    }

    /**
     * Returns the session data value associated with the specified key as a
     * String.
     *
     * If a value exists, its String representation is returned using
     * Object.toString().
     *
     * @param key
     *     The key identifying the session data value to return.
     *
     * @return
     *     The String representation of the associated value, or null if no
     *     value exists for the given key.
     */
    public String getString(String key) {
        Object obj = sessionData.get(key);
        return obj == null ? null : obj.toString();
    }

    /**
     * Stores or replaces a session data value associated with the specified
     * key.
     *
     * If the supplied key is null, no action is taken.
     *
     * If the supplied value is null, any existing value associated with the
     * key is removed from the session.
     *
     * @param key
     *     The key with which the value should be associated.
     *
     * @param value
     *     The value to store within the session data map, or null to remove
     *     any existing value associated with the key.
     */
    public void put(String key, Object value) {
        if (key != null) {
            if (value == null)
                sessionData.remove(key);
            else
                sessionData.put(key, value);
        }
    }

    /**
     * Returns whether this authentication session is still valid (has not yet
     * expired).
     *
     * @return
     *     true if this authentication session is still valid, false if it has
     *     expired.
     */
    public boolean isValid() {
        return System.currentTimeMillis() < expirationTimestamp;
    }

}
