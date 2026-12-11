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
 * A directive which provides out-of-band chassis management (power control,
 * chassis identify, System Event Log download, serial break) for connections
 * using the IPMI protocol. Intended to live within the client menu. Console
 * I/O flows over the normal terminal; all chassis state and requests are
 * mediated by ipmiControlService over the "ipmi-control" and "ipmi-status"
 * pipe streams.
 */
angular.module('client').directive('guacIpmiControl', [function guacIpmiControl() {

    const directive = {
        restrict: 'E',
        replace: true,
        templateUrl: 'app/client/templates/guacIpmiControl.html'
    };

    directive.scope = {

        /**
         * The ManagedClient of the IPMI connection to control.
         *
         * @type ManagedClient
         */
        client : '=',

        /**
         * The connection parameter values shown in the menu, including any
         * changes made by the user which have not yet been sent.
         *
         * @type Object.<String, String>
         */
        parameters : '='

    };

    directive.controller = ['$scope', '$element', '$injector',
            function guacIpmiControlController($scope, $element, $injector) {

        // Required types
        const ManagedClient = $injector.get('ManagedClient');

        // Required services
        const $timeout           = $injector.get('$timeout');
        const ipmiControlService = $injector.get('ipmiControlService');

        /**
         * The set of power actions which are potentially disruptive and thus
         * require explicit confirmation before being sent to the BMC.
         *
         * @type Object.<String, Boolean>
         */
        const DESTRUCTIVE = {
            'power-off'            : true,
            'soft-shutdown'        : true,
            'power-cycle'          : true,
            'hard-reset'           : true,
            'diagnostic-interrupt' : true
        };

        /**
         * The key code of the Escape key.
         *
         * @constant
         * @type Number
         */
        const KEY_ESCAPE = 27;

        /**
         * The shared chassis state for the current client, or null if no
         * client is available yet.
         *
         * @type Object
         */
        $scope.state = null;

        /**
         * The power action awaiting confirmation, or null if none is pending.
         *
         * @type String
         */
        $scope.pending = null;

        /**
         * The translation-key suffix (uppercase, underscore-separated) of the
         * pending destructive action, or null if none is pending.
         *
         * @type String
         */
        $scope.pendingKey = null;

        /**
         * Moves keyboard focus to the first button matching the given
         * selector within this panel, once the current digest has rendered
         * it.
         *
         * @param {String} selector
         *     The CSS selector of the button to focus.
         */
        const focusButton = function focusButton(selector) {
            $timeout(function focusAfterRender() {
                const button = $element[0].querySelector(selector);
                if (button)
                    button.focus();
            }, 0, false);
        };

        /**
         * Sends the connection parameter changes made in the menu which have
         * not been sent yet, so that a chassis action uses the settings the
         * user sees. The menu otherwise sends them only once it is closed.
         *
         * @returns {Boolean}
         *     true if a new boot device override was sent, false otherwise.
         */
        const applyParameterChanges = function applyParameterChanges() {

            let bootDeviceChanged = false;

            angular.forEach($scope.parameters, function applyChange(value, name) {

                const argument = $scope.client.arguments[name];
                if (!argument || argument.pending || value === argument.value)
                    return;

                if (name === 'boot-device')
                    bootDeviceChanged = true;

                ManagedClient.setArgument($scope.client, name, value);

            });

            return bootDeviceChanged;

        };

        /**
         * Sends the given action after any pending connection parameter
         * changes. If those include a new boot device override, the action
         * waits until the server reports that override as applied.
         *
         * @param {String} action
         *     The action to send (e.g. "identify", "power-cycle").
         */
        const run = function run(action) {
            if (applyParameterChanges())
                ipmiControlService.sendAfterBootChange($scope.client, action);
            else
                ipmiControlService.send($scope.client, action);
        };

        /**
         * Returns the identify duration, in seconds, that the Identify
         * Chassis button will use: the value entered in the menu if it is a
         * number, or the server's current value otherwise.
         *
         * @returns {Number}
         *     The identify duration in seconds, or null if unknown.
         */
        $scope.getIdentifyInterval = function getIdentifyInterval() {

            const entered = $scope.parameters && $scope.parameters['identify-interval'];
            if (typeof entered === 'string' && /^[0-9]+$/.test(entered))
                return parseInt(entered, 10);

            return $scope.state ? $scope.state.identifyInterval : null;

        };

        /**
         * Requests a fresh, authoritative power state from the BMC.
         */
        $scope.refresh = function refresh() {
            run('refresh-status');
        };

        /**
         * Requests the System Event Log, which the server sends as a file
         * download.
         */
        $scope.readSel = function readSel() {
            run('read-sel');
        };

        /**
         * Activates (or, for a duration of zero, turns off) the chassis
         * identify LED.
         */
        $scope.identify = function identify() {
            run('identify');
        };

        /**
         * Sends a serial break over the active SOL session.
         */
        $scope.sendBreak = function sendBreak() {
            run('break');
        };

        /**
         * Invokes the given power action, first prompting for confirmation if
         * the action is potentially disruptive.
         *
         * @param {String} action
         *     The power action to invoke (e.g. "power-on", "hard-reset").
         */
        $scope.powerAction = function powerAction(action) {
            if (DESTRUCTIVE[action]) {
                $scope.pending = action;
                $scope.pendingKey = action.toUpperCase().replace(/-/g, '_');
                focusButton('.ipmi-confirm .ipmi-cancel');
            }
            else
                run(action);
        };

        /**
         * Confirms and sends the currently pending destructive action.
         */
        $scope.confirm = function confirm() {
            const action = $scope.pending;
            $scope.pending = null;
            $scope.pendingKey = null;
            if (action) {
                run(action);
                focusButton('.ipmi-actions button[data-action="' + action + '"]');
            }
        };

        /**
         * Cancels the currently pending destructive action.
         */
        $scope.cancel = function cancel() {
            const action = $scope.pending;
            $scope.pending = null;
            $scope.pendingKey = null;
            if (action)
                focusButton('.ipmi-actions button[data-action="' + action + '"]');
        };

        /**
         * Cancels the pending destructive action if the Escape key was
         * pressed within the confirmation prompt.
         *
         * @param {KeyboardEvent} event
         *     The keydown event.
         */
        $scope.confirmKeydown = function confirmKeydown(event) {
            if (event.keyCode === KEY_ESCAPE) {
                event.preventDefault();
                event.stopPropagation();
                $scope.cancel();
            }
        };

        /**
         * Hides the result of the last command.
         */
        $scope.dismiss = function dismiss() {
            if ($scope.state)
                $scope.state.result = null;
        };

        // Bind to the shared chassis state of the current client. A pending
        // confirmation belongs to the client it was requested for, and must
        // never carry over to another client.
        $scope.$watch('client', function clientChanged(client) {
            $scope.pending = null;
            $scope.pendingKey = null;
            $scope.state = (client && client.client) ?
                ipmiControlService.getState(client) : null;
        });

    }];

    return directive;

}]);
