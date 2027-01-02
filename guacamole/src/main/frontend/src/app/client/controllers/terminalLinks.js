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

import { snapshot } from './terminalSnapshot';

/**
 * Finds HTTP and HTTPS links without interpreting terminal text as HTML.
 *
 * @param {String} text
 *     The logical line of text.
 *
 * @return {Object[]}
 *     Valid addresses with start and end offsets.
 */
export function links(text) {
    const result = [];
    for (const match of text.matchAll(/\bhttps?:\/\/[^\s<>"'`\x00-\x1f]+/gi)) {
        let raw = match[0].replace(/[.,;:!?]+$/, '');
        if (raw.length > 8192
                || /^https?:\/\/(?:[/?#]|[^/?#]*@)/i.test(raw))
            continue;
        for (const [open, close] of [['(',')'],['[',']'],['{','}']]) {
            let extra = raw.split(close).length - raw.split(open).length;
            while (extra-- > 0 && raw.endsWith(close))
                raw = raw.slice(0,-1);
        }
        try {
            const url = new URL(raw);
            if (url.username || url.password || raw.includes('\\'))
                continue;
            result.push({
                start: match.index,
                end: match.index + raw.length,
                url: url.href
            });
        }
        catch (error) {
            // Ignore invalid addresses.
        }
    }
    return result;
}

/**
 * Locates a link across soft-wrapped rows.
 *
 * @param {Object} data
 *     The visible terminal snapshot.
 * @param {Number} x
 *     Horizontal pixel position in the display.
 * @param {Number} y
 *     Vertical pixel position in the display.
 *
 * @return {String|undefined}
 *     The URL under the pointer, if any.
 */
export function linkAt(data, x, y) {
    const row = Math.floor((y - data.margin) / data.height);
    const col = Math.floor((x - data.margin) / data.width);
    if (!data.rows[row] || col < 0)
        return;
    const cells = Array.from(data.rows[row].slice(1));
    if (col >= cells.length)
        return;
    let start = row;
    let end = row;
    while (start && data.rows[start - 1][0] === '+')
        start--;
    while (end + 1 < data.rows.length && data.rows[end][0] === '+')
        end++;
    if (data.rows[end][0] === '+')
        return;

    // Tabs mark continuation cells, which occupy space but add no text.
    const line = (from, to) => data.rows.slice(from, to)
        .map(row => row.slice(1)).join('').replace(/\t/g, '');
    const position = line(start, row).length
        + cells.slice(0, col).join('').replace(/\t/g, '').length;
    return links(line(start, end + 1)).find(item =>
        item.start <= position && position < item.end)?.url;
}

/**
 * Installs link handling and removes the listeners when the view is destroyed.
 *
 * @param {Object} scope
 *     The AngularJS client controller scope.
 */
export default function installTerminalLinks(scope) {
    let pending;
    let destroyed = false;

    /**
     * Reserve a modified primary click on the focused terminal display.
     *
     * @param {MouseEvent} event
     *     The press whose position identifies the terminal cell.
     */
    function down(event) {
        pending = null;
        const target = scope.focusedClient;
        if (event.button || !(event.ctrlKey || event.metaKey)
                || event.shiftKey || event.altKey
                || !['ssh', 'telnet'].includes(target?.protocol))
            return;

        const display = target.client.getDisplay();
        const element = display.getElement();
        if (!element.contains(event.target))
            return;

        const bounds = element.getBoundingClientRect();
        event.preventDefault();
        event.stopImmediatePropagation();
        pending = {
            target,
            event,
            x: (event.clientX - bounds.left) / display.getScale(),
            y: (event.clientY - bounds.top) / display.getScale()
        };
    }

    /**
     * Open a link only if the same terminal still owns the click.
     *
     * @param {MouseEvent} event
     *     The release completing the click.
     *
     * @return {Promise<void>}
     *     Resolves once the click has been handled.
     */
    async function up(event) {
        if (!pending || event.button)
            return;

        const { target, x, y, event: press } = pending;
        pending = null;
        event.preventDefault();
        event.stopImmediatePropagation();

        const distance = Math.hypot(event.clientX - press.clientX,
                event.clientY - press.clientY);
        if (target !== scope.focusedClient || !(event.ctrlKey || event.metaKey)
                || event.shiftKey || event.altKey
                || event.target !== press.target || distance > 4)
            return;

        // Reserve the tab during the gesture, before requesting screen text.
        const tab = window.open('about:blank', '_blank');
        if (!tab)
            return;

        tab.opener = null;
        try {
            const data = await snapshot(target, 'terminal-screen');
            const url = linkAt(data, x, y);
            if (url && !destroyed && target === scope.focusedClient
                    && !tab.closed) {
                tab.location.replace(url);
                return;
            }
        }
        catch (error) {
            // The server may deny the request or lack snapshot support.
        }

        if (!tab.closed)
            tab.close();
    }

    const reset = () => { pending = null; };
    window.addEventListener('mousedown', down, true);
    window.addEventListener('mouseup', up, true);
    window.addEventListener('blur', reset);
    scope.$on('$destroy', () => {
        destroyed = true;
        window.removeEventListener('mousedown', down, true);
        window.removeEventListener('mouseup', up, true);
        window.removeEventListener('blur', reset);
    });
}
