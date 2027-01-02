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

package org.apache.guacamole.auth.openid.util;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.jose4j.json.JsonUtil;
import org.jose4j.lang.JoseException;

/**
 * Utility for asynchronously retrieving JSON from OpenID endpoints.
 */
public final class JsonUrlReader {

    /**
     * A shared HttpClient used for all asynchronous requests 
     */
    private static final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * Class to GET and POST to a URL and read the returned JSON. This class should
     * not be instantiated.
     */            
    private JsonUrlReader() {}

    /**
     * Fetches JSON from the given endpoint using GET.
     *
     * @param uri
     *     The endpoint URI.
     *
     * @return
     *     A future containing the decoded JSON response.
     *
     * @throws IOException
     *     If the URI is missing or invalid.
     *
     * @throws JoseException
     *     If JSON returned can not be parsed.
     *
     */
    public static CompletableFuture<Map<String, Object>> get(URI uri) throws IOException {
        return fetch(request(uri).GET().build());
    }

    /**
     * Posts a form-encoded request body and fetches the JSON response.
     *
     * @param uri
     *     The endpoint URI.
     *
     * @param form
     *     The URL-encoded form body.
     *
     * @return
     *     A future containing the decoded JSON response.
     *
     * @throws IOException
     *     If the URI is missing or invalid.
     *
     * @throws JoseException
     *     If JSON returned can not be parsed.
     */
    public static CompletableFuture<Map<String, Object>> postForm(URI uri, String form)
            throws IOException {
        HttpRequest request = request(uri)
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        return fetch(request);
    }

    /**
     * Creates a builder for an HTTP request to the given endpoint, applying
     * the timeout used by requests sent through this utility. The caller is
     * responsible for selecting the HTTP method, adding any headers or body,
     * and building the final request.
     *
     * @param uri
     *     The absolute URI of the HTTP endpoint.
     *
     * @return
     *     A builder initialized with the endpoint URI and the standard
     *     per-request timeout.
     *
     * @throws IOException
     *     If the URI is null or empty.
     *
     * @throws IllegalArgumentException
     *     If the URI cannot be used to construct an HTTP request.
     */
    private static HttpRequest.Builder request(URI uri) throws IOException {
        if (uri == null || uri.toString().isEmpty()) {
            throw new IOException("Missing URL");
        }
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30));
    }

    /**
     * Sends the given HTTP request asynchronously and decodes its response
     * body as a JSON object using UTF-8. Only successful (2xx) HTTP responses
     * are parsed. The response body is not logged, as it may contain
     * authentication tokens or other sensitive values.
     *
     * The returned future completes exceptionally if the request fails,
     * the server returns a non-2xx status, or the response body is not valid
     * JSON. HTTP status failures include the status code but not the response
     * body.
     *
     * @param request
     *     The fully configured HTTP request to send.
     *
     * @return
     *     A future that completes with the parsed JSON object, or
     *     exceptionally if sending or processing the response fails.
     */    
    private static CompletableFuture<Map<String, Object>> fetch(HttpRequest request) {
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new java.util.concurrent.CompletionException(
                                new IOException("Unexpected HTTP status: " + response.statusCode()));
                    }

                    try {
                        return JsonUtil.parseJson(response.body());
                    }
                    catch (JoseException e) {
                        throw new java.util.concurrent.CompletionException(e);
                    }
                });
    }
}
