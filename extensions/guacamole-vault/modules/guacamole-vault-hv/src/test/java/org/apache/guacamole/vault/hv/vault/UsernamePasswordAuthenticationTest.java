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

package org.apache.guacamole.vault.hv.vault;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import org.junit.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.support.VaultResponse;
import org.springframework.vault.support.VaultToken;
import org.springframework.web.client.RestTemplate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests parsing of user/password authentication responses.
 */
public class UsernamePasswordAuthenticationTest {

    /**
     * Verify that an explicit zero TTL is retained as a valid non-expiring token.
     *
     * @throws Exception
     *     If the test response cannot be deserialized.
     */
    @Test
    public void testExplicitZeroTtlIsAccepted() throws Exception {
        final VaultToken token = createAuthentication(
                "{\"auth\":{\"client_token\":\"token\","
                + "\"lease_duration\":0,\"renewable\":false}}").login();

        assertTrue(token instanceof LoginToken);
        assertEquals(Duration.ZERO, ((LoginToken) token).getLeaseDuration());
        assertFalse(((LoginToken) token).isRenewable());
    }

    /**
     * Verify that missing TTL metadata is rejected instead of becoming zero.
     *
     * @throws Exception
     *     If the test response cannot be deserialized.
     */
    @Test
    public void testMissingLeaseDurationIsRejected() throws Exception {
        final UsernamePasswordAuthentication authentication = createAuthentication(
                "{\"auth\":{\"client_token\":\"token\",\"renewable\":true}}");

        assertThrows(VaultException.class, authentication::login);
    }

    /**
     * Verify that missing renewable metadata is rejected.
     *
     * @throws Exception
     *     If the test response cannot be deserialized.
     */
    @Test
    public void testMissingRenewableStatusIsRejected() throws Exception {
        final UsernamePasswordAuthentication authentication = createAuthentication(
                "{\"auth\":{\"client_token\":\"token\",\"lease_duration\":60}}");

        assertThrows(VaultException.class, authentication::login);
    }

    /**
     * Verify that an empty client token is rejected.
     *
     * @throws Exception
     *     If the test response cannot be deserialized.
     */
    @Test
    public void testBlankClientTokenIsRejected() throws Exception {
        final UsernamePasswordAuthentication authentication = createAuthentication(
                "{\"auth\":{\"client_token\":\" \","
                + "\"lease_duration\":60,\"renewable\":true}}");

        assertThrows(VaultException.class, authentication::login);
    }

    /**
     * Verify that the username remains a single encoded path segment.
     *
     * @throws Exception
     *     If the test response cannot be deserialized.
     */
    @Test
    public void testUsernameIsEncodedAsPathSegment() throws Exception {
        final VaultResponse response = new ObjectMapper().readValue(
                "{\"auth\":{\"client_token\":\"token\","
                + "\"lease_duration\":60,\"renewable\":true}}",
                VaultResponse.class);
        final StubRestTemplate restTemplate = new StubRestTemplate(response);
        final UsernamePasswordAuthentication authentication =
                createAuthentication(response, "alice/bob?x=1#fragment", restTemplate);

        authentication.login();

        assertEquals("/v1/auth/userpass/login/alice%2Fbob%3Fx=1%23fragment",
                restTemplate.requestUri.getRawPath());
        assertNull(restTemplate.requestUri.getRawQuery());
        assertNull(restTemplate.requestUri.getRawFragment());
    }

    private UsernamePasswordAuthentication createAuthentication(final String responseJson)
            throws Exception {
        final VaultResponse response = new ObjectMapper().readValue(
                responseJson, VaultResponse.class);
        return createAuthentication(response, "test-user", new StubRestTemplate(response));
    }

    private UsernamePasswordAuthentication createAuthentication(final VaultResponse response,
            final String username, final StubRestTemplate restTemplate) {
        final UsernamePasswordAuthenticationOptions options =
                UsernamePasswordAuthenticationOptions.builder()
                        .username(username)
                        .password("test-password")
                        .build();

        return new UsernamePasswordAuthentication(
                options,
                VaultEndpoint.from(URI.create("http://localhost:8200")),
                restTemplate);
    }

    private static class StubRestTemplate extends RestTemplate {

        private final VaultResponse response;
        private URI requestUri;

        StubRestTemplate(final VaultResponse response) {
            this.response = response;
        }

        @Override
        public <T> ResponseEntity<T> postForEntity(final URI url, final Object request,
                final Class<T> responseType) {
            requestUri = url;
            return ResponseEntity.ok(responseType.cast(response));
        }

    }

}
