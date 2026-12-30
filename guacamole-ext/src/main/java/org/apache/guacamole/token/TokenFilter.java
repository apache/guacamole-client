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

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import javax.annotation.Nonnull;

/**
 * Filtering object which replaces tokens of the form "${TOKEN_NAME}" with
 * their corresponding values. Unknown tokens are not replaced. If TOKEN_NAME
 * is a valid token, the literal value "${TOKEN_NAME}" can be included by using
 * "$${TOKEN_NAME}".
 */
public class TokenFilter {

    /**
     * The values of all known tokens.
     */
    private final Map<String, String> tokenValues;

    /**
     * Creates a new TokenFilter which has no associated tokens. Tokens must
     * later be given using {@link #setToken(java.lang.String, java.lang.String)}
     * or {@link #setTokens(java.util.Map)}.
     */
    public TokenFilter() {
         this(Collections.<String, String>emptyMap());
    }

    /**
     * Creates a new TokenFilter which is initialized with the given token
     * name/value pairs.
     *
     * @param tokenValues
     *     A map containing token names and their corresponding values.
     */
    public TokenFilter(Map<String, String> tokenValues) {
        this.tokenValues = new HashMap<>(tokenValues);
    }

    /**
     * Sets the token having the given name to the given value. Any existing
     * value for that token is replaced.
     *
     * @param name
     *     The name of the token to set.
     *
     * @param value
     *     The value to set the token to.
     */
    public void setToken(String name, String value) {
        tokenValues.put(name, value);
    }

    /**
     * Returns the value of the token with the given name, or null if no such
     * token has been set.
     *
     * @param name
     *     The name of the token to return.
     * 
     * @return
     *     The value of the token with the given name, or null if no such
     *     token exists.
     */
    public String getToken(String name) {
        return tokenValues.get(name);
    }

    /**
     * Removes the value of the token with the given name. If no such token
     * exists, this function has no effect.
     *
     * @param name
     *     The name of the token whose value should be removed.
     */
    public void unsetToken(String name) {
        tokenValues.remove(name);
    }

    /**
     * Returns a map of all tokens, with each key being a token name, and each
     * value being the corresponding token value. Changes to this map will
     * directly affect the tokens associated with this filter.
     *
     * @return
     *     A map of all token names and their corresponding values.
     */
    public Map<String, String> getTokens() {
        return tokenValues;
    }

    /**
     * Replaces all current token values with the contents of the given map,
     * where each map key represents a token name, and each map value
     * represents a token value.
     *
     * @param tokens
     *     A map containing the token names and corresponding values to
     *     assign.
     */
    public void setTokens(Map<String, String> tokens) {
        tokenValues.clear();
        tokenValues.putAll(tokens);
    }

    /**
     * Filters the given string, replacing any tokens with their corresponding
     * values. Handling of undefined tokens depends on the value given for the
     * strict flag.
     *
     * @param input
     *     The string to filter.
     *
     * @param strict
     *     Whether to disallow tokens which lack values from existing in the
     *     string. If true, an exception will be thrown if any tokens in the
     *     string lack corresponding values. If false, tokens which lack values
     *     will be interpreted as literals.
     *
     * @return
     *     The input string, with any tokens replaced with their corresponding
     *     values.
     *
     * @throws GuacamoleTokenUndefinedException
     *     If the strict flag is set to true and at least one token in the
     *     given string has no corresponding value.
     */
    private String filter(String input, boolean strict)
            throws GuacamoleTokenUndefinedException {

        TokenMatcher matcher = new TokenMatcher(input);

        // Avoid creating an entirely new string for inputs without any tokens
        // at all
        if (!matcher.find())
            return input;

        StringBuilder output = new StringBuilder(input.length());

        int textStart = 0;
        do {

            // Any leading text before each token is copied literally
            output.append(input, textStart, matcher.start());
            textStart = matcher.end();

            // Escaped tokens are written literally (without the escaping "$")
            if (matcher.isEscaped()) {
                output.append(input, matcher.start() + 1, matcher.end());
                continue;
            }

            // Pull token value
            String tokenName = matcher.getName();
            String tokenValue = getToken(tokenName);
            final String modifier = matcher.getModifier();

            // Apply token modifier, if any
            if (tokenValue != null) {
                if (modifier != null)
                    output.append(applyModifier(tokenValue, modifier));
                else
                    output.append(tokenValue);
            }

            // OPTIONAL modifier has been applied, so treat as blank
            // value.
            else if (modifier != null && modifier.equals("OPTIONAL"))
                continue;

            // Fail outright for unknown tokens if strict mode is enabled
            else if (strict)
                throw new GuacamoleTokenUndefinedException("Token "
                        + "has no defined value.", tokenName);

            // If strict mode is NOT enabled, simply interpret as
            // a literal
            else
                output.append(input, matcher.start(), matcher.end());

        } while (matcher.find());

        // Text following the last token is copied literally
        output.append(input, textStart, input.length());
        return output.toString();

    }

