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

package org.apache.guacamole.auth.openid.conf;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import javax.ws.rs.core.UriBuilder;
import org.apache.guacamole.auth.openid.util.JsonUrlReader;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.environment.Environment;
import org.apache.guacamole.properties.URIGuacamoleProperty;
import org.jose4j.json.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Class for retrieving well-known endpoint data.
 */
@Singleton
public class OpenIDWellKnown {

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(OpenIDWellKnown.class);

    /**
     * The number of attempts to the well-known endpoint to get the values before giving up
     */
    private static final int MAX_ATTEMPTS = 24;

    /**
     * The delay between each attempt to well-known endpoint in seconds
     */
    private static final long DELAY_SECONDS = 5;
    
    /**
     * The getters of this class, except getWellKnownEndpoint need to wait for the
     * class to be fully initialized before returning. When this latch is zero the
     * class is ready.
     */
    private final CountDownLatch initializedLatch = new CountDownLatch(1);

    /**
     * The detected issuer
     */
    private String issuer = null;

    /**
     * The detected authorization endpoint
     */
    private URI authorization_endpoint = null;

    /**
     * The detected token endpoint
     */
    private URI token_endpoint = null;

    /**
     * The detected jwks_uri
     */
    private URI jwks_uri = null;

    /**
     * The Guacamole server environment.
     */
    @Inject
    private Environment environment;

    /**
     * The well-known endpoint (URI) of the OIDC service.
     */
    private static final URIGuacamoleProperty OPENID_WELL_KNOWN_ENDPOINT =
            new URIGuacamoleProperty() {

        @Override
        public String getName() { return "openid-well-known-endpoint"; }
    };

    /**
     * Returns the well-known endpoint (URI) of the OIDC service as
     * configured with guacamole.properties.
     *
     * @return
     *     The well-known endpoint of the OIDC service, as configured with
     *     guacamole.properties.
     *
     * @throws GuacamoleException
     *     If guacamole.properties cannot be parsed
     */
    private URI getWellKnownEndpoint() throws GuacamoleException {
        return environment.getProperty(OPENID_WELL_KNOWN_ENDPOINT);
    }
    
    /**
     * A function that waits for the latch to count down to zero before continuing
     */
    private void awaitInitialization() {
        try {
            initializedLatch.await();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("Unexpected interuption of OpenID Well Known data initialization");
        }
    }

    /**
     * Returns the issuer to expect for all received ID tokens, as configured
     * from the well-known endpoint.
     *
     * @return
     *     The issuer to expect for all received ID tokens, as returned by the
     *     well-known endpoint.
     */
    public String getIssuer() {
        awaitInitialization();
        return issuer;
    }

    /**
     * Returns the authorization endpoint (URI) of the OpenID service as
     * configured from the well-known endpoint.
     *
     * @return
     *     The authorization endpoint of the OpenID service, as returned by the
     *     well-known endpoint.
     */
    public URI getAuthorizationEndpoint() {
        awaitInitialization();
        return authorization_endpoint;
    }

    /**
     * Returns the token endpoint (URI) of the OpenID service as
     * configured from the well-known endpoint.
     *
     * @return
     *     The token endpoint of the OpenID service, as returned by the
     *     well-known endpoint.
     */
    public URI getTokenEndpoint() {
        awaitInitialization();
        return token_endpoint;
    }

    /**
     * Returns the endpoint (URI) of the JWKS service which defines how
     * received ID tokens (JWTs) shall be validated, as configured from
     * the well-known endpoint.
     *
     * @return
     *     The endpoint (URI) of the JWKS service which defines how received ID
     *     tokens (JWTs) shall be validated, as configured from the
     *     well-known endpoint.
     */
    public URI getJWKSEndpoint() {
        awaitInitialization();
        return jwks_uri;
    }

    /**
     * On injection, when the environment is non null, populates the OpenIDWellKnown 
     * class by reading the json from an OIDC well-known endpoint and saves these values
     * for later use. Use Guice to ensure environment exists before initializing.
     */
    @Inject
    public void init() {
        // Fast return if there is no well-known endpoint or its unreadable
        try {
            if (getWellKnownEndpoint() == null) {
                initializedLatch.countDown();
                return;
            }
        }
        catch (GuacamoleException e) {
            initializedLatch.countDown();
            return;
        }
    
        // Call to well-known endpoint might fail, so allow several tries before giving up.
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

        Runnable task = new Runnable() {
            int attempts = 0;

            private void retry(Throwable error) {
                logger.debug("Rejecting well-known endpoint: {}", error.getMessage());

                if (attempts >= MAX_ATTEMPTS) {
                    logger.info("Timeout on well-known endpoint");
                    scheduler.shutdown();
                    initializedLatch.countDown();
                }
                else
                    scheduler.schedule(this, DELAY_SECONDS, TimeUnit.SECONDS);
            }

            @Override
            public void run() {
                attempts++;

                try {
                    JsonUrlReader.get(getWellKnownEndpoint()).whenComplete((json, error) -> {
                        if (error != null) {
                            retry(error);
                            return;
                        }

                        try {
                            issuer = (String) json.get("issuer");
                            authorization_endpoint = UriBuilder.fromUri((String) json.get("authorization_endpoint")).build();
                            token_endpoint = UriBuilder.fromUri((String) json.get("token_endpoint")).build();
                            jwks_uri = UriBuilder.fromUri((String) json.get("jwks_uri")).build();

                            logger.info("OIDC well-known\n" +
                                        "  issuer                 : {}\n" +
                                        "  authorization_endpoint : {}\n" +
                                        "  token_endpoint         : {}\n" +
                                        "  jwks_uri               : {}\n",
                                        issuer, authorization_endpoint, token_endpoint, jwks_uri);

                            scheduler.shutdown();
                            initializedLatch.countDown();
                        }
                        catch (Exception e) {
                            retry(e);
                        }
                    });
                }
                catch (Exception e) {
                    retry(e);
                }
            }
        };

        scheduler.execute(task);
    }
}
