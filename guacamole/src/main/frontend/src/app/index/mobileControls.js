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

/* Keep touch controls synchronized with the current layout. */
angular.module('index').run(['$rootScope', function($rootScope) {
    var guacMobileLayout = window.matchMedia('(pointer: coarse)');
    $rootScope.mobileInput = guacMobileLayout.matches;

    /**
     * Apply changes to the primary pointing device in the Angular digest.
     *
     * @param {Event} event
     *     The browser event that triggered the update.
     */
    function updateMobileInput(event) {
        $rootScope.$evalAsync(function() {
            $rootScope.mobileInput = event.matches;
        });
    }
    guacMobileLayout.addEventListener('change', updateMobileInput);
    $rootScope.$on('$destroy', function() {
        guacMobileLayout.removeEventListener('change', updateMobileInput);
    });
}]);

/**
 * Opens the soft keyboard within the initiating gesture so the browser can focus the terminal input on touch devices.
 */
angular.module('client').directive('guacMobileKeyboard', [function() {
    return function(scope, element) {
        element.on('mousedown', function(event) {
            event.preventDefault();
        });

        element.on('click', function() {
            var clientView = element[0].closest('.client-view');
            var target = clientView.querySelector('.text-input .target');
            var close = target && document.activeElement === target;

            scope.$apply(function() {
                scope.hideFilesystemMenu();
                scope.closeMenu();
                scope.menu.inputMethod = close ? 'none' : 'text';
            });

            // iOS requires focus within the original user gesture to open its keyboard.
            target = clientView.querySelector('.text-input .target');
            if (target)
                target.focus({ preventScroll: true });
        });
    };
}]);

/**
 * Keeps the focused client and toolbar within the visible viewport as the soft keyboard opens and closes.
 */
angular.module('client').directive('guacMobileViewport', [function() {
    return function(scope, element) {
        // A restored single tile may have lost its remote keyboard focus.
        // Never guess the intended destination in a multi-tile view.
        scope.$watch(function() {
            var group = scope.clientGroup;
            if (scope.$root.mobileInput && group && group.attached && group.clients.length === 1
                    && !group.clients[0].clientProperties.focused)
                return group.clients[0];
        }, function(client) {
            if (client)
                client.clientProperties.focused = true;
        });

        // Keep the soft keyboard open through touch-generated button clicks.
        element.on('pointerdown', function(event) {
            if (event.target.closest('button.mobile-zoom'))
                event.preventDefault();
        });

        /**
         * Calculate the next step within the limits of the focused display.
         *
         * @param {Number} step
         *     The signed number of zoom steps.
         *
         * @returns {Number}
         *     The terminal zoom level or desktop scale, or null at the limit.
         */
        scope.mobileZoomTarget = function(step) {
            var client = scope.focusedClient;
            if (!client ||
                    client.clientState.connectionState !== 'CONNECTED')
                return null;

            var properties = client.clientProperties;
            if (client.protocol === 'ssh') {
                var level = (properties.sshZoomLevel || 0) + step;
                return level >= -4 && level <= 6 ? level : null;
            }

            var scale = properties.scale;
            var target = Math.max(properties.minScale,
                Math.min(properties.maxScale, scale * Math.pow(1.2, step)));
            return Number.isFinite(target) && target !== scale ? target : null;
        };

        /**
         * Apply one zoom step to the focused terminal or desktop.
         *
         * @param {Number} step
         *     The signed number of zoom steps.
         */
        scope.adjustMobileZoom = function(step) {
            var target = scope.mobileZoomTarget(step);
            if (target === null)
                return;

            var client = scope.focusedClient;
            var properties = client.clientProperties;
            if (client.protocol === 'ssh') {
                properties.autoFit = true;
                properties.sshZoomLevel = target;
            }
            else {
                properties.autoFit = target === properties.minScale;
                properties.scale = target;
            }
        };

        /**
         * Determine if the selected desktop has a per-connection pointer mode.
         *
         * @returns {Boolean}
         *     Whether the focused client is a mobile desktop.
         */
        function hasMobileDesktopFocus() {
            return scope.$root.mobileInput && scope.focusedClient &&
                (scope.focusedClient.protocol === 'vnc' || scope.focusedClient.protocol === 'rdp');
        }

        /**
         * Return the current tile’s pointer mode for the menu and toolbar.
         *
         * @returns {Boolean}
         *     Whether direct pointing is selected.
         */
        scope.isAbsoluteMouse = function() {
            return hasMobileDesktopFocus() ? !!scope.focusedClient.clientProperties.mobileDirectTouch
                : scope.menu.emulateAbsoluteMouse;
        };

        /**
         * Apply the selected input mode to the appropriate connection.
         *
         * @param {Boolean} absolute
         *     Whether a touch should point directly at its location.
         */
        scope.setAbsoluteMouse = function(absolute) {
            if (hasMobileDesktopFocus())
                scope.focusedClient.clientProperties.mobileDirectTouch = absolute;
            else
                scope.menu.emulateAbsoluteMouse = absolute;
        };


        var viewport = window.visualViewport || window;
        var keyboard = navigator.virtualKeyboard;
        var style = document.documentElement.style;

        /**
         * Constrain the active client to the visible area above the keyboard.
         */
        function updateViewport() {
            // A soft keyboard can pan the visual viewport without resizing
            // the layout viewport. Page scale need not be exactly one.
            var top = viewport.offsetTop || 0;
            var height = Math.min(viewport.height || window.innerHeight, window.innerHeight);
            var bounds = keyboard && keyboard.boundingRect;
            if (bounds && bounds.height && bounds.top > top)
                height = Math.min(height, bounds.top - top);

            style.setProperty('--guac-visible-height', Math.floor(height) + 'px');
            style.setProperty('--guac-visible-top', top + 'px');
            style.setProperty('--guac-visible-left', (viewport.offsetLeft || 0) + 'px');
            style.setProperty('--guac-visible-width', Math.floor(viewport.width || window.innerWidth) + 'px');
        }

        viewport.addEventListener('resize', updateViewport);
        viewport.addEventListener('scroll', updateViewport);
        window.addEventListener('resize', updateViewport);
        if (keyboard)
            keyboard.addEventListener('geometrychange', updateViewport);
        updateViewport();

        scope.$on('$destroy', function() {
            viewport.removeEventListener('resize', updateViewport);
            viewport.removeEventListener('scroll', updateViewport);
            window.removeEventListener('resize', updateViewport);
            if (keyboard)
                keyboard.removeEventListener('geometrychange', updateViewport);
            style.removeProperty('--guac-visible-height');
            style.removeProperty('--guac-visible-top');
            style.removeProperty('--guac-visible-left');
            style.removeProperty('--guac-visible-width');
        });
    };
}]);
