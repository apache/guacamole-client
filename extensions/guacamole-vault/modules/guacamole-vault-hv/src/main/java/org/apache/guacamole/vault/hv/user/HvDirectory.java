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

package org.apache.guacamole.vault.hv.user;

import java.util.Collection;
import java.util.stream.Collectors;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.net.auth.DelegatingDirectory;
import org.apache.guacamole.net.auth.Directory;
import org.apache.guacamole.net.auth.Identifiable;

/**
 * A Vault-specific directory decorator that exposes its underlying directory.
 */
public abstract class HvDirectory<T extends Identifiable>
        extends DelegatingDirectory<T> {

    /**
     * Create a new HvDirectory, delegating to the provided directory.
     *
     * @param directory
     *    The directory to delegate to.
     */
    public HvDirectory(final Directory<T> directory) {
        super(directory);
    }

    /**
     * Returns the directory to which this decorator delegates.
     *
     * @return
     *    The underlying directory.
     */
    public Directory<T> getUnderlyingDirectory() {
        return getDelegateDirectory();
    }

    /**
     * Process and return a potentially-modified version of the object
     * with the same identifier in the wrapped directory.
     *
     * @param object
     *     The object from the underlying directory.
     *
     * @return
     *     A potentially-modified version of the object with the same
     *     identifier in the wrapped directory.
     */
    protected abstract T wrap(T object);

    /**
     * Returns the wrapped object with the given identifier.
     *
     * @param identifier
     *     The identifier of the object to retrieve.
     *
     * @return
     *     The wrapped object, or {@code null} if no matching object exists.
     *
     * @throws GuacamoleException
     *     If the underlying directory cannot retrieve the object.
     */
    @Override
    public T get(final String identifier) throws GuacamoleException {

        // Process and return the object from the wrapped directory
        return wrap(super.get(identifier));

    }

    /**
     * Returns the wrapped objects with the given identifiers, omitting any
     * objects that do not exist.
     *
     * @param identifiers
     *     The identifiers of the objects to retrieve.
     *
     * @return
     *     The wrapped objects that exist in the underlying directory.
     *
     * @throws GuacamoleException
     *     If the underlying directory cannot retrieve the objects.
     */
    @Override
    public Collection<T> getAll(final Collection<String> identifiers)
            throws GuacamoleException {

        // Process and return each object from the wrapped directory
        return super.getAll(identifiers).stream()
            .map(superObject -> wrap(superObject))
            .filter(wrappedObject -> wrappedObject != null)
            .collect(Collectors.toList());

    }

}
