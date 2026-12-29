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

package org.apache.guacamole.token;

import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Test which verifies the filtering functionality of TokenFilter.
 */
public class TokenFilterTest {

    /**
     * Verifies that token replacement via filter() functions as specified.
     */
    @Test
    public void testFilter() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("TOKEN_A", "value-of-a");
        tokenFilter.setToken("TOKEN_B", "value-of-b");
        tokenFilter.setToken("TOKEN_C", "Value-of-C");

        // Test basic substitution and escaping
        assertEquals(
            "$${NOPE}hellovalue-of-aworldvalue-of-b${NOT_A_TOKEN}",
            tokenFilter.filter("$$${NOPE}hello${TOKEN_A}world${TOKEN_B}$${NOT_A_TOKEN}")
        );
        
        // Unknown tokens must be interpreted as literals
        assertEquals(
            "${NOPE}hellovalue-of-aworld${TOKEN_D}",
            tokenFilter.filter("${NOPE}hello${TOKEN_A}world${TOKEN_D}")
        );
        
        assertEquals(
            "Value-of-C",
            tokenFilter.filter("${TOKEN_C}")
        );
        
        assertEquals(
            "value-of-c",
            tokenFilter.filter("${TOKEN_C:LOWER}")
        );
        
        assertEquals(
            "VALUE-OF-C",
            tokenFilter.filter("${TOKEN_C:UPPER}")
        );
        
    }
    
    /**
     * Verifies that token replacement via filterValues() functions as
     * specified.
     */
    @Test
    public void testFilterValues() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("TOKEN_A", "value-of-a");
        tokenFilter.setToken("TOKEN_B", "value-of-b");

        // Create test map
        Map<Integer, String> map = new HashMap<>();
        map.put(1, "$$${NOPE}hello${TOKEN_A}world${TOKEN_B}$${NOT_A_TOKEN}");
        map.put(2, "${NOPE}hello${TOKEN_A}world${TOKEN_C}");
        map.put(3, null);

        // Filter map values
        tokenFilter.filterValues(map);

        // Filter should not affect size of map
        assertEquals(3, map.size());

        // Filtered value 1
        assertEquals(
            "$${NOPE}hellovalue-of-aworldvalue-of-b${NOT_A_TOKEN}",
            map.get(1)
        );
        
        // Filtered value 2
        assertEquals(
            "${NOPE}hellovalue-of-aworld${TOKEN_C}",
            map.get(2)
        );

        // Null values are not filtered
        assertNull(map.get(3));
        
    }

    /**
     * Verifies that text and line breaks between tokens on separate lines
     * are preserved, and that tokens on every line are replaced.
     */
    @Test
    public void testFilterMultiLineValues() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("A", "one");
        tokenFilter.setToken("B", "two");
        tokenFilter.setToken("C", "three");

        // Each line, with or without a token, must be preserved in full
        assertEquals(
            "x=one\ny=two\nz=three",
            tokenFilter.filter("x=${A}\ny=${B}\nz=${C}")
        );

        assertEquals(
            "x=1\ny=two\nz=3",
            tokenFilter.filter("x=1\ny=${B}\nz=3")
        );

    }

    /**
     * Verifies that tokens are substituted consistently regardless of their
     * position within the string, including immediately after line breaks
     * and immediately after other tokens, and that no text is lost between
     * or around tokens.
     */
    @Test
    public void testFilterTokenPositions() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("A", "x");
        tokenFilter.setToken("B", "y");

        // Adjacent tokens must both be replaced
        assertEquals(
            "xy",
            tokenFilter.filter("${A}${B}")
        );

        // Tokens after line breaks must be replaced, and the text surrounding
        // them (including the line breaks themselves) must be preserved
        assertEquals(
            "abc\nxy\nqy${",
            tokenFilter.filter("abc\n${A}${B}\nq${B}${")
        );

        assertEquals(
            "abc\nx",
            tokenFilter.filter("abc\n${A}")
        );

        assertEquals(
            "\nx\ny\n",
            tokenFilter.filter("\n${A}\n${B}\n")
        );

        // A token immediately following any character that ends a line must
        // be replaced, and that character must be preserved
        char[] lineTerminators = {'\n', '\r', '\u0085', '\u2028', '\u2029'};
        for (char lineTerminator : lineTerminators) {
            assertEquals(
                "abc" + lineTerminator + "x" + lineTerminator + "q",
                tokenFilter.filter("abc" + lineTerminator + "${A}" + lineTerminator + "q")
            );
        }

        // A "$" which does not begin or escape a valid token remains literal
        assertEquals(
            "$ $$ ${ ${A",
            tokenFilter.filter("$ $$ ${ ${A")
        );

    }

    /**
     * Verifies that a token preceded immediately by a "$" is written
     * literally, without that "$", and that a "$" which is not immediately
     * preceding a token has no effect on it.
     */
    @Test
    public void testFilterEscapedTokens() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("A", "x");

        // An escaped token is written literally, without the escaping "$"
        assertEquals(
            "${A}",
            tokenFilter.filter("$${A}")
        );

        assertEquals(
            "x${A}y",
            tokenFilter.filter("x$${A}y")
        );

        // An escaped token which has no value is still written literally
        assertEquals(
            "${NOPE}",
            tokenFilter.filter("$${NOPE}")
        );

        // Escaping works across lines
        assertEquals(
            "x\n${A}",
            tokenFilter.filter("x\n$${A}")
        );

        // A "$" which is not immediately preceding a token does not escape
        // it, even if a line break lies between them
        assertEquals(
            "$\nx",
            tokenFilter.filter("$\n${A}")
        );

    }

    /**
     * Verifies that the modifier of a token is applied when recognized, that
     * any other modifier, including an empty one, leaves the token value
     * unchanged, and that text containing a character not permitted within a
     * modifier does not form a token.
     */
    @Test
    public void testFilterModifiers() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("A", "Value-of-A");
        tokenFilter.setToken("B", "value-of-b");

        // Recognized modifiers
        assertEquals(
            "VALUE-OF-A",
            tokenFilter.filter("${A:UPPER}")
        );

        assertEquals(
            "value-of-a",
            tokenFilter.filter("${A:LOWER}")
        );

        // Any other modifier leaves the value unchanged, including a modifier
        // which differs from a recognized modifier only in case
        assertEquals(
            "Value-of-A",
            tokenFilter.filter("${A:BOGUS}")
        );

        assertEquals(
            "Value-of-A",
            tokenFilter.filter("${A:upper}")
        );

        // Modifiers may contain letters, digits, and underscores
        assertEquals(
            "Value-of-A",
            tokenFilter.filter("${A:Bogus_123}")
        );

        // An empty modifier leaves the value unchanged
        assertEquals(
            "Value-of-A",
            tokenFilter.filter("${A:}")
        );

        // Each token is terminated by its own "}", so adjacent tokens with
        // modifiers are each substituted
        assertEquals(
            "value-of-aVALUE-OF-B",
            tokenFilter.filter("${A:LOWER}${B:UPPER}")
        );

        assertEquals(
            "value-of-atextVALUE-OF-B",
            tokenFilter.filter("${A:LOWER}text${B:UPPER}")
        );

        // A token ends at the "}" following its modifier; any further "}" is
        // literal text
        assertEquals(
            "VALUE-OF-A}",
            tokenFilter.filter("${A:UPPER}}")
        );

        // A modifier may contain only letters, digits, and underscores. Text
        // containing any other character where the modifier would be does not
        // form a token, and is written literally.
        char[] invalidCharacters = {
            ' ', '-', '.', ':', '$', '{', '\n', '\r', '\u00e9'
        };
        for (char invalidCharacter : invalidCharacters) {
            String value = "${A:UP" + invalidCharacter + "PER}";
            assertEquals(
                value,
                tokenFilter.filter(value)
            );
        }

        // Text which does not form a token does not affect any tokens which
        // follow it, whether on the same line or a later line
        assertEquals(
            "${A:UPPER VALUE-OF-B",
            tokenFilter.filter("${A:UPPER ${B:UPPER}")
        );

        assertEquals(
            "${A:UPPER\nVALUE-OF-A",
            tokenFilter.filter("${A:UPPER\n${A:UPPER}")
        );

        // Modifiers apply to tokens wherever they appear
        assertEquals(
            "x\nVALUE-OF-A",
            tokenFilter.filter("x\n${A:UPPER}")
        );

    }

    /**
     * Verifies that character sequences which begin like a token but never
     * complete one are written literally.
     */
    @Test
    public void testFilterUnterminatedTokens() {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("A", "x");

        assertEquals(
            "${A",
            tokenFilter.filter("${A")
        );

        assertEquals(
            "${A:",
            tokenFilter.filter("${A:")
        );

        assertEquals(
            "${A:UPPER",
            tokenFilter.filter("${A:UPPER")
        );

        assertEquals(
            "${A:x",
            tokenFilter.filter("${A:x")
        );

        assertEquals(
            "$${A",
            tokenFilter.filter("$${A")
        );

        assertEquals(
            "${",
            tokenFilter.filter("${")
        );

        assertEquals(
            "$",
            tokenFilter.filter("$")
        );

        assertEquals(
            "abc${A",
            tokenFilter.filter("abc${A")
        );

    }

    /**
     * Verifies that tokens which lack values raise an exception when strict
     * mode is enabled, wherever they appear within the string, and that
     * escaped tokens and text which does not form a token are unaffected by
     * strict mode.
     */
    @Test
    public void testFilterStrict() throws GuacamoleTokenUndefinedException {

        // Create token filter
        TokenFilter tokenFilter = new TokenFilter();
        tokenFilter.setToken("A", "x");

        // Tokens with values are replaced
        assertEquals(
            "x",
            tokenFilter.filterStrict("${A}")
        );

        // An undefined token raises an exception
        try {
            tokenFilter.filterStrict("${NOPE}");
            fail("Undefined token did not raise "
                    + "GuacamoleTokenUndefinedException.");
        }
        catch (GuacamoleTokenUndefinedException e) {
            // Expected
        }

        // The same holds for tokens immediately after a line break or after
        // another token
        try {
            tokenFilter.filterStrict("${A}\n${NOPE}");
            fail("Undefined token did not raise "
                    + "GuacamoleTokenUndefinedException.");
        }
        catch (GuacamoleTokenUndefinedException e) {
            // Expected
        }

        try {
            tokenFilter.filterStrict("${A}${NOPE}");
            fail("Undefined token did not raise "
                    + "GuacamoleTokenUndefinedException.");
        }
        catch (GuacamoleTokenUndefinedException e) {
            // Expected
        }

        // An escaped token with no value is written literally, and does not
        // raise an exception
        assertEquals(
            "${NOPE}",
            tokenFilter.filterStrict("$${NOPE}")
        );

        // Text which does not form a token is written literally, and does not
        // raise an exception, even if it resembles a token which has no value
        assertEquals(
            "${NOPE:NOT A MODIFIER}",
            tokenFilter.filterStrict("${NOPE:NOT A MODIFIER}")
        );

    }

}
