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

/**
 * Requests a terminal snapshot through a user-specific pipe.
 *
 * @param {ManagedClient} target
 *     The terminal connection.
 * @param {String} name
 *     The pipe selecting the screen, history or a search result.
 *
 * @return {Promise.<Object>}
 *     A promise resolving to rows, cell metrics and scroll bounds.
 */
export function snapshot(target, name) {
    return new Promise((resolve, reject) => {
        const handlers = target.deferredPipeStreamHandlers;
        if (handlers[name])
            return reject(new Error('Request in progress'));
        const timer = setTimeout(() => finish(null), 15000);

        /**
         * Release the request and validate a complete response.
         *
         * @param {String|null} data
         *     The snapshot or null on failure.
         */
        function finish(data) {
            if (handlers[name] !== receive)
                return;

            clearTimeout(timer);
            delete handlers[name];
            pipe.sendEnd();
            if (!data)
                return reject(new Error('Terminal text unavailable'));

            const rows = data.split('\n');
            const header = rows.shift().split(' ');
            const [margin, width, height, limited, first, top, shared] =
                    header.map(Number);
            if (rows.pop() !== '' || !rows.length || header.length !== 7
                    || header.some(field => !/^\d+$/.test(field)
                        || !Number.isSafeInteger(Number(field)))
                    || !width || !height || limited > 1 || shared > 1
                    || rows.some(row => !/^[+-]/.test(row)))
                return reject(new Error('Invalid terminal snapshot'));

            const display = target.client.getDisplay();
            // Exclude the terminal scrollbar and both margins.
            const pixels = display.getWidth() - 16 - 2 * margin;
            const columns = Math.max(0, Math.floor(pixels / width));
            const lines = Math.max(0, Math.floor(
                    (display.getHeight() - 2 * margin) / height));
            const live = name === 'terminal-history' ? rows.length - lines : 0;

            // The active buffer may still contain cells beyond its new right
            // edge after a resize. Exclude them before joining wrapped lines.
            // Preserve older scrollback rows at their original width.
            for (let i = Math.max(0, live); i < rows.length; i++) {
                if (rows[i].length > columns + 1)
                    rows[i] = Array.from(rows[i])
                            .slice(0, columns + 1).join('');
            }
            resolve({ rows, margin, width, height, limited, first, top,
                shared, columns });
        }

        /**
         * Decode UTF-8 across arbitrary packet boundaries.
         *
         * @param {Guacamole.InputStream} stream
         *     The response from the terminal.
         */
        function receive(stream) {
            const reader = new Guacamole.StringReader(stream);
            let text = '';
            reader.ontext = chunk => { text += chunk; };
            reader.onend = () => finish(text);
        }
        handlers[name] = receive;
        const pipe = target.client.createPipeStream('text/plain', name);
        pipe.onack = status => {
            if (status.isError())
                finish(null);
        };
    });
}
