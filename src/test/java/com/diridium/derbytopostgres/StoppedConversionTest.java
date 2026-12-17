// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * More conversions the tool stops, on errors that need the database or the server set up in a
 * particular way: a cleanup that fails, a check at the end that finds a difference, an odd custom
 * metadata column, an index name PostgreSQL refuses, a Derby sequence with no values left.
 * ConversionRefusalTest has the others, and LockTableTest the cleanup of more channels than one
 * transaction could drop.
 */
class StoppedConversionTest extends ConversionTestBase {

    /**
     * When the tool stops and can't remove what it created, here because its PostgreSQL session
     * ended, as a server restart or a lost network would end it, the message says how to recover,
     * and --drop-unfinished-conversion then does.
     */
    @Test
    void saysHowToRecoverWhenItCannotCleanUp() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_notes (note VARCHAR(20))");
            derby.execute("INSERT INTO plugin_notes (note) VALUES (?)", "bad" + (char) 0);
        }
        // The tool asks about the character while it is writing. Before the answer, its session ends.
        AtomicLong ended = new AtomicLong();
        BufferedReader answers = new BufferedReader(new StringReader("")) {
            @Override
            public String readLine() throws IOException {
                try (Connection pg = postgres.connect()) {
                    // CASE, because SQL doesn't promise the order in which AND evaluates its sides.
                    // Client sessions only: an autovacuum worker can be in the database too. The timeout makes
                    // pg_terminate_backend wait until the session has ended (PostgreSQL 14 and later).
                    ended.set(number(pg, "SELECT COUNT(*) FROM pg_stat_activity WHERE CASE WHEN datname = current_database() "
                            + "AND backend_type = 'client backend' AND pid <> pg_backend_pid() THEN pg_terminate_backend(pid, 10000) "
                            + "ELSE false END"));
                } catch (SQLException e) {
                    throw new IOException(e);
                }
                return "n";
            }
        };
        ConversionException e = assertThrows(ConversionException.class, () -> convertAnswering(answers));
        assertEquals(1, ended.get(), "the tool's session was ended");
        assertEquals(1, e.getSuppressed().length, "the cleanup's own error goes with the failure");
        assertContains(e.getMessage(), "which PostgreSQL can't store");
        assertContains(e.getMessage(), "The tool could not remove the tables it had created");
        assertContains(e.getMessage(), "Run it again with --drop-unfinished-conversion, or create a new database.");
        try (Connection pg = postgres.connect()) {
            assertTrue(strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
                    .contains(TargetTables.UNFINISHED_CONFIGURATION), "the renamed CONFIGURATION table is still there");
        }

        dropUnfinishedConversion = true;
        String output = convert(null, Options.REPLACE_UNSTORABLE_CHARACTERS);
        assertContains(output, "Dropping what a conversion that did not finish left in schema public.");
        assertContains(output, "The PostgreSQL database is ready.");
    }

    /**
     * The check at the end compares every table with Derby: a row another session adds while the tool
     * copies makes it stop, and it removes what it created.
     */
    @Test
    void stopsWhenTheCheckAtTheEndFindsADifference() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_a (note VARCHAR(20))");
            derby.execute("INSERT INTO plugin_a (note) VALUES ('copied')");
            derby.execute("CREATE TABLE plugin_z (note VARCHAR(20))");
            derby.execute("INSERT INTO plugin_z (note) VALUES (?)", "bad" + (char) 0);
        }
        // The tool asks about plugin_z's character while it copies; the row goes into plugin_a then.
        BufferedReader answers = new BufferedReader(new StringReader("")) {
            @Override
            public String readLine() throws IOException {
                try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
                    statement.execute("INSERT INTO plugin_a (note) VALUES ('added meanwhile')");
                } catch (SQLException e) {
                    throw new IOException(e);
                }
                return "y";
            }
        };
        ConversionException e = assertThrows(ConversionException.class, () -> convertAnswering(answers));
        assertContains(e.getMessage(), "The PostgreSQL database does not match the Derby database: plugin_a has 1 rows in "
                + "Derby and 2 in PostgreSQL.");
        assertContains(e.getMessage(), Conversion.CLEANED_UP);
        assertNothingWritten();
    }

    /**
     * The engine creates custom metadata columns of four types. A column of another type was added
     * by hand, and the tool can't tell which of the engine's types it stands for.
     */
    @Test
    void stopsAtACustomMetaDataColumnOfATypeTheEngineNeverCreates() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
            derby.execute("ALTER TABLE D_MCM1 ADD COLUMN ODD SMALLINT");
        }
        String message = assertRefused("Custom metadata column ODD of channel table D_MCM1 has type SMALLINT, which the "
                + "engine never creates.");
        assertContains(message, Conversion.CLEANED_UP);
        assertNothingWritten();
    }

    /**
     * Index names aren't checked beforehand. Two that Derby keeps apart and PostgreSQL doesn't,
     * PLUGIN_IDX and "plugin_idx", stop the tool when PostgreSQL refuses the second.
     */
    @Test
    void stopsWhenPostgreSqlRefusesAnIndexName() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_a (x INTEGER)");
            derby.execute("CREATE TABLE plugin_b (y INTEGER)");
            derby.execute("CREATE INDEX plugin_idx ON plugin_a (x)");
            derby.execute("CREATE INDEX \"plugin_idx\" ON plugin_b (y)");
        }
        String message = assertRefused("PostgreSQL refused a statement for PLUGIN_");
        assertContains(message, "built from Derby's definition");
        assertContains(message, "\"plugin_idx\" already exists");
        assertContains(message, Conversion.CLEANED_UP);
        assertNothingWritten();
    }

    /**
     * Derby hands out a sequence value only when the result is read, so the fixture reads both.
     */
    @Test
    void refusesADerbySequenceThatHasHandedOutItsLastValue() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath); Statement statement = derby.connection.createStatement()) {
            derby.execute("CREATE SEQUENCE PLUGIN_SEQ AS SMALLINT START WITH 32766 NO CYCLE");
            for (int value = 32766; value <= 32767; value++) {
                try (ResultSet rs = statement.executeQuery("VALUES NEXT VALUE FOR PLUGIN_SEQ")) {
                    assertTrue(rs.next());
                    assertEquals(value, rs.getInt(1));
                }
            }
            SQLException e = assertThrows(SQLException.class, () -> statement.executeQuery("VALUES NEXT VALUE FOR PLUGIN_SEQ").next(),
                    "the sequence has no value left");
            assertEquals("2200H", e.getSQLState(), e.getMessage());
            derby.connection.commit();
        }
        String message = assertRefused("Derby sequence PLUGIN_SEQ has handed out its last value");
        assertLacks(message, Conversion.CLEANED_UP);
        assertNothingWritten();
    }
}
