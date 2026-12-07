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
 * A directive provides an editor for the clipboard content maintained by
 * clipboardService. Changes to the clipboard by clipboardService will
 * automatically be reflected in the editor, and changes in the editor will
 * automatically be reflected in the clipboard by clipboardService.
 */
angular.module('clipboard').directive('guacClipboard', ['$injector',
    function guacClipboard($injector) {

    // Required types
    const ClipboardData = $injector.get('ClipboardData');

    // Required services
    const $window           = $injector.get('$window');
    const clipboardService  = $injector.get('clipboardService');
    const preferenceService = $injector.get('preferenceService');

    /**
     * Configuration object for the guacClipboard directive.
     *
     * @type Object.<String, Object>
     */
    var config = {
        restrict    : 'E',
        replace     : true,
        templateUrl : 'app/clipboard/templates/guacClipboard.html'
    };

    // guacClipboard directive controller
    config.controller = ['$scope', '$injector', '$element',
            function guacClipboardController($scope, $injector, $element) {

        /**
         * The DOM element which will contain the clipboard contents within the
         * user interface provided by this directive. We populate the clipboard
         * editor via this DOM element rather than updating a model so that we
         * are prepared for future support of rich text contents.
         *
         * @type {!Element}
         */
        var element = $element[0].querySelectorAll('.clipboard')[0];

        /**
         * Whether clipboard contents should be displayed in the clipboard
         * editor. If false, clipboard contents will not be displayed until
         * the user manually reveals them.
         *
         * @type {!boolean}
         */
        $scope.contentsShown = false;

        /**
         * The image currently stored within the clipboard, or null if the
         * clipboard does not contain an image. The "url" property is an
         * object URL for the image, "type" is its mimetype, "size" is its
         * human-readable size, and "broken" is set to true if the image
         * cannot be displayed by the browser.
         *
         * @type {Object}
         */
        $scope.image = null;

        /**
         * Returns the given size as a human-readable string, using bytes,
         * KiB, or MiB as appropriate.
         *
         * @param {!number} bytes
         *     The size to format, in bytes.
         *
         * @returns {!string}
         *     The given size as a human-readable string.
         */
        const formatSize = function formatSize(bytes) {

            if (bytes < 1024)
                return bytes + ' B';

            if (bytes < 1048576)
                return (bytes / 1024).toFixed(1) + ' KiB';

            return (bytes / 1048576).toFixed(1) + ' MiB';

        };

        /**
         * Removes any image currently displayed within the clipboard editor,
         * releasing its object URL.
         */
        const releaseImage = function releaseImage() {

            if ($scope.image)
                URL.revokeObjectURL($scope.image.url);

            $scope.image = null;

        };

        /**
         * Returns the first image within the given list of files, if any.
         *
         * @param {FileList} files
         *     The files to search.
         *
         * @returns {File}
         *     The first image within the given list of files, or null if
         *     there is no such image.
         */
        const getImageFile = function getImageFile(files) {
            return Array.from(files || []).find((file) => /^image\//.test(file.type)) || null;
        };

        /**
         * Sets the clipboard to the given image file.
         *
         * @param {!File} file
         *     The image to assign to the clipboard.
         */
        const setClipboardImage = function setClipboardImage(file) {
            clipboardService.setClipboard(new ClipboardData({
                type : file.type,
                data : file
            }));
        };

        /**
         * Clears the clipboard, replacing its contents with empty text.
         */
        $scope.clearClipboard = function clearClipboard() {
            releaseImage();
            element.value = '';
            clipboardService.setClipboard(new ClipboardData({
                type : 'text/plain',
                data : ''
            }));
        };

        /**
         * Reveals the contents of the clipboard editor, automatically
         * assigning input focus to the editor if possible.
         */
        $scope.showContents = function showContents() {
            $scope.contentsShown = true;
            $window.setTimeout(function setFocus() {
                element.focus();
            }, 0);
        };

        /**
         * Rereads the contents of the clipboard field, updating the
         * ClipboardData object on the scope as necessary. The type of data
         * stored within the ClipboardData object will be heuristically
         * determined from the HTML contents of the clipboard field.
         */
        var updateClipboardData = function updateClipboardData() {

            // Read contents of clipboard textarea
            clipboardService.setClipboard(new ClipboardData({
                type : 'text/plain',
                data : element.value
            }));

        };

        /**
         * Updates the contents of the clipboard editor to the given data.
         *
         * @param {ClipboardData} data
         *     The ClipboardData to display within the clipboard editor for
         *     editing.
         */
        const updateClipboardEditor = function updateClipboardEditor(data) {

            releaseImage();

            // If the clipboard data is a string, render it as text
            if (typeof data.data === 'string')
                element.value = data.data;

            // Otherwise, display the data as an image
            else {
                element.value = '';
                $scope.image = {
                    url  : URL.createObjectURL(data.data),
                    type : data.type,
                    size : formatSize(data.data.size)
                };
            }

        };

        // Update the internally-stored clipboard data when events are fired
        // that indicate the clipboard field may have been changed
        element.addEventListener('input', updateClipboardData);
        element.addEventListener('change', updateClipboardData);

        // Set the clipboard to any image pasted into the clipboard editor,
        // unless non-empty text was pasted along with that image and text
        // takes precedence
        element.addEventListener('paste', function imagePasted(e) {

            if (!$scope.contentsShown || !e.clipboardData)
                return;

            const file = getImageFile(e.clipboardData.files);
            if (!file)
                return;

            if (e.clipboardData.getData('text/plain') && !preferenceService.preferences.preferImageClipboard)
                return;

            e.preventDefault();
            setClipboardImage(file);

        });

        /**
         * Returns whether the given drag/drop operation involves files.
         *
         * @param {DataTransfer} dataTransfer
         *     The data being dragged.
         *
         * @returns {!boolean}
         *     true if files are being dragged, false otherwise.
         */
        const isFileDrag = function isFileDrag(dataTransfer) {
            return !!dataTransfer && Array.from(dataTransfer.types || []).includes('Files');
        };

        // Allow files to be dropped onto the clipboard editor
        $element[0].addEventListener('dragover', function fileDragged(e) {
            if ($scope.contentsShown && isFileDrag(e.dataTransfer))
                e.preventDefault();
        });

        // Set the clipboard to any image dropped onto the clipboard editor,
        // ignoring all other files (which must not be opened by the browser,
        // navigating away from the connection)
        $element[0].addEventListener('drop', function fileDropped(e) {

            if (!$scope.contentsShown || !isFileDrag(e.dataTransfer))
                return;

            e.preventDefault();

            const file = getImageFile(e.dataTransfer.files);
            if (file)
                setClipboardImage(file);

        });

        // Note any image that cannot be displayed by the browser, such that
        // only its type and size are shown ("error" events do not bubble)
        $element[0].addEventListener('error', function imageFailed(e) {
            $scope.$evalAsync(function markImageBroken() {
                if ($scope.image && e.target.src === $scope.image.url)
                    $scope.image.broken = true;
            });
        }, true);

        // Release any displayed image when the editor is destroyed
        $scope.$on('$destroy', releaseImage);

        // Update remote clipboard if local clipboard changes
        $scope.$on('guacClipboard', function clipboardChanged(event, data) {
            updateClipboardEditor(data);
        });

        // Init clipboard editor with current clipboard contents
        clipboardService.getClipboard().then((data) => {
            updateClipboardEditor(data);
        }, angular.noop);

    }];

    return config;

}]);
