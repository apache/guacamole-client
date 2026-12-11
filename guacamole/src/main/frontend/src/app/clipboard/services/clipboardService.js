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
 * A service for maintaining and accessing clipboard data. If possible, this
 * service will leverage the local clipboard. If the local clipboard is not
 * available, an internal in-memory clipboard will be used instead.
 */
angular.module('clipboard').factory('clipboardService', ['$injector',
        function clipboardService($injector) {

    // Get required services
    const $q                    = $injector.get('$q');
    const $window               = $injector.get('$window');
    const $rootScope            = $injector.get('$rootScope');
    const preferenceService     = $injector.get('preferenceService');
    const sessionStorageFactory = $injector.get('sessionStorageFactory');

    // Required types
    const ClipboardData = $injector.get('ClipboardData');

    /**
     * Getter/setter which retrieves or sets the current stored clipboard
     * contents. The stored clipboard contents are strictly internal to
     * Guacamole, and may not reflect the local clipboard if local clipboard
     * access is unavailable.
     *
     * @type Function
     */
    const storedClipboardData = sessionStorageFactory.create(new ClipboardData());

    var service = {};

    // Forget any images written to or read from the local clipboard once
    // the user has logged out
    $rootScope.$on('guacLogout', function userLoggedOut() {
        lastWritten = null;
        lastMatchedRead = null;
    });

    /**
     * The amount of time to wait before actually serving a request to read
     * clipboard data, in milliseconds. Providing a reasonable delay between
     * request and read attempt allows the cut/copy operation to settle, in
     * case the data we are anticipating to be present is not actually present
     * in the clipboard yet.
     *
     * @constant
     * @type Number
     */
    var CLIPBOARD_READ_DELAY = 100;

    /**
     * The promise associated with the current pending clipboard read attempt.
     * If no clipboard read is active, this will be null.
     *
     * @type Promise.<ClipboardData>
     */
    var pendingRead = null;

    /**
     * The maximum number of pixels an image may have for its decoded pixel
     * data to be fingerprinted. Images larger than this are never recognized
     * as matching an image previously written to the local clipboard.
     *
     * @constant
     * @type Number
     */
    const MAX_FINGERPRINT_PIXELS = 16000000;

    /**
     * The means by which the local clipboard will be read: 'read' if the
     * Asynchronous Clipboard API's read() function should be used, allowing
     * images to be read, or 'legacy' if only text should be read using
     * readText() or document.execCommand(). If this has not yet been
     * determined, this will be null.
     *
     * @type String
     */
    let readMode = null;

    /**
     * The promise associated with the determination of readMode, or null if
     * readMode has not yet been determined.
     *
     * @type Promise.<String>
     */
    let readModeDetection = null;

    /**
     * The image most recently written to (or read from) the local clipboard
     * by this service, or null if the stored clipboard contents have since
     * changed to anything else (or no such image exists). The "data"
     * property is the stored ClipboardData of that image, and the "fp"
     * property is the fingerprint of its decoded pixels, as produced by
     * getFingerprint(), or null if no fingerprint could be produced.
     *
     * @type {{ data: ClipboardData, fp: Object }}
     */
    let lastWritten = null;

    /**
     * The size and SHA-256 hash of the raw contents of the image most
     * recently read from the local clipboard that was found to match
     * lastWritten, allowing future reads of the same image to be matched
     * without decoding the image again. If there is no such image, this will
     * be null.
     *
     * @type {{ size: Number, hash: String }}
     */
    let lastMatchedRead = null;

    /**
     * The promise associated with the handling of the most recently pasted
     * image, or null if no pasted image is currently being handled.
     *
     * @type Promise
     */
    let pendingPaste = null;

    /**
     * The promise associated with the current clipboard resynchronization,
     * resolved once any data read from the local clipboard has been stored,
     * or null if no resynchronization is in progress.
     *
     * @type Promise
     */
    let pendingResync = null;

    /**
     * Reference to the window.document object.
     *
     * @private
     * @type HTMLDocument
     */
    var document = $window.document;

    /**
     * The textarea that will be used to hold the local clipboard contents.
     *
     * @type Element
     */
    var clipboardContent = document.createElement('textarea');

    // Ensure clipboard target is selectable but not visible
    clipboardContent.className = 'clipboard-service-target';

    // Add clipboard target to DOM
    document.body.appendChild(clipboardContent);

    /**
     * Stops the propagation of the given event through the DOM tree. This is
     * identical to invoking stopPropagation() on the event directly, except
     * that this function is usable as an event handler itself.
     *
     * @param {Event} e
     *     The event whose propagation through the DOM tree should be stopped.
     */
    var stopEventPropagation = function stopEventPropagation(e) {
        e.stopPropagation();
    };

    // Prevent events generated due to execCommand() from disturbing external things
    clipboardContent.addEventListener('cut',   stopEventPropagation);
    clipboardContent.addEventListener('copy',  stopEventPropagation);
    clipboardContent.addEventListener('paste', stopEventPropagation);
    clipboardContent.addEventListener('input', stopEventPropagation);

    /**
     * A stack of past node selection ranges. A range convering the nodes
     * currently selected within the document can be pushed onto this stack
     * with pushSelection(), and the most recently pushed selection can be
     * popped off the stack (and thus re-selected) with popSelection().
     *
     * @type Range[]
     */
    var selectionStack = [];

    /**
     * Pushes the current selection range to the selection stack such that it
     * can later be restored with popSelection().
     */
    var pushSelection = function pushSelection() {

        // Add a range representing the current selection to the stack
        var selection = $window.getSelection();
        if (selection.getRangeAt && selection.rangeCount)
            selectionStack.push(selection.getRangeAt(0));

    };

    /**
     * Pops a selection range off the selection stack restoring the document's
     * previous selection state. The selection range will be the most recent
     * selection range pushed by pushSelection(). If there are no selection
     * ranges currently on the stack, this function has no effect.
     */
    var popSelection = function popSelection() {

        // Pull one selection range from the stack
        var range = selectionStack.pop();
        if (!range)
            return;

        // Replace any current selection with the retrieved selection
        var selection = $window.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);

    };

    /**
     * Selects all nodes within the given element. This will replace the
     * current selection with a new selection range that covers the element's
     * contents. If the original selection should be preserved, use
     * pushSelection() and popSelection().
     *
     * @param {Element} element
     *     The element whose contents should be selected.
     */
    var selectAll = function selectAll(element) {

        // Use the select() function defined for input elements, if available
        if (element.select)
            element.select();

        // Fallback to manual manipulation of the selection
        else {

            // Generate a range which selects all nodes within the given element
            var range = document.createRange();
            range.selectNodeContents(element);

            // Replace any current selection with the generated range
            var selection = $window.getSelection();
            selection.removeAllRanges();
            selection.addRange(range);

        }

    };

    /**
     * Returns the SHA-256 hash of the given data as a hexadecimal string.
     *
     * @param {ArrayBuffer|ArrayBufferView} buffer
     *     The data to hash.
     *
     * @returns {Promise.<String>}
     *     A promise that resolves with the hexadecimal SHA-256 hash of the
     *     given data.
     */
    const sha256 = function sha256(buffer) {
        return $window.crypto.subtle.digest('SHA-256', buffer).then(function hashed(hash) {
            return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, '0')).join('');
        });
    };

    /**
     * Returns whether pixel fingerprints can be produced for an image having
     * the given dimensions.
     *
     * @param {ImageBitmap} bitmap
     *     The decoded image.
     *
     * @returns {Boolean}
     *     true if a fingerprint can be produced for the given image, false
     *     otherwise.
     */
    const canFingerprint = function canFingerprint(bitmap) {
        return !!($window.crypto && $window.crypto.subtle)
            && bitmap.width * bitmap.height <= MAX_FINGERPRINT_PIXELS;
    };

    /**
     * Draws the given decoded image onto a new canvas of the same size.
     *
     * @param {ImageBitmap} bitmap
     *     The decoded image to draw.
     *
     * @returns {HTMLCanvasElement}
     *     A new canvas containing the given image.
     */
    const drawImage = function drawImage(bitmap) {
        const canvas = document.createElement('canvas');
        canvas.width = bitmap.width;
        canvas.height = bitmap.height;
        canvas.getContext('2d', { willReadFrequently : true }).drawImage(bitmap, 0, 0);
        return canvas;
    };

    /**
     * Produces a fingerprint of the pixels of the given decoded image, which
     * must already have been drawn onto the given canvas. The fingerprint
     * consists of the image width ("w"), height ("h"), and the SHA-256 hash
     * of its RGBA pixel data ("hash").
     *
     * @param {ImageBitmap} bitmap
     *     The decoded image.
     *
     * @param {HTMLCanvasElement} canvas
     *     A canvas containing the given image, as produced by drawImage().
     *
     * @returns {Promise.<Object>}
     *     A promise that resolves with the fingerprint of the given image.
     */
    const getFingerprint = function getFingerprint(bitmap, canvas) {
        const w = bitmap.width;
        const h = bitmap.height;
        const pixels = canvas.getContext('2d', { willReadFrequently : true }).getImageData(0, 0, w, h).data;
        return sha256(pixels).then((hash) => ({ w, h, hash }));
    };

    /**
     * Decodes the given image, producing a PNG version of that image along
     * with a fingerprint of its pixels. If the given image is already a PNG,
     * the original image is used as-is.
     *
     * @param {Blob} blob
     *     The image to decode.
     *
     * @returns {Promise.<{ png: Blob, fp: Object }>}
     *     A promise that resolves with the PNG version of the given image
     *     ("png") and the fingerprint of its pixels ("fp"), which will be null
     *     if no fingerprint can be produced. The promise is rejected if the
     *     image cannot be decoded.
     */
    const normalizeImage = function normalizeImage(blob) {

        if (!$window.createImageBitmap)
            return Promise.reject(new Error('Images cannot be decoded.'));

        return $window.createImageBitmap(blob).then(function imageDecoded(bitmap) {

            try {

                const isPNG = blob.type === 'image/png';
                const fingerprint = canFingerprint(bitmap);

                // The image need only be drawn if conversion or
                // fingerprinting is required
                if (isPNG && !fingerprint)
                    return { png : blob, fp : null };

                const canvas = drawImage(bitmap);

                const fp = fingerprint ? getFingerprint(bitmap, canvas) : null;
                const png = isPNG ? blob : new Promise(function convert(resolve, reject) {
                    canvas.toBlob((result) => result ? resolve(result) : reject(new Error('Image conversion failed.')), 'image/png');
                });

                return Promise.all([ png, fp ]).then(function imageNormalized(results) {
                    return { png : results[0], fp : results[1] };
                })['finally'](function cleanup() {
                    canvas.width = canvas.height = 0;
                });

            }

            // The bitmap is no longer needed once drawn (or if drawing fails)
            finally {
                bitmap.close();
            }

        });

    };

    /**
     * Decodes the given image and produces a fingerprint of its pixels, as
     * described by getFingerprint().
     *
     * @param {Blob} blob
     *     The image to fingerprint.
     *
     * @param {Object} [expected]
     *     A fingerprint whose dimensions the image must have. If the image
     *     has different dimensions, its pixels are not considered.
     *
     * @returns {Promise.<Object>}
     *     A promise that resolves with the fingerprint of the given image, or
     *     with null if no fingerprint can be produced or the image does not
     *     have the expected dimensions. The promise is rejected if the image
     *     cannot be decoded.
     */
    const fingerprintImage = function fingerprintImage(blob, expected) {

        if (!$window.createImageBitmap)
            return Promise.resolve(null);

        return $window.createImageBitmap(blob).then(function imageDecoded(bitmap) {

            let canvas = null;
            try {

                // Compare dimensions before considering pixel data
                if (!canFingerprint(bitmap)
                        || (expected && (bitmap.width !== expected.w || bitmap.height !== expected.h)))
                    return null;

                canvas = drawImage(bitmap);
                return getFingerprint(bitmap, canvas);

            }

            // The pixel data has already been copied by getFingerprint()
            finally {
                bitmap.close();
                if (canvas)
                    canvas.width = canvas.height = 0;
            }

        });

    };

    /**
     * Returns whether the given image is the same image most recently written
     * to the local clipboard by this service, as determined by comparing the
     * fingerprints of their decoded pixels.
     *
     * @param {Blob} blob
     *     The image to compare.
     *
     * @returns {Promise.<Boolean>}
     *     A promise that resolves with true if the given image matches the
     *     image most recently written to the local clipboard, false
     *     otherwise.
     */
    const matchesLastWritten = function matchesLastWritten(blob) {

        const written = lastWritten;
        if (!written || !written.fp)
            return Promise.resolve(false);

        const fp = written.fp;
        return blob.arrayBuffer().then(sha256).then(function rawHashed(rawHash) {

            const read = { size : blob.size, hash : rawHash };

            // Skip decoding entirely if these exact bytes were already found
            // to match
            if (lastMatchedRead && lastMatchedRead.size === read.size && lastMatchedRead.hash === read.hash)
                return true;

            return fingerprintImage(blob, fp).then(function compare(other) {

                const matched = !!other && other.hash === fp.hash;
                if (matched && lastWritten === written)
                    lastMatchedRead = read;

                return matched;

            });

        });

    };

    /**
     * Returns the ClipboardData already known to this service that represents
     * the same image as the given ClipboardData, if any. The stored clipboard
     * contents are returned if they are byte-for-byte identical to the given
     * data, and the image most recently written to the local clipboard is
     * returned if its decoded pixels match those of the given data. If
     * neither matches, or the given data is not an image, the given data is
     * returned as-is.
     *
     * @param {ClipboardData} data
     *     The clipboard data to canonicalize.
     *
     * @returns {Promise.<ClipboardData>}
     *     A promise that resolves with the canonical ClipboardData for the
     *     given data. This promise is always resolved.
     */
    const canonicalize = function canonicalize(data) {

        if (typeof data.data === 'string')
            return Promise.resolve(data);

        const stored = storedClipboardData();
        const storedMatch = (typeof stored.data !== 'string' && stored.type === data.type)
                ? service.blobsEqual(stored.data, data.data) : Promise.resolve(false);

        return storedMatch.then(function storedCompared(matched) {

            if (matched)
                return stored;

            // The image most recently written is only relevant if it is
            // still the stored clipboard content (otherwise the remote
            // clipboard may since have changed)
            const written = lastWritten;
            if (!written || written.data !== stored)
                return data;

            return matchesLastWritten(data.data).then((matched) => matched ? written.data : data);

        })['catch'](() => data);

    };

    /**
     * Sets the local clipboard, if possible, to the given text.
     *
     * @param {ClipboardData} data
     *     The data to assign to the local clipboard should be set.
     *
     * @return {Promise}
     *     A promise that will resolve if setting the clipboard was successful,
     *     and will reject if it failed.
     */
    const setLocalClipboard = function setLocalClipboard(data) {

        var deferred = $q.defer();

        // Images can only be written using the Asynchronous Clipboard API,
        // and only after first verifying that the image can be decoded
        if (typeof data.data !== 'string') {

            if (navigator.clipboard && navigator.clipboard.write && $window.ClipboardItem) {
                normalizeImage(data.data)['catch'](function imageDecodeFailed(e) {
                    console.warn('Unable to decode clipboard image (%s); local clipboard left unchanged.', data.type);
                    throw e;
                }).then(function imageDecoded(image) {
                    return navigator.clipboard.write([
                        new $window.ClipboardItem({ 'image/png' : image.png })
                    ]).then(() => image);
                }).then(function imageWritten(image) {
                    lastWritten = { fp : image.fp, data : data };
                    lastMatchedRead = null;
                    deferred.resolve();
                }, deferred.reject);
            }

            else
                deferred.reject();

            return deferred.promise;

        }

        try {

            // Attempt to read the clipboard using the Asynchronous Clipboard
            // API, if it's available
            if (navigator.clipboard && navigator.clipboard.writeText) {
                if (data.type === 'text/plain') {
                    navigator.clipboard.writeText(data.data).then(deferred.resolve, deferred.reject);
                    return deferred.promise;
                }
            }

        }

        // Ignore any hard failures to use Asynchronous Clipboard API, falling
        // back to traditional document.execCommand()
        catch (ignore) {}

        // Track the originally-focused element prior to changing focus
        var originalElement = document.activeElement;
        pushSelection();

        // Copy the given value into the clipboard DOM element
        clipboardContent.value = data.data;

        // Select all data within the clipboard target
        clipboardContent.focus();
        selectAll(clipboardContent);

        // Attempt to copy data from clipboard element into local clipboard
        if (document.execCommand('copy'))
            deferred.resolve();
        else
            deferred.reject();

        // Unfocus the clipboard DOM event to avoid mobile keyboard opening,
        // restoring whichever element was originally focused
        clipboardContent.blur();
        originalElement.focus();
        popSelection();

        return deferred.promise;
    };

    /**
     * Returns whether the two given Blobs have identical type and contents.
     *
     * @param {Blob} a
     *     The first Blob to compare.
     *
     * @param {Blob} b
     *     The second Blob to compare.
     *
     * @returns {Promise.<Boolean>}
     *     A promise that resolves with true if the given Blobs are identical,
     *     false otherwise.
     */
    service.blobsEqual = function blobsEqual(a, b) {

        if (a === b)
            return Promise.resolve(true);

        if (a.type !== b.type || a.size !== b.size)
            return Promise.resolve(false);

        return Promise.all([ a.arrayBuffer(), b.arrayBuffer() ]).then(function compare(buffers) {
            const x = new Uint8Array(buffers[0]);
            const y = new Uint8Array(buffers[1]);
            for (let i = 0; i < x.length; i++) {
                if (x[i] !== y[i])
                    return false;
            }
            return true;
        });

    };

    /**
     * Parses the given data URL, returning its decoded contents as a new Blob.
     * If the URL is not a valid data URL, null will be returned instead.
     *
     * @param {String} url
     *     The data URL to parse.
     *
     * @returns {Blob}
     *     A new Blob containing the decoded contents of the data URL, or null
     *     if the URL is not a valid data URL.
     */
    service.parseDataURL = function parseDataURL(url) {

        // Parse given string as a data URL
        var result = /^data:([^;]*);base64,([a-zA-Z0-9+/]*[=]*)$/.exec(url);
        if (!result)
            return null;

        // Pull the mimetype and base64 contents of the data URL
        var type = result[1];
        var data = $window.atob(result[2]);

        // Convert the decoded binary string into a typed array
        var buffer = new Uint8Array(data.length);
        for (var i = 0; i < data.length; i++)
            buffer[i] = data.charCodeAt(i);

        // Produce a proper blob containing the data and type provided in
        // the data URL
        return new Blob([buffer], { type : type });

    };

    /**
     * Returns the content of the given element as plain, unformatted text,
     * preserving only individual characters and newlines. Formatting, images,
     * etc. are not taken into account.
     *
     * @param {Element} element
     *     The element whose text content should be returned.
     *
     * @returns {String}
     *     The plain text contents of the given element, including newlines and
     *     spacing but otherwise without any formatting.
     */
    service.getTextContent = function getTextContent(element) {

        var blocks = [];
        var currentBlock = '';

        // For each child of the given element
        var current = element.firstChild;
        while (current) {

            // Simply append the content of any text nodes
            if (current.nodeType === Node.TEXT_NODE)
                currentBlock += current.nodeValue;

            // Render <br> as a newline character
            else if (current.nodeName === 'BR')
                currentBlock += '\n';

            // Render <img> as alt text, if available
            else if (current.nodeName === 'IMG')
                currentBlock += current.getAttribute('alt') || '';

            // For all other nodes, handling depends on whether they are
            // block-level elements
            else {

                // If we are entering a new block context, start a new block if
                // the current block is non-empty
                if (currentBlock.length && $window.getComputedStyle(current).display === 'block') {

                    // Trim trailing newline (would otherwise inflate the line count by 1)
                    if (currentBlock.substring(currentBlock.length - 1) === '\n')
                        currentBlock = currentBlock.substring(0, currentBlock.length - 1);

                    // Finish current block and start a new block
                    blocks.push(currentBlock);
                    currentBlock = '';

                }

                // Append the content of the current element to the current block
                currentBlock += service.getTextContent(current);

            }

            current = current.nextSibling;

        }

        // Add any in-progress block
        if (currentBlock.length)
            blocks.push(currentBlock);

        // Combine all non-empty blocks, separated by newlines
        return blocks.join('\n');

    };

    /**
     * Replaces the current text content of the given element with the given
     * text. To avoid affecting the position of the cursor within an editable
     * element, or firing unnecessary DOM modification events, the underlying
     * <code>textContent</code> property of the element is only touched if
     * doing so would actually change the text.
     *
     * @param {Element} element
     *     The element whose text content should be changed.
     *
     * @param {String} text
     *     The text content to assign to the given element.
     */
    service.setTextContent = function setTextContent(element, text) {

        // Strip out any images
        $(element).find('img').remove();

        // Reset text content only if doing so will actually change the content
        if (service.getTextContent(element) !== text)
            element.textContent = text;

    };

    /**
     * Returns the URL of the single image within the given element, if the
     * element truly contains only one child and that child is an image. If the
     * content of the element is mixed or not an image, null is returned.
     *
     * @param {Element} element
     *     The element whose image content should be retrieved.
     *
     * @returns {String}
     *     The URL of the image contained within the given element, if that
     *     element contains only a single child element which happens to be an
     *     image, or null if the content of the element is not purely an image.
     */
    service.getImageContent = function getImageContent(element) {

        // Return the source of the single child element, if it is an image
        var firstChild = element.firstChild;
        if (firstChild && firstChild.nodeName === 'IMG' && !firstChild.nextSibling)
            return firstChild.getAttribute('src');

        // Otherwise, the content of this element is not simply an image
        return null;

    };

    /**
     * Replaces the current contents of the given element with a single image
     * having the given URL. To avoid affecting the position of the cursor
     * within an editable element, or firing unnecessary DOM modification
     * events, the content of the element is only touched if doing so would
     * actually change content.
     *
     * @param {Element} element
     *     The element whose image content should be changed.
     *
     * @param {String} url
     *     The URL of the image which should be assigned as the contents of the
     *     given element.
     */
    service.setImageContent = function setImageContent(element, url) {

        // Retrieve the URL of the current image contents, if any
        var currentImage = service.getImageContent(element);

        // If the current contents are not the given image (or not an image
        // at all), reassign the contents
        if (currentImage !== url) {

            // Clear current contents
            element.innerHTML = '';

            // Add a new image as the sole contents of the element
            var img = document.createElement('img');
            img.src = url;
            element.appendChild(img);

        }

    };

    /**
     * Get the current value of the local clipboard as text, using either the
     * Asynchronous Clipboard API's readText() or document.execCommand().
     *
     * @return {Promise.<ClipboardData>}
     *     A promise that will resolve with the contents of the local clipboard
     *     if getting the clipboard was successful, and will reject if it
     *     failed.
     */
    const getLegacyLocalClipboard = function getLegacyLocalClipboard() {

        // If the clipboard is already being read, do not overlap the read
        // attempts; instead share the result across all requests
        if (pendingRead)
            return pendingRead;

        var deferred = $q.defer();

        try {

            // Attempt to read the clipboard using the Asynchronous Clipboard
            // API, if it's available
            if (navigator.clipboard && navigator.clipboard.readText) {

                navigator.clipboard.readText().then(function textRead(text) {
                    deferred.resolve(new ClipboardData({
                        type : 'text/plain',
                        data : text
                    }));
                }, deferred.reject);

                return deferred.promise;

            }

        }

        // Ignore any hard failures to use Asynchronous Clipboard API, falling
        // back to traditional document.execCommand()
        catch (ignore) {}

        // Track the originally-focused element prior to changing focus
        var originalElement = document.activeElement;

        /**
         * Attempts to paste the clipboard contents into the
         * currently-focused element. The promise related to the current
         * attempt to read the clipboard will be resolved or rejected
         * depending on whether the attempt to paste succeeds.
         */
        var performPaste = function performPaste() {

            // Attempt paste local clipboard into clipboard DOM element
            if (document.execCommand('paste'))
                deferred.resolve(new ClipboardData({
                    type : 'text/plain',
                    data : clipboardContent.value
                }));

            // Otherwise, reading from the clipboard has failed
            else
                deferred.reject();

        };

        // Mark read attempt as in progress, cleaning up event listener and
        // selection once the paste attempt has completed
        pendingRead = deferred.promise['finally'](function cleanupReadAttempt() {

            // Do not use future changes in focus
            clipboardContent.removeEventListener('focus', performPaste);

            // Unfocus the clipboard DOM event to avoid mobile keyboard opening,
            // restoring whichever element was originally focused
            clipboardContent.blur();
            originalElement.focus();
            popSelection();

            // No read is pending any longer
            pendingRead = null;

        });

        // Wait for the next event queue run before attempting to read
        // clipboard data (in case the copy/cut has not yet completed)
        $window.setTimeout(function deferredClipboardRead() {

            pushSelection();

            // Ensure clipboard element is blurred (and that the "focus" event
            // will fire)
            clipboardContent.blur();
            clipboardContent.addEventListener('focus', performPaste);

            // Clear and select the clipboard DOM element
            clipboardContent.value = '';
            clipboardContent.focus();
            selectAll(clipboardContent);

            // If focus failed to be set, we cannot read the clipboard
            if (document.activeElement !== clipboardContent)
                deferred.reject();

        }, CLIPBOARD_READ_DELAY);

        return pendingRead;

    };

    /**
     * Get the current value of the local clipboard using the Asynchronous
     * Clipboard API's read() function, which allows images to be read. If
     * the local clipboard contains both non-empty text and an image, the text
     * is used unless the user has chosen to prefer images.
     *
     * @return {Promise.<ClipboardData>}
     *     A promise that will resolve with the contents of the local clipboard
     *     if getting the clipboard was successful, and will reject if it
     *     failed.
     */
    const readLocalClipboard = function readLocalClipboard() {

        const deferred = $q.defer();

        /**
         * Reads the local clipboard as text using readText(), resolving or
         * rejecting the current read attempt accordingly.
         */
        const readText = function readText() {
            try {
                navigator.clipboard.readText().then(function textRead(text) {
                    deferred.resolve(new ClipboardData({
                        type : 'text/plain',
                        data : text
                    }));
                }, deferred.reject);
            }
            catch (e) {
                deferred.reject();
            }
        };

        // Share the result of this read across all overlapping requests
        pendingRead = deferred.promise['finally'](function cleanupReadAttempt() {
            pendingRead = null;
        });

        let read;
        try {
            read = navigator.clipboard.read();
        }
        catch (e) {
            read = Promise.reject(e);
        }

        read.then(function clipboardRead(items) {

            const item = items[0];
            const types = item ? item.types : [];

            // Determine whether any non-empty text is present
            const textPresent = types.includes('text/plain')
                    ? item.getType('text/plain').then((blob) => blob.size > 0)
                    : Promise.resolve(false);

            return textPresent.then(function textChecked(hasText) {

                // Prefer PNG over all other image types
                const imageType = types.includes('image/png') ? 'image/png'
                        : types.find((type) => /^image\//.test(type));

                // Use the image only if there is no text or images are
                // preferred
                if (imageType && (!hasText || preferenceService.preferences.preferImageClipboard)) {
                    return item.getType(imageType).then(function imageRead(blob) {
                        return canonicalize(new ClipboardData({
                            type : imageType,
                            data : blob
                        }));
                    }).then(deferred.resolve);
                }

                // Read text as it would be read without read()
                if (hasText)
                    readText();

                // Otherwise the clipboard is effectively empty
                else
                    deferred.resolve(new ClipboardData({
                        type : 'text/plain',
                        data : ''
                    }));

            });

        })['catch'](function clipboardReadFailed(e) {

            // Do not retry (and potentially prompt the user a second time)
            // if permission to read the clipboard has been denied
            if (e && e.name === 'NotAllowedError')
                deferred.reject();

            // Fall back to reading text for all other failures
            else
                readText();

        });

        return pendingRead;

    };

    /**
     * Determines whether the local clipboard should be read using the
     * Asynchronous Clipboard API's read() function (only if both read() and
     * querying the "clipboard-read" permission are supported) or using the
     * legacy text-only mechanisms. The result is stored within readMode.
     *
     * @return {Promise.<String>}
     *     A promise that resolves with the determined read mode. This promise
     *     is always resolved.
     */
    const detectReadMode = function detectReadMode() {

        if (!readModeDetection) {

            const deferred = $q.defer();
            readModeDetection = deferred.promise.then((mode) => readMode = mode);

            try {
                if (navigator.clipboard && navigator.clipboard.read
                        && navigator.permissions && navigator.permissions.query) {
                    navigator.permissions.query({ name : 'clipboard-read' })
                        .then(() => deferred.resolve('read'), () => deferred.resolve('legacy'));
                    return readModeDetection;
                }
            }

            // Browsers that do not recognize the "clipboard-read" permission
            // may throw rather than reject
            catch (ignore) {}

            deferred.resolve('legacy');

        }

        return readModeDetection;

    };

    /**
     * Get the current value of the local clipboard.
     *
     * @return {Promise.<ClipboardData>}
     *     A promise that will resolve with the contents of the local clipboard
     *     if getting the clipboard was successful, and will reject if it
     *     failed.
     */
    const getLocalClipboard = function getLocalClipboard() {

        // If the clipboard is already being read, do not overlap the read
        // attempts; instead share the result across all requests
        if (pendingRead)
            return pendingRead;

        if (readMode === 'read')
            return readLocalClipboard();

        if (readMode === 'legacy')
            return getLegacyLocalClipboard();

        return detectReadMode().then(getLocalClipboard);

    };

    /**
     * Returns the current value of the internal clipboard shared across all
     * active Guacamole connections running within the current browser tab. If
     * access to the local clipboard is available, the internal clipboard is
     * first synchronized with the current local clipboard contents. If access
     * to the local clipboard is unavailable, only the internal clipboard will
     * be used.
     *
     * @return {Promise.<ClipboardData>}
     *     A promise that will resolve with the contents of the internal
     *     clipboard, first retrieving those contents from the local clipboard
     *     if permission to do so has been granted. This promise is always
     *     resolved.
     */
    service.getClipboard = function getClipboard() {
        return getLocalClipboard().then((data) => storedClipboardData(data), () => storedClipboardData());
    };

    /**
     * Sets the content of the internal clipboard shared across all active
     * Guacamole connections running within the current browser tab. If
     * access to the local clipboard is available, the local clipboard is
     * first set to the provided clipboard content. If access to the local
     * clipboard is unavailable, only the internal clipboard will be used. A
     * "guacClipboard" event will be broadcast with the assigned data once the
     * operation has completed.
     *
     * @param {ClipboardData} data
     *     The data to assign to the clipboard.
     *
     * @return {Promise}
     *     A promise that will resolve after the clipboard content has been
     *     set. This promise is always resolved.
     */
    service.setClipboard = function setClipboard(data) {
        return setClipboardInternal(data, false);
    };

    /**
     * Sets the content of the internal clipboard, as described for
     * service.setClipboard(), optionally without first setting the local
     * clipboard.
     *
     * @param {ClipboardData} data
     *     The data to assign to the clipboard.
     *
     * @param {Boolean} skipLocalWrite
     *     Whether the local clipboard should be left untouched, such as when
     *     the given data is known to already be present within the local
     *     clipboard.
     *
     * @return {Promise}
     *     A promise that will resolve after the clipboard content has been
     *     set. This promise is always resolved.
     */
    const setClipboardInternal = function setClipboardInternal(data, skipLocalWrite) {

        const localWrite = skipLocalWrite ? $q.resolve() : setLocalClipboard(data);
        return localWrite['catch'](angular.noop).finally(() => {

            // Any different image previously written is no longer relevant
            if (lastWritten && lastWritten.data !== data) {
                lastWritten = null;
                lastMatchedRead = null;
            }

            // Update internal clipboard and broadcast event notifying of
            // updated contents
            storedClipboardData(data);
            $rootScope.$broadcast('guacClipboard', data);
            $rootScope.$broadcast('clipboardSyncInProgress', false);

        });
    };

    /**
     * Sets the content of the internal clipboard to the given image, which
     * has been pasted from the local clipboard. As the image came from the
     * local clipboard, the local clipboard is not modified. A "guacClipboard"
     * event will be broadcast with the assigned data once the operation has
     * completed.
     *
     * @param {File} file
     *     The pasted image.
     *
     * @return {Promise}
     *     A promise that will resolve after the clipboard content has been
     *     set. This promise is always resolved.
     */
    service.handlePastedImage = function handlePastedImage(file) {

        // Allow any in-progress resynchronization (such as one triggered by
        // the window regaining focus) to store what it read first, so that
        // the same image is recognized rather than sent twice
        const resynced = pendingResync ? pendingResync['catch'](angular.noop) : $q.resolve();

        const paste = pendingPaste = resynced.then(() => canonicalize(new ClipboardData({
            type : file.type,
            data : file
        }))).then((data) => setClipboardInternal(data, true));

        paste['finally'](function pasteHandled() {
            if (pendingPaste === paste)
                pendingPaste = null;
        });

        return paste;

    };

    /**
     * Returns a promise which resolves once the most recently pasted image
     * has been handled, as by service.handlePastedImage().
     *
     * @return {Promise}
     *     A promise that will resolve once the most recently pasted image has
     *     been handled, or a resolved promise if no pasted image is
     *     currently being handled.
     */
    service.getPendingPaste = function getPendingPaste() {
        return pendingPaste || $q.resolve();
    };

    /**
     * Resynchronizes the local and internal clipboards, setting the contents
     * of the internal clipboard to that of the local clipboard (if local
     * clipboard access is granted) and broadcasting a "guacClipboard" event
     * with the current internal clipboard contents for consumption by external
     * components like the "guacClient" directive.
     */
    service.resyncClipboard = function resyncClipboard() {
        $rootScope.$broadcast('clipboardSyncInProgress', true);
        const resync = pendingResync = getLocalClipboard().then(function clipboardRead(data) {

            // Data read from the local clipboard is never written back to the
            // local clipboard, as doing so would discard any other formats
            // present (such as an image copied along with text)
            if (typeof data.data === 'string')
                return setClipboardInternal(data, true);

            // Images are likewise never rewritten (and thus never re-encoded)
            const known = data === storedClipboardData();
            return setClipboardInternal(data, true).then(function imageStored() {

                // Fingerprint any newly-read image so that it can be
                // recognized if later received back from a connection
                if (!known) {
                    return fingerprintImage(data.data).then(function fingerprinted(fp) {
                        if (fp && storedClipboardData() === data) {
                            lastWritten = { fp : fp, data : data };
                            lastMatchedRead = null;
                        }
                    })['catch'](angular.noop);
                }

            });

        }, function clipboardReadFailed() {
            // Clipboard sync state must be cleared on failure so that
            // handleMouseEvents(e) won't be blocked.
            $rootScope.$broadcast('clipboardSyncInProgress', false);
        });

        resync['finally'](function resyncComplete() {
            if (pendingResync === resync)
                pendingResync = null;
        });
    };

    return service;

}]);