    /**
     * Locates tokens within a given input string, much as a
     * java.util.regex.Matcher locates matches of a regular expression.
     * <p>
     * Tokens are found by repeatedly invoking {@link #find()} until false is
     * returned. Tokens are always found in left-to-right order, and matched
     * regions of the input never overlap.
     */
    private static class TokenMatcher {

        /**
         * The string being searched for tokens.
         */
        private final String input;

        /**
         * The position of the first character of the most recently found token,
         * including any escaping "$".
         */
        private int start = 0;

        /**
         * The position immediately following the most recently found token, or
         * 0 if no token has yet been found.
         */
        private int end = 0;

        /**
         * Whether the most recently found token is escaped (starts with an
         * additional "$").
         */
        private boolean escaped = false;

        /**
         * The position of the first character of the name of the most
         * recently found token.
         */
        private int nameStart = 0;

        /**
         * The position immediately following the name of the most recently
         * found token.
         */
        private int nameEnd = 0;

        /**
         * Whether the most recently found token has a modifier.
         */
        private boolean hasModifier = false;

        /**
         * The position of the first character of the modifier of the most
         * recently found token. If there is no modifier ({@link #hasModifier}
         * is false), this value has no meaning.
         */
        private int modifierStart = 0;

        /**
         * The position immediately following the modifier of the most recently
         * found token. If there is no modifier ({@link #hasModifier} is false),
         * this value has no meaning.
         */
        private int modifierEnd = 0;

        /**
         * Creates a new TokenMatcher which searches for tokens within the given
         * string.
         *
         * @param input
         *     The string to search for tokens.
         */
        public TokenMatcher(String input) {
            this.input = input;
        }

        /**
         * Returns whether the given character is permitted within a token
         * name.
         *
         * @param c
         *     The character to check.
         *
         * @return
         *     true if the character is permitted within a token name, false
         *     otherwise.
         */
        private static boolean isTokenNameCharacter(@Nonnull Character c) {
            return (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_';
        }

        /**
         * Returns whether the given character is permitted within a token
         * modifier.
         *
         * @param c
         *     The character to check.
         *
         * @return
         *     true if the character is permitted within a token modifier,
         *     false otherwise.
         */
        private static boolean isTokenModifierCharacter(@Nonnull Character c) {
            return isTokenNameCharacter(c); // Currently identical to characters permitted in token names
        }

        /**
         * Returns the position of the first character at or after the given
         * position which is not permitted by the given predicate. If every
         * remaining character is permitted, the length of the string is
         * returned.
         *
         * @param input
         *     The string to scan.
         *
         * @param start
         *     The position at which scanning should begin.
         *
         * @param permitted
         *     A predicate which accepts a single character and returns
         *     whether that character is permitted.
         *
         * @return
         *     The position of the first character at or after the given
         *     position which is not permitted by the given predicate, or the
         *     length of the string if there is no such character.
         */
        private static int scan(String input, int start,
                Predicate<Character> permitted) {

            int end = start;
            while (end < input.length() && permitted.test(input.charAt(end)))
                end++;

            return end;

        }

        /**
         * Searches for the next token in the input string.
         * <p>
         * If this is the first time {@link #find()} has been called for this
         * TokenMatcher, the search starts from the beginning of the input
         * string. Otherwise, the search starts from the end of the token found
         * by the previous call to {@link #find()}.
         *
         * @return
         *     true if a token was found, false otherwise.
         */
        public boolean find() {

            // Each token begins with "${"
            int candidateStart = input.indexOf("${", end);
            while (candidateStart != -1) {

                // The "${" is followed by the token name
                final int candidateNameEnd = scan(input, candidateStart + 2,
                        TokenMatcher::isTokenNameCharacter);

                // The token name may be followed by ":" and a modifier
                final boolean candidateHasModifier =
                        candidateNameEnd < input.length()
                            && input.charAt(candidateNameEnd) == ':';

                final int candidateEnd;
                if (candidateHasModifier) {
                    candidateEnd = scan(input, candidateNameEnd + 1,
                            TokenMatcher::isTokenModifierCharacter);
                }
                else {
                    candidateEnd = candidateNameEnd;
                }

                // Each token ends with "}"
                if (candidateEnd < input.length()
                        && input.charAt(candidateEnd) == '}') {

                    this.escaped = (candidateStart > 0
                            && input.charAt(candidateStart - 1) == '$');

                    this.start = this.escaped ? candidateStart - 1 : candidateStart;
                    this.end = candidateEnd + 1;

                    this.nameStart = candidateStart + 2;
                    this.nameEnd = candidateNameEnd;

                    this.hasModifier = candidateHasModifier;
                    this.modifierStart = candidateNameEnd + 1;
                    this.modifierEnd = candidateEnd;

                    return true;

                }

                // Not a token - continue searching from the next "${"
                candidateStart = input.indexOf("${", candidateStart + 1);

            }

            return false;

        }

        /**
         * Returns the position of the first character of the token most
         * recently found by {@link #find()}, including any escaping "$". If no
         * token has been found, the behavior of this function is not defined.
         *
         * @return
         *     The position of the first character of the most recently found
         *     token.
         */
        public int start() {
            return start;
        }

        /**
         * Returns the position immediately following the token most recently
         * found by {@link #find()}. If no token has been found, the behavior of
         * this function is not defined.
         *
         * @return
         *     The position immediately following the most recently found token.
         */
        public int end() {
            return end;
        }

        /**
         * Returns whether the most recently found token is escaped (starts with
         * an additional "$").
         *
         * @return
         *     true if the most recently found token is escaped, false
         *     otherwise.
         */
        public boolean isEscaped() {
            return escaped;
        }

        /**
         * Returns the name of the token most recently found by {@link #find()}.
         * If no token has been found, the behavior of this function is not
         * defined.
         *
         * @return
         *     The name of the most recently found token.
         */
        public String getName() {
            return input.substring(nameStart, nameEnd);
        }

        /**
         * Returns the modifier of the token most recently found by {@link
         * #find()}. If no token has been found, the behavior of this function
         * is not defined.
         *
         * @return
         *     The modifier of the most recently found token, or null if that
         *     token has no modifier.
         */
        public String getModifier() {

            if (!hasModifier)
                return null;

            return input.substring(modifierStart, modifierEnd);

        }

    }

