// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * What the tool prints while it converts, and how it asks a question and reads the answer.
 */
class ConversionOutputTest extends ConversionTestBase {

    private static final String QUESTION = "Leave out the events without an outcome? [y/N] ";

    @Test
    void saysWhatItIsDoing() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            EngineData.populate(derby);
        }
        String output = convert();
        String newline = System.lineSeparator();
        assertContains(output, "Opening the Derby database at " + derbyPath + ". If the engine was not stopped cleanly");
        // No Derby sequences in this database, so the summary ends with the tables.
        assertMatches(output, "Derby database: OIE 4\\.7\\.0, schema APP, \\d+ tables\\.");
        assertMatches(output, "Adding indexes and foreign keys to \\d+ tables made from Derby's catalog\\.");
        assertContains(output, "Setting the sequences, then checking every table against Derby.");
        assertMatches(output, "(?m)^  person +\\d+ rows$");
        assertContains(output, newline + newline + "The PostgreSQL database is ready." + newline);
        assertContains(output, "Next, as the README says: in conf/mirth.properties set database to postgres");
        assertLacks(output, "Replaced");
    }

    @Test
    void mentionsNoIndexesWhenNoTableComesFromDerbysCatalog() throws Exception {
        DerbyFixture.create(derbyPath).close();
        assertLacks(convert(), "Adding indexes");
    }

    @Test
    void countsASingleReplacementInTheSingular() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_notes (note VARCHAR(20))");
            derby.execute("INSERT INTO plugin_notes (note) VALUES (?)", "bad" + (char) 0);
        }
        assertContains(convert(null, Options.REPLACE_UNSTORABLE_CHARACTERS),
                "Replaced 1 character PostgreSQL can't store with U+FFFD, in 1 value:");
    }

    /**
     * A name of 80 characters is shown whole; EventsWithoutOutcomeTest has a longer one cut at 80.
     */
    @Test
    void showsAnEventNameOf80CharactersWhole() throws Exception {
        String name = "n".repeat(80);
        eventWithoutOutcome(name);
        String output = convert(null, Options.DISCARD_EVENTS_WITHOUT_OUTCOME);
        assertContains(output, ", " + name + System.lineSeparator());
        assertLacks(output, name + "...");
    }

    /**
     * The question is on the screen before the tool waits for the answer, even where the output is
     * buffered, as System.out is.
     */
    @Test
    void showsTheQuestionBeforeWaitingForTheAnswer() throws Exception {
        eventWithoutOutcome("no outcome");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        BufferedReader answers = new BufferedReader(new StringReader("")) {
            @Override
            public String readLine() {
                return bytes.toString(StandardCharsets.UTF_8).endsWith(QUESTION) ? "y" : "n";
            }
        };
        PrintStream out = new PrintStream(new BufferedOutputStream(bytes), false, StandardCharsets.UTF_8);
        new Conversion(options(), out, answers).run();
        out.flush();
        assertContains(bytes.toString(StandardCharsets.UTF_8), "Leaving out 1 event without an outcome.");
    }

    @Test
    void takesYesAsAnAnswer() throws Exception {
        eventWithoutOutcome("no outcome");
        assertContains(convert(" Yes \n"), "Leaving out 1 event without an outcome.");
    }

    @Test
    void takesAnAnswerItCannotReadAsNo() throws Exception {
        eventWithoutOutcome("no outcome");
        BufferedReader answers = new BufferedReader(new StringReader("")) {
            @Override
            public String readLine() throws IOException {
                throw new IOException("the terminal went away");
            }
        };
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ConversionException e = assertThrows(ConversionException.class,
                () -> new Conversion(options(), new PrintStream(bytes, true, StandardCharsets.UTF_8), answers).run());
        assertContains(e.getMessage(), "Stopped because of 1 event without an outcome.");
        // The tool ends the question's line before it says so.
        assertContains(bytes.toString(StandardCharsets.UTF_8), QUESTION + System.lineSeparator() + "Could not read the answer "
                + "(the terminal went away), so it counts as no.");
        assertNothingWritten();
    }

    private void eventWithoutOutcome(String name) throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) VALUES (?, ?, 'INFORMATION', NULL, 1)",
                    Timestamp.valueOf("2026-01-02 00:00:00"), name);
        }
    }

    private static void assertMatches(String output, String regex) {
        assertTrue(Pattern.compile(regex).matcher(output).find(), () -> "expected a match for\n  " + regex + "\nin\n  " + output);
    }
}
