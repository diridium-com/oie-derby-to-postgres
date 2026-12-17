// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Characters Derby stores in text and PostgreSQL can't: U+0000, which PostgreSQL refuses, and
 * half of a surrogate pair without its other half, which the driver stores as '?' without saying
 * so (both measured with PostgreSQL 18 and driver 42.7.12). The engine on PostgreSQL meets the same
 * limits when it writes such a value.
 *
 * The first one found stops the conversion, unless the user agrees, when asked or beforehand with
 * --replace-unstorable-characters, to replace them with U+FFFD, the Unicode replacement character.
 * One character becomes one character, so a value still fits its column.
 */
final class UnstorableCharacters {

    static final char REPLACEMENT = '\uFFFD';

    private final Predicate<String> ask;
    private boolean replace;
    private long characters;
    private final Map<String, Long> valuesPerTable = new TreeMap<>();

    /**
     * @param replace whether to replace without asking
     * @param ask asks a yes or no question and returns the answer; no one to ask is a no
     */
    UnstorableCharacters(boolean replace, Predicate<String> ask) {
        this.replace = replace;
        this.ask = ask;
    }

    /**
     * The value with every character PostgreSQL can't store replaced, or the value itself when it
     * has none.
     *
     * @param row describes the row the value is in, for the question
     */
    String clean(String value, String table, String column, Supplier<String> row) throws ConversionException {
        if (value == null) {
            return null;
        }
        int first = firstUnstorable(value);
        if (first < 0) {
            return value;
        }
        if (!replace) {
            String where = "Column " + column + " of table " + table + " (" + row.get() + ") has " + describe(value, first)
                    + ", which PostgreSQL can't store.";
            if (!ask.test(where + System.lineSeparator() + "Replace such characters with U+FFFD, the Unicode replacement "
                    + "character, in this and every later value? [y/N] ")) {
                throw new ConversionException(where + " To replace such characters with U+FFFD, answer y when the tool asks, "
                        + "or add " + Options.REPLACE_UNSTORABLE_CHARACTERS + ".");
            }
            replace = true;
        }
        StringBuilder cleaned = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (isPair(value, i)) {
                cleaned.append(c).append(value.charAt(++i));
            } else if (c == 0 || Character.isSurrogate(c)) {
                cleaned.append(REPLACEMENT);
                characters++;
            } else {
                cleaned.append(c);
            }
        }
        valuesPerTable.merge(table, 1L, Long::sum);
        return cleaned.toString();
    }

    /**
     * The index of the first character PostgreSQL can't store, or -1.
     */
    static int firstUnstorable(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (isPair(value, i)) {
                i++;
            } else if (c == 0 || Character.isSurrogate(c)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isPair(String value, int i) {
        return Character.isHighSurrogate(value.charAt(i)) && i + 1 < value.length()
                && Character.isLowSurrogate(value.charAt(i + 1));
    }

    private static String describe(String value, int index) {
        char c = value.charAt(index);
        String character = c == 0 ? "the character U+0000"
                : String.format("the character U+%04X, half of a surrogate pair without its other half,", (int) c);
        // Counted in code points: a surrogate pair is one character.
        return character + " at character " + (value.codePointCount(0, index) + 1);
    }

    /**
     * The characters replaced so far, or 0.
     */
    long characters() {
        return characters;
    }

    /**
     * How many values had characters replaced, by table.
     */
    Map<String, Long> valuesPerTable() {
        return valuesPerTable;
    }
}
