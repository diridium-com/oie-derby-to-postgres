// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Refusals ConversionRefusalTest doesn't reach: how many of the relations already in the schema the
 * refusal names, a schema filled while the tool asked a question, a database without the EVENT
 * table, and names that collide only in PostgreSQL.
 */
class RefusalsTest extends ConversionTestBase {

    @Test
    void namesAtMostFiveOfTheRelationsAlreadyThere() throws Exception {
        // The schema is checked before Derby is opened, so an empty folder will do.
        Files.createDirectories(derbyPath);
        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            for (int i = 1; i <= 5; i++) {
                statement.execute("CREATE TABLE leftover" + i + " (id INTEGER)");
            }
        }
        assertLacks(assertRefused("already has 5 tables, sequences or views: leftover1, leftover2, leftover3, leftover4, "
                + "leftover5. The tool"), ", ...");

        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.execute("CREATE TABLE leftover6 (id INTEGER)");
        }
        assertRefused("already has 6 tables, sequences or views: leftover1, leftover2, leftover3, leftover4, leftover5, ...");
    }

    /**
     * The schema is checked again just before the tool writes, because Derby's recovery and a
     * question can take a while, and something else can fill the schema meanwhile.
     */
    @Test
    void refusesASchemaFilledWhileItAsked() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) VALUES (?, 'no outcome', "
                    + "'INFORMATION', NULL, 1)", Timestamp.valueOf("2026-01-02 00:00:00"));
        }
        BufferedReader answers = new BufferedReader(new StringReader("")) {
            @Override
            public String readLine() throws IOException {
                try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
                    statement.execute("CREATE TABLE sneaked_in (id INTEGER)");
                } catch (SQLException e) {
                    throw new IOException(e);
                }
                return "y";
            }
        };
        ConversionException e = assertThrows(ConversionException.class, () -> convertAnswering(answers));
        assertContains(e.getMessage(), "already has 1 tables, sequences or views: sneaked_in.");
        assertLacks(e.getMessage(), Conversion.CLEANED_UP);
        try (Connection pg = postgres.connect()) {
            assertEquals(List.of("sneaked_in"), strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"));
        }
    }

    @Test
    void refusesADatabaseWithoutTheEventTable() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("DROP TABLE EVENT");
        }
        assertRefused("The Derby database has no EVENT table");
        assertNothingWritten();
    }

    /**
     * ID written without quotes and "id" written in quotes are two columns in Derby and one name in PostgreSQL.
     */
    @Test
    void refusesTwoColumnsThatWouldGetTheSameName() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_cols (ID INTEGER, \"id\" INTEGER)");
        }
        assertRefused("Columns of table PLUGIN_COLS ID and id would both be named id in PostgreSQL");
        assertNothingWritten();
    }

    /**
     * Tables and sequences share one set of names in PostgreSQL.
     */
    @Test
    void refusesATableAndASequenceThatWouldGetTheSameName() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_counter (n INTEGER)");
            derby.execute("CREATE SEQUENCE \"plugin_counter\"");
        }
        assertRefused("Tables or sequences PLUGIN_COUNTER and plugin_counter would both be named plugin_counter in PostgreSQL");
        assertNothingWritten();
    }
}
