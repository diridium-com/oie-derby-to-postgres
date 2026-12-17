// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class UnstorableCharactersTest {

    @Test
    void findsNulAndHalvesOfPairsAlone() {
        assertEquals(-1, UnstorableCharacters.firstUnstorable(""));
        assertEquals(-1, UnstorableCharacters.firstUnstorable("plain \u0001\u001C text"));
        assertEquals(-1, UnstorableCharacters.firstUnstorable("pair \uD83D\uDE00 end"));
        assertEquals(1, UnstorableCharacters.firstUnstorable("a\u0000b"));
        assertEquals(1, UnstorableCharacters.firstUnstorable("a\uD800b"));
        assertEquals(1, UnstorableCharacters.firstUnstorable("a\uDC00b"));
        assertEquals(0, UnstorableCharacters.firstUnstorable("\uDE00\uD83D"), "a pair the wrong way round");
        assertEquals(3, UnstorableCharacters.firstUnstorable("\uD83D\uDE00x\uD83D"), "a high half at the end");
    }

    @Test
    void returnsAValueWithNoneUnchangedWithoutAsking() throws Exception {
        UnstorableCharacters unstorable = new UnstorableCharacters(false, question -> {
            throw new AssertionError("asked: " + question);
        });
        String value = "nothing to replace \uD83D\uDE00";
        assertSame(value, unstorable.clean(value, "t", "c", () -> "row 1"));
        assertEquals(null, unstorable.clean(null, "t", "c", () -> "row 1"));
        assertEquals(0, unstorable.characters());
    }

    @Test
    void asksOnceThenReplacesEveryOneAndCountsThem() throws Exception {
        List<String> questions = new ArrayList<>();
        UnstorableCharacters unstorable = new UnstorableCharacters(false, question -> {
            questions.add(question);
            return true;
        });
        assertEquals("a\uFFFDb\uFFFD\uD83D\uDE00", unstorable.clean("a\u0000b\uDC00\uD83D\uDE00", "d_mc1", "content",
                () -> "MESSAGE_ID 7"));
        assertEquals("\uFFFD", unstorable.clean("\uD800", "plugin_notes", "note", () -> "row 2"));
        assertEquals(1, questions.size());
        assertTrue(questions.get(0).startsWith("Column content of table d_mc1 (MESSAGE_ID 7) has the character U+0000 at "
                + "character 2, which PostgreSQL can't store."), questions.get(0));
        assertEquals(3, unstorable.characters());
        assertEquals(Map.of("d_mc1", 1L, "plugin_notes", 1L), unstorable.valuesPerTable());
    }

    @Test
    void namesTheHalfOfAPairItFound() {
        UnstorableCharacters unstorable = new UnstorableCharacters(false, question -> false);
        ConversionException e = assertThrows(ConversionException.class,
                () -> unstorable.clean("ab\uD800", "t", "c", () -> "row 9"));
        assertEquals("Column c of table t (row 9) has the character U+D800, half of a surrogate pair without its other half, "
                + "at character 3, which PostgreSQL can't store. To replace such characters with U+FFFD, answer y when the "
                + "tool asks, or add --replace-unstorable-characters.", e.getMessage());
    }

    /**
     * A pair is one character to a person reading the message.
     */
    @Test
    void countsAPairAsOneCharacter() {
        UnstorableCharacters unstorable = new UnstorableCharacters(false, question -> false);
        String emoji = new String(Character.toChars(0x1F600));
        ConversionException e = assertThrows(ConversionException.class,
                () -> unstorable.clean(emoji + "a" + (char) 0, "t", "c", () -> "row 1"));
        assertTrue(e.getMessage().contains("the character U+0000 at character 3,"), e.getMessage());
    }

    @Test
    void replacesWithoutAskingWhenToldBeforehand() throws Exception {
        UnstorableCharacters unstorable = new UnstorableCharacters(true, question -> {
            throw new AssertionError("asked: " + question);
        });
        assertEquals("\uFFFD\uFFFD", unstorable.clean("\u0000\u0000", "t", "c", () -> "row 1"));
        assertEquals(2, unstorable.characters());
    }
}
