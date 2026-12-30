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

package org.apache.guacamole.rest.connection;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import org.apache.guacamole.GuacamoleClientException;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.auth.Connection;
import org.apache.guacamole.net.auth.UserContext;
import org.apache.guacamole.protocol.GuacamoleConfiguration;
import org.apache.guacamole.rest.directory.DirectoryObjectTranslator;

/**
 * Translator which converts between Connection objects and APIConnection
 * objects.
 */
public class ConnectionObjectTranslator
        extends DirectoryObjectTranslator<Connection, APIConnection> {

    @Override
    public APIConnection toExternalObject(Connection object)
            throws GuacamoleException {
        return new APIConnection(object);
    }

    @Override
    public Connection toInternalObject(APIConnection object) {
        return new APIConnectionWrapper(object);
    }

    @Override
    public void applyExternalChanges(Connection existingObject,
            APIConnection object) {

        // Build updated configuration
        GuacamoleConfiguration config = new GuacamoleConfiguration();
        config.setProtocol(object.getProtocol());
        config.setParameters(object.getParameters());

        // Update the connection
        existingObject.setConfiguration(config);
        existingObject.setParentIdentifier(object.getParentIdentifier());
        existingObject.setName(object.getName());
        existingObject.setAttributes(object.getAttributes());

    }

    @Override
    public void filterExternalObject(UserContext userContext,
            Connection existingObject, APIConnection object)
            throws GuacamoleException {

        // Keep provider-specific attributes restricted to the declared schema.
        Map<String, String> attributes = filterAttributes(
                userContext.getConnectionAttributes(), object.getAttributes());

        // A web link is opened directly by the browser. Only its public
        // destination may be read without access to connection parameters.
        if ("web-link".equals(object.getProtocol())) {
            String destination = object.getAttributes().get("web-link-url");
            if (destination == null)
                throw new GuacamoleClientException("Missing web link URL.");

            try {
                URI url = new URI(destination);
                if (!("http".equalsIgnoreCase(url.getScheme())
                        || "https".equalsIgnoreCase(url.getScheme()))
                        || url.getHost() == null || url.getRawUserInfo() != null)
                    throw new GuacamoleClientException("Invalid web link URL.");
            }
            catch (URISyntaxException e) {
                throw new GuacamoleClientException("Invalid web link URL.");
            }

            attributes.put("web-link-url", destination);
        }

        // Explicitly remove the old destination when changing protocol.
        else if (existingObject != null && "web-link".equals(
                existingObject.getConfiguration().getProtocol()))
            attributes.put("web-link-url", null);

        object.setAttributes(attributes);

    }

}
