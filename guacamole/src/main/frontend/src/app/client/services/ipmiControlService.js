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
 * A service which maintains the out-of-band chassis state (power, SOL state,
 * identify interval, access level, last command result) for IPMI connections.
 * Requests go to the guacd IPMI module over the inbound "ipmi-control" pipe,
 * one "<id> <action>" line per request. State and results arrive as text
 * lines on the outbound "ipmi-status" pipe, which the server opens for every
 * user. The System Event Log arrives as a normal file download.
 *
 * State is held per Guacamole.Client instance and persists independently of
 * any directive lifecycle, so both the always-visible status badge and the
 * (menu-scoped, repeatedly destroyed) control panel can be thin views over a
 * single source of truth. Reconnecting replaces the ManagedClient and its
 * Guacamole.Client, so a reconnected client gets fresh state and a newly
 * registered status handler.
 */
angular.module('client').factory('ipmiControlService', ['$rootScope', '$injector',
        function ipmiControlService($rootScope, $injector) {

    // Required services
    const $timeout           = $injector.get('$timeout');
    const ManagedClient      = $injector.get('ManagedClient');
    const ManagedClientState = $injector.get('ManagedClientState');

    /**
     * The name of the inbound (client to server) request pipe, matching
     * GUAC_IPMI_CONTROL_PIPE_NAME on the server.
     *
     * @constant
     * @type String
     */
    const CONTROL_PIPE_NAME = 'ipmi-control';

    /**
     * The name of the outbound (server to client) status pipe.
     *
     * @constant
     * @type String
     */
    const STATUS_PIPE_NAME = 'ipmi-status';

    /**
     * The only status protocol version this client understands. The server
     * sends "version <n>" as the first status line.
     *
     * @constant
     * @type String
     */
    const STATUS_VERSION_LINE = 'version 1';

    /**
     * The number of milliseconds to wait for the result of a request before
     * giving up on it.
     *
     * @constant
     * @type Number
     */
    const REQUEST_TIMEOUT = 30000;

    /**
     * The number of milliseconds to wait for the result of a "read-sel"
     * request. Reading a large System Event Log entry by entry can take far
     * longer than any other action.
     *
     * @constant
     * @type Number
     */
    const SEL_REQUEST_TIMEOUT = 120000;

    /**
     * The pattern matching a "result" status line. The groups are the request
     * id ("boot" for the outcome of a boot device override, "-" for any other
     * result which does not answer a request of this client), the status (ok,
     * busy, denied, or error), and the optional free text.
     *
     * @constant
     * @type RegExp
     */
    const RESULT_LINE = /^result (\S+) (ok|busy|denied|error)(?: (.*))?$/;

    /**
     * The id of every "result" line reporting the outcome of a boot device
     * override set through the connection parameters. The server never
     * accepts it as a request id.
     *
     * @constant
     * @type String
     */
    const BOOT_RESULT_ID = 'boot';

    /**
     * The power actions which may be named by a "power pending" status line.
     *
     * @constant
     * @type String[]
     */
    const PENDING_ACTIONS = [
        'power-on', 'power-off', 'power-cycle', 'hard-reset',
        'soft-shutdown', 'diagnostic-interrupt'
    ];

    /**
     * The number of status intervals without a successful read of the power
     * state after which the power state is shown as unknown.
     *
     * @constant
     * @type Number
     */
    const STALE_INTERVALS = 3;

    /**
     * The shortest time, in milliseconds, without a successful read of the
     * power state after which the power state is shown as unknown. guacd
     * performs one chassis operation at a time, so a long operation such as
     * a System Event Log read holds back its periodic reads meanwhile.
     *
     * @constant
     * @type Number
     */
    const STALE_MIN_TIMEOUT = 120000;

    /**
     * The connection states after which the connection will never deliver
     * another status line.
     *
     * @constant
     * @type String[]
     */
    const ENDED_STATES = [
        ManagedClientState.ConnectionState.DISCONNECTED,
        ManagedClientState.ConnectionState.CLIENT_ERROR,
        ManagedClientState.ConnectionState.TUNNEL_ERROR
    ];

    const service = {};

    /**
     * Internal per-connection records, keyed by Guacamole.Client instance.
     * Each record holds the public state object, the pending requests, the
     * action deferred until a boot device override is applied, the
     * request writer, the partial status line received so far, the timer
     * which marks the power state stale, and whether the connection has
     * ended. Entries go
     * away with their Guacamole.Client.
     *
     * @type WeakMap.<Guacamole.Client, Object>
     */
    const records = new WeakMap();

    /**
     * A monotonically increasing counter used to generate request ids.
     *
     * @type Number
     */
    let nextId = 0;

    /**
     * Recomputes the busy flag of the given record from its pending requests
     * and its deferred action.
     *
     * @param {Object} record
     *     The internal record to update.
     */
    const updateBusy = function updateBusy(record) {
        record.state.busy = Object.keys(record.pending).length > 0
                || record.deferred !== null;
    };

    /**
     * Recomputes the power badge of the given state: its kind (powerBadge)
     * and the translation key of its label (powerLabel). A stale power state
     * is shown as unknown, whatever it was.
     *
     * @param {Object} state
     *     The public state object to update.
     */
    const updateBadge = function updateBadge(state) {

        const badge = state.stale ? 'unknown' : state.power;
        state.powerBadge = badge;

        if (badge === 'pending')
            state.powerLabel = 'CLIENT.TEXT_IPMI_POWER_PENDING_'
                    + state.pendingAction.toUpperCase().replace(/-/g, '_');
        else
            state.powerLabel = 'CLIENT.TEXT_IPMI_POWER_' + badge.toUpperCase();

    };

    /**
     * Restarts the staleness timer of the given record from the last
     * successful read of the power state (or from now, if there has been
     * none), clearing any staleness unless the connection has ended, after
     * which the power state stays unknown. The power state becomes stale once
     * STALE_INTERVALS status intervals, and at least STALE_MIN_TIMEOUT, pass
     * without another successful read. There is no timer if the server does
     * not read the power state periodically (a status interval of 0, or none
     * announced), or once the connection has ended.
     *
     * @param {Object} record
     *     The internal record to update.
     */
    const restartStaleTimer = function restartStaleTimer(record) {

        const state = record.state;

        $timeout.cancel(record.staleTimer);
        record.staleTimer = null;
        state.stale = record.ended;

        if (state.statusInterval && !record.ended) {

            const since = state.lastUpdated ? state.lastUpdated.getTime() : Date.now();
            const timeout = Math.max(STALE_INTERVALS * state.statusInterval * 1000,
                    STALE_MIN_TIMEOUT);
            const remaining = since + timeout - Date.now();

            record.staleTimer = $timeout(function powerStateStale() {
                record.staleTimer = null;
                state.stale = true;
                updateBadge(state);
            }, Math.max(remaining, 0));

        }

        updateBadge(state);

    };

    /**
     * Removes the pending request having the given id, cancelling its
     * timeout. Does nothing if no such request is pending.
     *
     * @param {Object} record
     *     The internal record owning the request.
     *
     * @param {String} id
     *     The id of the request to remove.
     *
     * @returns {Boolean}
     *     true if a pending request was removed, false otherwise.
     */
    const clearPending = function clearPending(record, id) {

        const request = record.pending[id];
        if (!request)
            return false;

        $timeout.cancel(request.timer);
        delete record.pending[id];
        updateBusy(record);
        return true;

    };

    /**
     * Applies a "result" status line to the given record. Only a result for
     * one of this client's own pending requests concludes a request. A result
     * with id "boot" (a boot override set through the connection parameters
     * menu) or "-" (any other result not tied to a request) is shown without
     * touching the pending requests. Only a "boot" result releases the
     * deferred action, if any: the action is sent if the result is "ok", and
     * dropped otherwise. A result for an id that is not pending (e.g. one
     * that already timed out) is ignored.
     *
     * @param {Object} record
     *     The internal record to update.
     *
     * @param {String} line
     *     The complete "result" status line.
     */
    const handleResult = function handleResult(record, line) {

        const match = RESULT_LINE.exec(line);
        if (!match)
            return;

        const id = match[1];
        if (id !== '-' && id !== BOOT_RESULT_ID && !clearPending(record, id))
            return;

        record.state.result = {
            status : match[2],
            text   : match[3] || ''
        };

        const deferred = record.deferred;
        if (id === BOOT_RESULT_ID && deferred) {

            $timeout.cancel(deferred.timer);
            record.deferred = null;
            updateBusy(record);

            if (match[2] === 'ok')
                service.send(deferred.managedClient, deferred.action);

        }

    };

    /**
     * Applies one complete status line to the given record. Must be called
     * within an Angular digest.
     *
     * @param {Object} record
     *     The internal record to update.
     *
     * @param {String} line
     *     The status line, without its terminating newline.
     */
    const handleLine = function handleLine(record, line) {

        const state = record.state;

        // The first line decides whether the channel is understood at all
        if (state.supported === null) {
            state.supported = (line === STATUS_VERSION_LINE);
            return;
        }

        if (!state.supported)
            return;

        const space = line.indexOf(' ');
        const keyword = space === -1 ? line : line.substring(0, space);
        const value = space === -1 ? '' : line.substring(space + 1);

        switch (keyword) {

            case 'access':
                if (value === 'control' || value === 'read-only' || value === 'no-power')
                    state.access = value;
                break;

            // The power state comes from the server alone, and only actual
            // reads ("checked") count as the time it was last checked
            case 'power':
                if (value === 'on' || value === 'off' || value === 'unknown') {
                    state.power = value;
                    state.pendingAction = null;
                    updateBadge(state);
                }
                else if (value.startsWith('pending ')
                        && PENDING_ACTIONS.includes(value.substring(8))) {
                    state.power = 'pending';
                    state.pendingAction = value.substring(8);
                    updateBadge(state);
                }
                break;

            // "checked <age>": the power state was read <age> seconds ago
            case 'checked':
                if (/^[0-9]+$/.test(value)) {
                    state.lastUpdated = new Date(Date.now() - parseInt(value, 10) * 1000);
                    restartStaleTimer(record);
                }
                break;

            case 'status-interval':
                if (/^[0-9]+$/.test(value)) {
                    state.statusInterval = parseInt(value, 10);
                    restartStaleTimer(record);
                }
                break;

            case 'sol':
                if (value === 'connected' || value === 'connecting' || value === 'disconnected')
                    state.sol = value;
                break;

            case 'identify':
                if (/^[0-9]+$/.test(value))
                    state.identifyInterval = parseInt(value, 10);
                break;

            case 'result':
                handleResult(record, line);
                break;

        }

    };

    /**
     * Registers the handler for the "ipmi-status" pipe of the given
     * ManagedClient, which splits the received text into lines and applies
     * each to the given record.
     *
     * @param {ManagedClient} managedClient
     *     The ManagedClient whose status pipe should be handled.
     *
     * @param {Object} record
     *     The internal record to update.
     */
    const registerStatusHandler = function registerStatusHandler(managedClient, record) {
        ManagedClient.registerDeferredPipeHandler(managedClient, STATUS_PIPE_NAME,
                function statusPipeHandler(stream) {

            const reader = new Guacamole.StringReader(stream);

            reader.ontext = function ontext(text) {
                $rootScope.$evalAsync(function applyStatusText() {

                    const lines = (record.buffer + text).split('\n');
                    record.buffer = lines.pop();
                    lines.forEach(function applyLine(line) {
                        handleLine(record, line);
                    });

                });
            };

        });
    };

    /**
     * Returns the internal record for the given ManagedClient, creating it
     * and registering the status pipe handler on first access.
     *
     * @param {ManagedClient} managedClient
     *     The IPMI ManagedClient whose record is desired.
     *
     * @returns {Object}
     *     The internal record, or null if the ManagedClient has no
     *     Guacamole.Client.
     */
    const getRecord = function getRecord(managedClient) {

        const guacClient = managedClient && managedClient.client;
        if (!guacClient)
            return null;

        let record = records.get(guacClient);
        if (!record) {

            record = {
                state : {
                    supported        : null,
                    access           : null,
                    power            : 'unknown',
                    pendingAction    : null,
                    powerBadge       : 'unknown',
                    powerLabel       : 'CLIENT.TEXT_IPMI_POWER_UNKNOWN',
                    statusInterval   : null,
                    stale            : false,
                    sol              : 'disconnected',
                    identifyInterval : null,
                    result           : null,
                    busy             : false,
                    lastUpdated      : null
                },
                pending    : {},
                deferred   : null,
                writer     : null,
                buffer     : '',
                staleTimer : null,
                ended      : false
            };
            records.set(guacClient, record);

            registerStatusHandler(managedClient, record);

            // Once the connection has ended, no read will ever refresh the
            // power state, so it is shown as unknown from then on, and no
            // result will arrive for a request still awaiting one
            const unwatch = $rootScope.$watch(function connectionState() {
                return managedClient.clientState && managedClient.clientState.connectionState;
            }, function connectionStateChanged(connectionState) {
                if (!ENDED_STATES.includes(connectionState))
                    return;

                record.ended = true;
                $timeout.cancel(record.staleTimer);
                record.staleTimer = null;
                record.state.stale = true;
                record.state.pendingAction = null;
                if (record.state.power === 'pending')
                    record.state.power = 'unknown';
                updateBadge(record.state);

                Object.keys(record.pending).forEach(function dropRequest(id) {
                    clearPending(record, id);
                });
                if (record.deferred) {
                    $timeout.cancel(record.deferred.timer);
                    record.deferred = null;
                }
                updateBusy(record);

                unwatch();
            });

        }

        return record;

    };

    /**
     * Returns the chassis state object for the given ManagedClient. The
     * object has these properties:
     *
     * - supported: null until the first status line arrives, then true only
     *   if that line was "version 1".
     * - access: null, "control", "read-only" or "no-power".
     * - power: "on", "off", "unknown", or "pending" while the server follows
     *   the effect of a power action.
     * - pendingAction: the power action named by "power pending" (e.g.
     *   "power-cycle"), or null.
     * - statusInterval: the number of seconds between the server's periodic
     *   reads of the power state (0 if none), or null if not announced.
     * - stale: true once STALE_INTERVALS status intervals (and at least
     *   STALE_MIN_TIMEOUT) have passed without a successful read of the
     *   power state, or once the connection has ended.
     * - powerBadge: what the power badge shows: "on", "off", "unknown"
     *   (including a stale state) or "pending".
     * - powerLabel: the translation key of the power badge's label.
     * - sol: "connected", "connecting" or "disconnected".
     * - identifyInterval: the identify duration in seconds, or null.
     * - result: null, or an object with "status" (ok, busy, denied, error or
     *   timeout) and "text" (the server's free text, possibly empty).
     * - busy: true while requests of this client await their results.
     * - lastUpdated: when the server last read the power state
     *   successfully ("checked"), or null.
     *
     * @param {ManagedClient} managedClient
     *     The IPMI ManagedClient whose chassis state is desired.
     *
     * @returns {Object}
     *     The chassis state object for the given client, or null if the
     *     ManagedClient has no Guacamole.Client.
     */
    service.getState = function getState(managedClient) {
        const record = getRecord(managedClient);
        return record ? record.state : null;
    };

    /**
     * Sends the given action to the given client over the control pipe as an
     * "<id> <action>" line, and tracks it as pending until its result
     * arrives, the pipe is refused or fails, or REQUEST_TIMEOUT (or
     * SEL_REQUEST_TIMEOUT for "read-sel") elapses.
     *
     * @param {ManagedClient} managedClient
     *     The IPMI ManagedClient to command.
     *
     * @param {String} action
     *     The action to send (e.g. "power-on", "identify", "read-sel").
     */
    service.send = function send(managedClient, action) {

        const record = getRecord(managedClient);
        if (!record)
            return;

        // Lazily open the outbound control pipe for this client
        if (!record.writer) {

            const stream = managedClient.client.createPipeStream('text/plain', CONTROL_PIPE_NAME);
            const writer = new Guacamole.StringWriter(stream);

            // A refused or failed pipe loses every request sent over it
            writer.onack = function onack(status) {
                if (!status.isError())
                    return;

                $rootScope.$evalAsync(function applyWriterError() {
                    if (record.writer === writer)
                        record.writer = null;

                    Object.keys(record.pending).forEach(function failRequest(id) {
                        clearPending(record, id);
                    });

                    record.state.result = {
                        status : 'error',
                        text   : status.message || ''
                    };
                });
            };

            record.writer = writer;

        }

        const id = 'c' + (nextId++).toString(36);

        record.pending[id] = {
            timer : $timeout(function requestTimedOut() {
                if (clearPending(record, id))
                    record.state.result = { status : 'timeout', text : '' };
            }, action === 'read-sel' ? SEL_REQUEST_TIMEOUT : REQUEST_TIMEOUT)
        };

        record.state.result = null;
        updateBusy(record);

        record.writer.sendText(id + ' ' + action + '\n');

    };

    /**
     * Sends the given action once the next "boot" result arrives, which is
     * how the server reports the outcome of a boot device override just set
     * through the connection parameters. The server runs
     * one chassis operation at a time, so an action sent while the override
     * is still being applied would be refused as busy. The action is dropped
     * if that result is not "ok" (the override it was meant to use did not
     * take effect), or if no such result arrives within REQUEST_TIMEOUT. The
     * client counts as busy meanwhile.
     *
     * @param {ManagedClient} managedClient
     *     The IPMI ManagedClient to command.
     *
     * @param {String} action
     *     The action to send (e.g. "power-cycle").
     */
    service.sendAfterBootChange = function sendAfterBootChange(managedClient, action) {

        const record = getRecord(managedClient);
        if (!record)
            return;

        if (record.deferred)
            $timeout.cancel(record.deferred.timer);

        record.deferred = {
            managedClient : managedClient,
            action        : action,
            timer         : $timeout(function bootChangeTimedOut() {
                record.deferred = null;
                updateBusy(record);
                record.state.result = { status : 'timeout', text : '' };
            }, REQUEST_TIMEOUT)
        };

        record.state.result = null;
        updateBusy(record);

    };

    return service;

}]);
