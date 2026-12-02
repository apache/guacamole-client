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

package org.apache.guacamole.auth.sso;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.Map;
import org.apache.guacamole.net.auth.AuthenticationSession;

/**
 * Representation of an in-progress single sign-on (SSO) authentication attempt.
 *
 * This class extends AuthenticationSession with an arbitrary session data
 * store and an optional callback that can be used by an AuthenticationProvider
 * to determine whether the session remains valid.
 */
public class SSOAuthenticationSession extends AuthenticationSession {

    /**
     * Arbitrary session data associated with this authentication session.
     */
    private final Map<String, Object> sessionData;

    /**
     * Callback provided by the AuthenticationProvider that determines whether
     * this session remains valid based on the current session data.
     *
     * The callback receives the session data map and must return true if the
     * session should continue to be considered valid.
     */
    private Predicate<Map<String, Object>> validCallback;

    /**
     * Creates a new SSOAuthenticationSession representing an in-progress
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
    public SSOAuthenticationSession(Map<String,Object> sessionData, long expires) {
        super(expires);
        this.sessionData = new ConcurrentHashMap<>(sessionData);
    }

    /**
     * Creates a new SSOAuthenticationSession representing an in-progress
     * authentication attempt.
     *
     * The session is initialized with an empty session data map.
     *
     * @param expires
     *     The number of milliseconds that may elapse before this session will
     *     be considered invalid.
     */
    public SSOAuthenticationSession(long expires) {
        this(new ConcurrentHashMap<>(), expires);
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
     *     The session data object associated with the given key, or null if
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
     * Sets the callback used to determine whether this session remains valid.
     *
     * The supplied Predicate receives the current session data map and must
     * return true if the session should be considered valid.
     *
     * @param validCallback
     *     A Predicate that evaluates the current session data and returns
     *     true if the session remains valid.
     *
     *     Example:
     *
     *         session.setValidCallback(sessionData -> {
     *             Object identity = sessionData.get("id");
     *             return identity != null && !identity.toString().isEmpty();
     *         });
     */
    public void setValidCallback(Predicate<Map<String, Object>> validCallback) {
        this.validCallback = validCallback;
    }

    /**
     * Returns whether this authentication session is currently valid.
     *
     * A session is considered valid only if it has not expired and either no
     * validation callback has been provided or the configured validation
     * callback returns true.
     *
     * @return
     *     true if the session has not expired and passes all configured
     *     validation checks, otherwise false.
     */
    @Override
    public boolean isValid() {
        return super.isValid() && (validCallback == null || validCallback.test(sessionData));
    }
}
