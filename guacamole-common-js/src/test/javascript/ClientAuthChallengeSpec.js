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

/* global Guacamole, expect */

describe('Guacamole.Client auth-challenge and auth-response', function ClientAuthChallengeSpec() {

    /**
     * The mimetype announced by the challenges and responses of these tests.
     *
     * @constant
     * @type {!string}
     */
    const MIMETYPE = 'application/octet-stream';

    /**
     * The number of challenges in the repeated challenge test, more than the
     * server can have streams open at once.
     *
     * @constant
     * @type {!number}
     */
    const REPEATED_CHALLENGES = 1024;

    /**
     * The number of stream indices that the repeated challenge test cycles
     * over, so that each index is reused.
     *
     * @constant
     * @type {!number}
     */
    const CYCLED_INDICES = 3;

    /**
     * The tunnel of the client under test, which records every message the
     * client sends instead of sending it. (Re)created prior to each test via
     * beforeEach().
     *
     * @type {Guacamole.Tunnel}
     */
    var tunnel;

    /**
     * Every message the client under test has sent through the tunnel, each
     * as the array of its elements, except the keep-alive "nop" messages that
     * the client sends on its own schedule.
     *
     * @type {!Array.<Array.<*>>}
     */
    var sent;

    /**
     * The Guacamole.Client under test. (Re)created prior to each test via
     * beforeEach().
     *
     * @type {Guacamole.Client}
     */
    var client;

    /**
     * Hands the client under test an instruction, as if received from the
     * server through the tunnel.
     *
     * @param {!string} opcode
     *     The opcode of the instruction.
     *
     * @param {!Array.<string>} args
     *     The arguments of the instruction.
     */
    var receive = function receive(opcode, args) {
        tunnel.oninstruction(opcode, args);
    };

    // Provide each test with a fresh client on a recording tunnel
    beforeEach(function() {

        sent = [];

        tunnel = new Guacamole.Tunnel();
        tunnel.sendMessage = function sendMessage() {
            var message = Array.prototype.slice.call(arguments);
            if (message[0] !== 'nop')
                sent.push(message);
        };

        client = new Guacamole.Client(tunnel);

    });

    // Stop the keep-alive pings of a connected client
    afterEach(function() {
        client.disconnect();
    });

    it('should pass an auth-challenge to onauthchallenge, then its blobs and end to its stream', function() {

        var calls = 0;
        var blobs = [];
        var ended = false;

        client.onauthchallenge = function(stream, mimetype, challengeId) {

            calls++;
            expect(stream instanceof Guacamole.InputStream).toBe(true);
            expect(stream.index).toBe(7);
            expect(mimetype).toBe(MIMETYPE);
            expect(challengeId).toBe('challenge');

            stream.onblob = function(data) {
                blobs.push(data);
            };

            stream.onend = function() {
                ended = true;
            };

        };

        client.connect();
        receive('auth-challenge', [ '7', MIMETYPE, 'challenge' ]);
        receive('blob', [ '7', 'AAEC' ]);
        receive('blob', [ '7', 'AwQF' ]);
        receive('end', [ '7' ]);

        expect(calls).toBe(1);
        expect(blobs).toEqual([ 'AAEC', 'AwQF' ]);
        expect(ended).toBe(true);
        expect(sent).toEqual([]);

    });

    it('should refuse an auth-challenge as unsupported without an onauthchallenge', function() {

        client.connect();
        receive('auth-challenge', [ '5', MIMETYPE, 'challenge' ]);

        expect(sent).toEqual([ [ 'ack', 5, 'Auth challenges unsupported', 0x0100 ] ]);

    });

    it('should send an auth-response announcing the stream that it returns', function() {

        client.connect();
        var stream = client.sendAuthResponse(MIMETYPE, 'challenge');

        expect(stream instanceof Guacamole.OutputStream).toBe(true);
        expect(sent).toEqual([ [ 'auth-response', stream.index, MIMETYPE, 'challenge' ] ]);

        // The body rides the returned stream
        stream.sendBlob('AAEC');
        stream.sendEnd();
        expect(sent.slice(1)).toEqual([
            [ 'blob', stream.index, 'AAEC' ],
            [ 'end', stream.index ]
        ]);

    });

    it('should send no auth-response and return null when not connected', function() {

        // Before connecting
        expect(client.sendAuthResponse(MIMETYPE, 'challenge')).toBeNull();
        expect(sent).toEqual([]);

        // After disconnecting
        client.connect();
        client.disconnect();
        sent = [];
        expect(client.sendAuthResponse(MIMETYPE, 'challenge')).toBeNull();
        expect(sent).toEqual([]);

    });

    it('should deliver concurrent challenges, and one at an index reused after its end, to their own streams', function() {

        var events = [];
        client.onauthchallenge = function(stream, mimetype, challengeId) {

            stream.onblob = function(data) {
                events.push(challengeId + ' blob ' + data);
            };

            stream.onend = function() {
                events.push(challengeId + ' end');
            };

        };

        client.connect();

        // Two challenges open at once
        receive('auth-challenge', [ '2', MIMETYPE, 'held' ]);
        receive('auth-challenge', [ '4', MIMETYPE, 'first' ]);
        receive('blob', [ '4', 'AAAA' ]);
        receive('blob', [ '2', 'AQEB' ]);
        receive('end', [ '4' ]);

        // A new challenge at the index of the one that ended
        receive('auth-challenge', [ '4', MIMETYPE, 'second' ]);
        receive('blob', [ '4', 'AgIC' ]);
        receive('end', [ '4' ]);

        // The first challenge was open throughout
        receive('blob', [ '2', 'AwMD' ]);
        receive('end', [ '2' ]);

        // A blob after the end of its stream reaches no stream
        receive('blob', [ '4', 'BAQE' ]);

        expect(events).toEqual([
            'first blob AAAA',
            'held blob AQEB',
            'first end',
            'second blob AgIC',
            'second end',
            'held blob AwMD',
            'held end'
        ]);
        expect(sent).toEqual([]);

    });

    it('should give each of many repeated challenges on reused indices its own stream', function() {

        var ended = [];
        client.onauthchallenge = function(stream, mimetype, challengeId) {
            stream.onend = function() {
                ended.push(challengeId);
            };
        };

        client.connect();

        var expected = [];
        for (var i = 0; i < REPEATED_CHALLENGES; i++) {
            var index = String(i % CYCLED_INDICES);
            receive('auth-challenge', [ index, MIMETYPE, 'challenge-' + i ]);
            receive('end', [ index ]);
            expected.push('challenge-' + i);
        }

        expect(ended).toEqual(expected);
        expect(sent).toEqual([]);

    });

});
