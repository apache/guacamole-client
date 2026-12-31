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
 * Commits the final IME edit once and releases synthetic modifiers when the text input is destroyed.
 */
angular.module('textInput').directive('guacTextModifiers', ['$rootScope', function($rootScope) {
    return function(scope, element) {
        // Some mobile IMEs commit their last input before compositionend.
        // The text input ignores composing events. Give the browser a chance
        // to send a final input, then flush a pending edit exactly once.
        var target = element[0].querySelector('.target');
        var pending = false;
        var composing = false;
        var flushTimer;

        /**
         * Discard a pending edit when the input loses focus or is replaced.
         */
        function cancelFlush() {
            window.clearTimeout(flushTimer);
            pending = false;
        }

        /**
         * Start a new composition without committing the preceding edit.
         */
        function startComposition() {
            cancelFlush();
            composing = true;
        }

        /**
         * Track whether the IME delivered input before composition ended.
         */
        function recordInput() {
            pending = composing;
        }

        /**
         * Commit the last edit once if the IME did not dispatch a final input.
         *
         * @param {Event} event
         *     The browser event that triggered the update.
         */
        function endComposition(event) {
            composing = false;
            if ($rootScope.mobileInput && pending && event.data)
                flushTimer = window.setTimeout(function() {
                    if (pending && !composing && !document.hidden && document.activeElement === target)
                        target.dispatchEvent(new Event('input'));
                }, 0);
            else
                cancelFlush();
        }

        /**
         * Cancel composition and release any latched modifiers on interruption.
         */
        function suspendInput() {
            composing = false;
            cancelFlush();
            if (scope.ctrlPressed || scope.altPressed || scope.shiftPressed) {
                scope.ctrlPressed = false;
                scope.altPressed = false;
                scope.shiftPressed = false;
                scope.$evalAsync(angular.noop);
            }
        }

        /**
         * Cancel unfinished input when the browser hides this document.
         */
        function visibilityChanged() {
            if (document.hidden)
                suspendInput();
        }

        target.addEventListener('compositionstart', startComposition);
        target.addEventListener('input', recordInput);
        target.addEventListener('compositionend', endComposition);
        target.addEventListener('blur', cancelFlush);
        document.addEventListener('visibilitychange', visibilityChanged);
        window.addEventListener('pagehide', suspendInput);
        window.addEventListener('orientationchange', suspendInput);

        scope.$on('guacSyntheticKeyup', function(event, keysym) {
            if ($rootScope.mobileInput && keysym !== 0xFFE1
                    && keysym !== 0xFFE3 && keysym !== 0xFFE9) {
                scope.ctrlPressed = false;
                scope.altPressed = false;
                scope.shiftPressed = false;
            }
        });

        scope.$on('$destroy', function() {
            cancelFlush();
            target.removeEventListener('compositionstart', startComposition);
            target.removeEventListener('input', recordInput);
            target.removeEventListener('compositionend', endComposition);
            target.removeEventListener('blur', cancelFlush);
            document.removeEventListener('visibilitychange', visibilityChanged);
            window.removeEventListener('pagehide', suspendInput);
            window.removeEventListener('orientationchange', suspendInput);
            if (scope.shiftPressed)
                $rootScope.$broadcast('guacSyntheticKeyup', 0xFFE1);
            if (scope.ctrlPressed)
                $rootScope.$broadcast('guacSyntheticKeyup', 0xFFE3);
            if (scope.altPressed)
                $rootScope.$broadcast('guacSyntheticKeyup', 0xFFE9);
        });
    };
}]);
