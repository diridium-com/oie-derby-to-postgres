// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Text PostgreSQL can't store: U+0000, and half of a surrogate pair alone. The first one stops the
 * conversion and leaves nothing in PostgreSQL, unless the user agrees, when asked or with
 * --replace-unstorable-characters, to replace them with U+FFFD.
 */
class UnstorableConversionTest extends ConversionTestBase {

    private static final String NUL = "MSH|a\u0000b";
    private static final String LONE = "lone[\uD800] pair[\uD83D\uDE00]";
    private static final String LARGE = "0123456789".repeat(200_000) + "\u0000" + "0123456789".repeat(200_000);

    @Test
    void stopsAtTheFirstOneWhenNoOneCanBeAsked() throws Exception {
        messages();
        String message = assertRefused("Column content of table d_mc1 (MESSAGE_ID 1, METADATA_ID 0, CONTENT_TYPE 1) has the "
                + "character U+0000 at character 6, which PostgreSQL can't store.");
        assertContains(message, "answer y when the tool asks, or add --replace-unstorable-characters");
        assertContains(message, Conversion.CLEANED_UP);
        assertNothingWritten();
    }

    @Test
    void stopsWhenTheAnswerIsNo() throws Exception {
        messages();
        assertRefused("which PostgreSQL can't store", "n\n");
        assertNothingWritten();
    }

    @Test
    void replacesThemWhenTheAnswerIsYes() throws Exception {
        messages();
        String output = convert("y\n");
        assertContains(output, "Replace such characters with U+FFFD, the Unicode replacement character, in this and every "
                + "later value? [y/N] ");
        assertContains(output, "Replaced 3 characters PostgreSQL can't store with U+FFFD, in 3 values:");
        assertContains(output, String.format("  %-40s %,15d values", "d_mc1", 3));
        assertReplaced();
    }

    @Test
    void replacesThemWithoutAskingWhenTheOptionSaysSo() throws Exception {
        messages();
        // No answers: with the option the tool doesn't ask.
        String output = convert(null, Options.REPLACE_UNSTORABLE_CHARACTERS);
        assertContains(output, "Replaced 3 characters");
        assertReplaced();
    }

    /**
     * A table without a primary key is described by the row's place in it, and VARCHAR columns
     * are checked like CLOBs.
     */
    @Test
    void describesARowWithoutAPrimaryKeyByItsPlace() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_notes (note VARCHAR(20))");
            derby.execute("INSERT INTO plugin_notes (note) VALUES ('fine')");
            derby.execute("INSERT INTO plugin_notes (note) VALUES (?)", "bad\u0000");
        }
        assertRefused("Column note of table plugin_notes (row 2) has the character U+0000 at character 4");
        assertNothingWritten();
    }

    /**
     * A plugin's primary key could hold anything, such as a patient identifier, so its rows are
     * described by their place even when the table has a key.
     */
    @Test
    void describesAPluginRowByItsPlaceEvenWithAPrimaryKey() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_patients (mrn VARCHAR(20) NOT NULL PRIMARY KEY, note VARCHAR(20))");
            derby.execute("INSERT INTO plugin_patients (mrn, note) VALUES ('MRN-1001', 'fine')");
            derby.execute("INSERT INTO plugin_patients (mrn, note) VALUES (?, ?)", "MRN-1002", "bad" + (char) 0);
        }
        String message = assertRefused("Column note of table plugin_patients (row 2) has the character U+0000 at character 4");
        assertLacks(message, "MRN-1002");
        assertNothingWritten();
    }

    /**
     * PERSON_PASSWORD, one of the engine's tables, has no primary key.
     */
    @Test
    void describesARowOfAnEngineTableWithoutAPrimaryKeyByItsPlace() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("INSERT INTO PERSON_PASSWORD (PERSON_ID, PASSWORD) VALUES (1, ?)", "digest" + (char) 0);
        }
        assertRefused("Column password of table person_password (row 1) has the character U+0000 at character 7");
        assertNothingWritten();
    }

    private void messages() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
            for (long id = 1; id <= 3; id++) {
                derby.execute("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) VALUES (?, 'server-1', true)", id);
                derby.execute("INSERT INTO D_MM1 (ID, MESSAGE_ID, SERVER_ID, STATUS, CHAIN_ID, ORDER_ID) "
                        + "VALUES (0, ?, 'server-1', 'T', 0, 0)", id);
                derby.execute("INSERT INTO D_MC1 (METADATA_ID, MESSAGE_ID, CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) "
                        + "VALUES (0, ?, 1, ?, false, 'HL7V2')", id, id == 1 ? NUL : id == 2 ? LONE : LARGE);
            }
        }
    }

    private void assertReplaced() throws Exception {
        try (Connection pg = postgres.connect()) {
            assertEquals("MSH|a\uFFFDb", string(pg, "SELECT content FROM d_mc1 WHERE message_id = 1"));
            assertEquals("lone[\uFFFD] pair[\uD83D\uDE00]", string(pg, "SELECT content FROM d_mc1 WHERE message_id = 2"));
            assertEquals(LARGE.replace('\u0000', '\uFFFD'), string(pg, "SELECT content FROM d_mc1 WHERE message_id = 3"));
        }
    }
}
