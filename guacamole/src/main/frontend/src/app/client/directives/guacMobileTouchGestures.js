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
 * Handles relative desktop pointing, terminal scrolling and two-finger zoom. Only the active gesture handler consumes a touch.
 */
angular.module('client').directive('guacMobileTouchGestures', [function() {
    return function(scope, element) {
        var main = element[0];
        var displayElement = main.querySelector('.display');
        var gesture = null;
        var lastTap = null;
        var pendingButton = null;

        /**
         * Finish a tap that was not continued as a drag.
         */
        function releasePending() {
            if (!pendingButton)
                return;
            window.clearTimeout(pendingButton.timer);
            pendingButton.pointer.left = false;
            pendingButton.client.sendMouseState(pendingButton.pointer);
            pendingButton = null;
        }

        // Timing is in milliseconds. All motion thresholds are in CSS pixels.
        var tapDuration = 300;
        var tapSlop = 8;
        var wheelStep = 20;

        /**
         * Determine which remote client owns the active touch mode.
         *
         * @returns {Guacamole.Client}
         *     The selected client, or null if native handling should continue.
         */
        function gestureClient() {
            if (!scope.$root.mobileInput || !scope.client)
                return null;

            var protocol = scope.client.protocol;
            return ((protocol === 'vnc' || protocol === 'rdp') && !scope.emulateAbsoluteMouse)
                || (protocol === 'ssh' && scope.emulateAbsoluteMouse) ? scope.client.client : null;
        }

        /**
         * Read a touch in viewport coordinates.
         *
         * @param {Touch} touch
         *     The finger being tracked.
         *
         * @returns {Object}
         *     The x and y coordinates of the contact.
         */
        function touchPoint(touch) {
            return { x: touch.clientX, y: touch.clientY };
        }

        /**
         * Calculate the distance between two points in CSS pixels.
         *
         * @param {Object} first
         *     The first point.
         *
         * @param {Object} second
         *     The second point.
         *
         * @returns {Number}
         *     The distance between the points.
         */
        function distance(first, second) {
            return Math.hypot(first.x - second.x, first.y - second.y);
        }

        /**
         * Return the center of the first two fingers in viewport coordinates.
         *
         * @param {TouchList} touches
         *     The contacts participating in the gesture.
         *
         * @returns {Object}
         *     The x and y coordinates of the midpoint.
         */
        function midpoint(touches) {
            return {
                x: (touches[0].clientX + touches[1].clientX) / 2,
                y: (touches[0].clientY + touches[1].clientY) / 2
            };
        }

        /**
         * Limit a coordinate or scale to the given inclusive bounds.
         *
         * @param {Number} value
         *     The value to constrain.
         *
         * @param {Number} minimum
         *     The smallest allowed value.
         *
         * @param {Number} maximum
         *     The largest allowed value.
         *
         * @returns {Number}
         *     The constrained value.
         */
        function clamp(value, minimum, maximum) {
            return Math.max(minimum, Math.min(maximum, value));
        }

        /**
         * Send the current button mask and coordinates to the gesture owner.
         */
        function sendPointer() {
            if (!gesture.terminal)
                gesture.display.showCursor(true);
            gesture.client.sendMouseState(gesture.pointer);
        }

        /**
         * Send a complete press and release at the current pointer position.
         *
         * @param {String} button
         *     The mouse state property for the button.
         */
        function clickButton(button) {
            gesture.pointer[button] = true;
            sendPointer();
            gesture.pointer[button] = false;
            sendPointer();
        }

        /**
         * Translate a viewport position into a cell location in display pixels.
         *
         * @param {Object} point
         *     The current position in viewport coordinates.
         */
        function positionTerminalPointer(point) {
            var bounds = displayElement.getBoundingClientRect();
            var scale = gesture.display.getScale();
            gesture.pointer.x = clamp((point.x - bounds.left) / scale, 0, gesture.display.getWidth() - 1);
            gesture.pointer.y = clamp((point.y - bounds.top) / scale, 0, gesture.display.getHeight() - 1);
        }

        /**
         * Stop long-press detection and release any button held by a drag.
         */
        function releaseGesture() {
            if (gesture)
                window.clearTimeout(gesture.hold);
            if (gesture && gesture.pointer.left) {
                gesture.pointer.left = false;
                sendPointer();
            }
            gesture = null;
        }

        /**
         * Capture the initial tile and recognize a continuation of the last tap.
         *
         * @param {Event} event
         *     The browser event that triggered the update.
         */
        function startTouch(event) {
            var client = gestureClient();
            if (!client)
                return;

            var display = client.getDisplay();
            if (!display.getWidth() || !display.getHeight())
                return;

            if (!gesture) {
                var terminal = scope.client.protocol === 'ssh';
                scope.$apply(function() { scope.$emit('guacTouchFocus', scope.client); });
                var point = touchPoint(event.touches[0]);
                var now = Date.now();
                gesture = {
                    client: client,
                    display: display,
                    terminal: terminal,
                    pointer: new Guacamole.Mouse.State({ x: display.cursorX, y: display.cursorY }),
                    start: point,
                    previous: point,
                    time: now,
                    fingers: 1,
                    moved: false,
                    edge: point.x - main.getBoundingClientRect().left <= 24
                };

                if (terminal) {
                    positionTerminalPointer(point);
                    gesture.wheelY = point.y;
                }

                var repeat = event.touches.length === 1 && lastTap
                    && now - lastTap.time <= tapDuration && distance(point, lastTap.point) <= 32;
                if (pendingButton && repeat && !terminal && pendingButton.client === client) {
                    window.clearTimeout(pendingButton.timer);
                    gesture.pointer = pendingButton.pointer;
                    gesture.continued = true;
                    gesture.edge = false;
                    pendingButton = null;
                }
                else
                    releasePending();

                if (repeat && terminal) {
                    gesture.pointer.left = true;
                    gesture.edge = false;
                    sendPointer();
                }
                else if (terminal) {
                    gesture.hold = window.setTimeout(function() {
                        gesture.mode = 'hold';
                        clickButton('right');
                    }, 500);
                }
                lastTap = null;
            }

            if (event.touches.length > 1)
                window.clearTimeout(gesture.hold);
            gesture.fingers = Math.max(gesture.fingers, event.touches.length);
            if (gesture.fingers > 1 && gesture.pointer.left) {
                gesture.pointer.left = false;
                gesture.moved = true;
                sendPointer();
            }

            if (event.touches.length === 2 && gesture.fingers === 2) {
                gesture.center = midpoint(event.touches);
                gesture.wheelY = gesture.center.y;
                gesture.span = distance(touchPoint(event.touches[0]), touchPoint(event.touches[1]));
                if (gesture.terminal)
                    positionTerminalPointer(gesture.center);
            }
        }

        /**
         * Move a relative pointer and keep it inside the visible display.
         *
         * @param {Object} point
         *     The current position in viewport coordinates.
         */
        function movePointer(point) {
            var bounds = displayElement.getBoundingClientRect();
            var viewport = main.getBoundingClientRect();
            var scale = gesture.display.getScale();
            var pointer = gesture.pointer;
            pointer.x = clamp(pointer.x + (point.x - gesture.previous.x) / scale,
                0, gesture.display.getWidth() - 1);
            pointer.y = clamp(pointer.y + (point.y - gesture.previous.y) / scale,
                0, gesture.display.getHeight() - 1);
            gesture.previous = point;
            sendPointer();

            var x = bounds.left + pointer.x * scale;
            var y = bounds.top + pointer.y * scale;
            main.scrollLeft += x - clamp(x, viewport.left, viewport.right - 1);
            main.scrollTop += y - clamp(y, viewport.top, viewport.bottom - 1);
            scope.client.clientProperties.scrollLeft = main.scrollLeft;
            scope.client.clientProperties.scrollTop = main.scrollTop;
        }

        /**
         * Distinguish a pinch from parallel scrolling and preserve the zoom anchor.
         *
         * @param {TouchList} touches
         *     The contacts participating in the gesture.
         */
        function moveTwoFingers(touches) {
            var center = midpoint(touches);
            var span = distance(touchPoint(touches[0]), touchPoint(touches[1]));
            var spanChange = Math.abs(span - gesture.span);
            var yChange = center.y - gesture.center.y;

            if (!gesture.mode) {
                if (gesture.span > 0 && spanChange >= 10 && spanChange >= distance(center, gesture.center)) {
                    var bounds = displayElement.getBoundingClientRect();
                    gesture.mode = 'zoom';
                    gesture.scale = gesture.display.getScale();
                    gesture.anchorX = (gesture.center.x - bounds.left) / gesture.scale;
                    gesture.anchorY = (gesture.center.y - bounds.top) / gesture.scale;
                }
                else if (Math.abs(yChange) >= tapSlop && Math.abs(yChange) >= spanChange)
                    gesture.mode = 'scroll';
                else if (distance(center, gesture.center) >= tapSlop || spanChange >= tapSlop)
                    gesture.moved = true;
            }

            if (gesture.mode === 'zoom') {
                var properties = scope.client.clientProperties;
                var scale = clamp(gesture.scale * span / gesture.span, properties.minScale, properties.maxScale);
                scope.$apply(function() {
                    properties.autoFit = gesture.terminal && scale === properties.minScale;
                    properties.scale = scale;
                });
                var resized = displayElement.getBoundingClientRect();
                main.scrollLeft += resized.left + gesture.anchorX * scale - center.x;
                main.scrollTop += resized.top + gesture.anchorY * scale - center.y;
                properties.scrollLeft = main.scrollLeft;
                properties.scrollTop = main.scrollTop;
            }
            else if (gesture.mode === 'scroll') {
                scrollToFinger(center.y);
            }
        }

        /**
         * Emit whole wheel steps while retaining the fractional displacement.
         *
         * @param {Number} y
         *     The current vertical position in CSS pixels.
         */
        function scrollToFinger(y) {
            while (Math.abs(y - gesture.wheelY) >= wheelStep) {
                var direction = y > gesture.wheelY ? 1 : -1;
                gesture.wheelY += direction * wheelStep;
                var scrollDown = gesture.terminal ? direction < 0 : direction > 0;
                clickButton(scrollDown ? 'down' : 'up');
            }
        }

        /**
         * Route motion according to the gesture selected by the first movement.
         *
         * @param {Event} event
         *     The browser event that triggered the update.
         */
        function moveTouch(event) {
            if (!gesture || event.touches.length !== gesture.fingers || gesture.mode === 'menu' || gesture.mode === 'hold')
                return;

            if (gesture.fingers === 2) {
                moveTwoFingers(event.touches);
                return;
            }

            var point = touchPoint(event.touches[0]);
            if (gesture.fingers === 1) {
                if (distance(point, gesture.start) >= tapSlop)
                    window.clearTimeout(gesture.hold);
                if (gesture.edge) {
                    var dx = point.x - gesture.start.x;
                    var dy = Math.abs(point.y - gesture.start.y);
                    if (dy >= 10 || dx < -tapSlop)
                        gesture.edge = false;
                    else if (dx >= 64) {
                        gesture.mode = 'menu';
                        scope.$apply(function() { scope.$emit('guacShowMenu'); });
                    }
                    if (gesture.edge) {
                        gesture.moved = gesture.moved || dx >= tapSlop;
                        return;
                    }
                }
                if (gesture.moved || distance(point, gesture.start) >= tapSlop) {
                    gesture.moved = true;
                    if (!gesture.terminal)
                        movePointer(point);
                    else if (gesture.pointer.left) {
                        // A second press after a tap drags a selection.
                        positionTerminalPointer(point);
                        sendPointer();
                    }
                    else {
                        // Keep wheel events in the pane where the drag began.
                        if (!gesture.mode)
                            gesture.mode = Math.abs(point.y - gesture.start.y) >=
                                Math.abs(point.x - gesture.start.x) ? 'scroll' : 'pan';
                        if (gesture.mode === 'scroll')
                            scrollToFinger(point.y);
                        else {
                            main.scrollLeft += gesture.previous.x - point.x;
                            gesture.previous = point;
                        }
                    }
                }
            }
            else if (distance(point, gesture.start) >= tapSlop)
                gesture.moved = true;
        }

        /**
         * Finish a drag or recognize a tap once the last finger is lifted.
         *
         * @param {Event} event
         *     The browser event that triggered the update.
         */
        function endTouch(event) {
            if (!gesture || event.touches.length)
                return;

            if (gesture.continued && gesture.fingers === 1 && !gesture.moved
                    && !gesture.mode && Date.now() - gesture.time <= tapDuration) {
                // Two short taps still produce a normal double-click.
                gesture.pointer.left = false;
                sendPointer();
                clickButton('left');
                releaseGesture();
                return;
            }

            if ((!gesture.terminal || gesture.fingers === 1) && !gesture.pointer.left
                    && !gesture.moved && !gesture.mode
                    && (gesture.terminal || Date.now() - gesture.time <= tapDuration)) {
                var button = ['left', 'right', 'middle'][gesture.fingers - 1];
                if (button === 'left' && !gesture.terminal) {
                    gesture.pointer.left = true;
                    sendPointer();
                    pendingButton = {
                        client: gesture.client,
                        pointer: gesture.pointer,
                        timer: window.setTimeout(releasePending, tapDuration)
                    };
                    lastTap = { time: Date.now(), point: gesture.start };
                    gesture = null;
                    return;
                }
                if (button)
                    clickButton(button);
                if (button === 'left')
                    lastTap = { time: Date.now(), point: gesture.start };
            }
            releaseGesture();
        }

        var handlers = { touchstart: startTouch, touchmove: moveTouch, touchend: endTouch, touchcancel: reset };
        /**
         * Dispatch only gestures owned by the selected emulation mode.
         *
         * @param {Event} event
         *     The browser event that triggered the update.
         */
        function captureTouch(event) {
            if (!gestureClient())
                return;

            event.preventDefault();
            event.stopImmediatePropagation();
            handlers[event.type](event);
        }

        /**
         * Cancel delayed clicks and release any button held by this directive.
         */
        function reset() {
            releasePending();
            releaseGesture();
            lastTap = null;
        }

        /**
         * Cancel unfinished input when the browser hides this document.
         */
        function visibilityChanged() {
            if (document.hidden)
                reset();
        }

        document.addEventListener('visibilitychange', visibilityChanged);
        window.addEventListener('blur', reset);
        window.addEventListener('pagehide', reset);
        window.addEventListener('orientationchange', reset);
        Object.keys(handlers).forEach(function(type) {
            main.addEventListener(type, captureTouch, { capture: true, passive: false });
        });

        scope.$watch(gestureClient, function(client, previous) {
            if (client !== previous)
                reset();
        });
        scope.$on('$destroy', function() {
            reset();
            document.removeEventListener('visibilitychange', visibilityChanged);
            window.removeEventListener('blur', reset);
            window.removeEventListener('pagehide', reset);
            window.removeEventListener('orientationchange', reset);
            Object.keys(handlers).forEach(function(type) {
                main.removeEventListener(type, captureTouch, true);
            });
        });
    };
}]);

/**
 * Assigns keyboard focus to the client selected by a touch gesture.
 */
angular.module('client').directive('guacTouchFocus', [function() {
    return function(scope) {
        scope.$on('guacTouchFocus', function(event, client) {
            scope.getFocusAssignmentCallback(client)(false, false);
        });
    };
}]);
