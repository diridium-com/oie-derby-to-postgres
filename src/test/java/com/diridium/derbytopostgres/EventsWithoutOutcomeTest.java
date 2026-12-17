// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.Timestamp;

import org.junit.jupiter.api.Test;

/**
 * Events without an outcome, which Derby's EVENT table allows and the engine's PostgreSQL table
 * refuses: the tool stops for them unless the user agrees to leave them out, when asked or with
 * --discard-events-without-outcome.
 */
class EventsWithoutOutcomeTest extends ConversionTestBase {

    @Test
    void stopsForEventsWithoutAnOutcomeWhenNoOneCanBeAsked() throws Exception {
        eventsWithoutOutcome(1);
        String message = assertRefused("Stopped because of 1 event without an outcome.");
        assertContains(message, "--discard-events-without-outcome");
        assertNothingWritten();
    }

    @Test
    void stopsForEventsWithoutAnOutcomeWhenTheAnswerIsNo() throws Exception {
        eventsWithoutOutcome(2);
        assertRefused("Stopped because of 2 events", "n\n");
        assertNothingWritten();
    }

    @Test
    void stopsForEventsWithoutAnOutcomeWhenTheInputEnds() throws Exception {
        eventsWithoutOutcome(2);
        assertRefused("Stopped because of 2 events", "");
        assertNothingWritten();
    }

    @Test
    void leavesOutEventsWithoutAnOutcomeWhenTheAnswerIsYes() throws Exception {
        eventsWithoutOutcome(2);
        String output = convert("y\n");
        assertContains(output, "Found 2 events without an outcome, which the engine's PostgreSQL table refuses:");
        assertContains(output, "event 2, 2026-01-02 00:00:00.0, no outcome");
        assertContains(output, "event 3, 2026-01-03 00:00:00.0, " + LONG_NAME.substring(0, 80) + "...");
        assertLacks(output, LONG_NAME);
        assertContains(output, "Leaving out 2 events without an outcome.");
        assertContains(output, "apart from the rows left out");
        assertOnlyTheEventWithAnOutcomeWasCopied();
    }

    @Test
    void leavesOutEventsWithoutAnOutcomeWhenTheOptionSaysSo() throws Exception {
        eventsWithoutOutcome(2);
        assertContains(convert(null, Options.DISCARD_EVENTS_WITHOUT_OUTCOME), "Leaving out 2 events without an outcome.");
        assertOnlyTheEventWithAnOutcomeWasCopied();
    }

    private static final String LONG_NAME = "long " + "n".repeat(95);

    /**
     * One event with an outcome, then events without one (ids 2 and on). Derby's EVENT.OUTCOME
     * allows NULL; the engine's PostgreSQL table, like its table on every other database it
     * supports, does not.
     */
    private void eventsWithoutOutcome(int count) throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) "
                    + "VALUES (?, 'kept', 'INFORMATION', 'SUCCESS', 1)", Timestamp.valueOf("2026-01-01 00:00:00"));
            for (int i = 0; i < count; i++) {
                derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) VALUES (?, ?, 'INFORMATION', "
                        + "NULL, 1)", Timestamp.valueOf("2026-01-0" + (i + 2) + " 00:00:00"), i == 0 ? "no outcome" : LONG_NAME);
            }
        }
    }

    private void assertOnlyTheEventWithAnOutcomeWasCopied() throws Exception {
        try (Connection pg = postgres.connect()) {
            assertEquals(1, number(pg, "SELECT COUNT(*) FROM event"));
            assertEquals("kept", string(pg, "SELECT name FROM event"));
        }
    }
}