    /**
     * Applies the given modifier to the given token value, returning the
     * result. If a modifier is unrecognized, the value is returned untouched.
     * <p>
     * The standard modifiers recognized are "UPPER" (convert to uppercase) and
     * "LOWER" (convert to lowercase). Implementations may define additional
     * modifiers.
     *
     * @param value
     *     The value of the token to which the modifier applies.
     *
     * @param modifier
     *     The modifier of the token.
     *
     * @return
     *     The modified value, or the original value if the modifier is not
     *     recognized.
     */
    protected String applyModifier(String value, String modifier) {

        switch (modifier) {

            // Switch token to upper-case
            case "UPPER":
                return value.toUpperCase();

            // Switch token to lower-case
            case "LOWER":
                return value.toLowerCase();

            // Any other modifier leaves the value untouched
            default:
                return value;

        }

    }

    /**
     * Filters the given string, replacing any tokens with their corresponding
     * values. Any tokens present in the given string which lack values will
     * be interpreted as literals.
     *
     * @param input
     *     The string to filter.
     *
     * @return
     *     The input string, with any tokens replaced with their corresponding
     *     values.
     */
    public String filter(String input) {

        // Filter with strict mode disabled (should always succeed)
        try {
            return filter(input, false);
        }

        // GuacamoleTokenUndefinedException cannot be thrown when strict mode
        // is disabled
        catch (GuacamoleTokenUndefinedException e) {
            throw new IllegalStateException("filter() threw "
                    + "GuacamoleTokenUndefinedException despite strict mode "
                    + "being disabled.");
        }

    }

    /**
     * Filters the given string, replacing any tokens with their corresponding
     * values. If any token in the given string has no defined value within
     * this TokenFilter, a GuacamoleTokenUndefinedException will be thrown.
     *
     * @param input
     *     The string to filter.
     *
     * @return
     *     The input string, with any tokens replaced with their corresponding
     *     values.
     *
     * @throws GuacamoleTokenUndefinedException
     *     If at least one token in the given string has no corresponding
     *     value.
     */
    public String filterStrict(String input)
            throws GuacamoleTokenUndefinedException {
        return filter(input, true);
    }

    /**
     * Given an arbitrary map containing String values, replace each non-null
     * value with the corresponding filtered value. Any tokens present in the
     * values of the given map which lack defined values within this
     * TokenFilter will be interpreted as literals.
     *
     * @param map
     *     The map whose values should be filtered.
     */
    public void filterValues(Map<?, String> map) {

        // For each map entry
        for (Map.Entry<?, String> entry : map.entrySet()) {

            // If value is non-null, filter value through this TokenFilter
            String value = entry.getValue();
            if (value != null)
                entry.setValue(filter(value));

        }

    }

    /**
     * Given an arbitrary map containing String values, replace each non-null
     * value with the corresponding filtered value. If any token in any string
     * has no defined value within this TokenFilter, a
     * GuacamoleTokenUndefinedException will be thrown.
     *
     * @param map
     *     The map whose values should be filtered.
     *
     * @throws GuacamoleTokenUndefinedException
     *     If at least one token in at least one string has no corresponding
     *     value.
     */
    public void filterValuesStrict(Map<?, String> map)
            throws GuacamoleTokenUndefinedException {

        // For each map entry
        for (Map.Entry<?, String> entry : map.entrySet()) {

            // If value is non-null, filter value through this TokenFilter
            String value = entry.getValue();
            if (value != null)
                entry.setValue(filterStrict(value));
            
        }
        
    }

}
