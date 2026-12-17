// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;

import org.junit.jupiter.api.Test;

class PostgresTargetTest {

    /**
     * The cleanup works whether or not the connection was left committing each statement, as it is
     * while the tool checks the tables at the end.
     */
    @Test
    void dropsEverythingFromAConnectionInAutocommit() throws Exception {
        try (PostgresServer.Database database = PostgresServer.newDatabase();
                PostgresTarget postgres = PostgresTarget.open(database.url(), PostgresServer.user(), PostgresServer.password())) {
            postgres.execute("CREATE TABLE a (id SERIAL PRIMARY KEY)");
            postgres.execute("CREATE SEQUENCE b");
            postgres.execute("CREATE TABLE " + TargetTables.UNFINISHED_CONFIGURATION + " (id INTEGER)");
            postgres.commit();
            postgres.autoCommit(true);
            postgres.dropEverything(TargetTables.UNFINISHED_CONFIGURATION);
            assertEquals(List.of(), postgres.relations());
        }
    }

    /**
     * A search path naming no schema that exists leaves current_schema() null: there is nowhere to
     * create the tables.
     */
    @Test
    void refusesAConnectionWithNoSchemaToCreateTablesIn() throws Exception {
        try (PostgresServer.Database database = PostgresServer.newDatabase()) {
            ConversionException e = assertThrows(ConversionException.class, () -> PostgresTarget.open(
                    database.url() + "?currentSchema=no_such_schema", PostgresServer.user(), PostgresServer.password()).close());
            assertTrue(e.getMessage().startsWith("The PostgreSQL connection has no schema to create tables in"), e.getMessage());
            // The connection the failed open made is closed: no other session is left in the database.
            try (Connection pg = database.connect()) {
                long others = otherSessions(pg);
                for (int i = 0; i < 50 && others > 0; i++) {
                    Thread.sleep(100);
                    others = otherSessions(pg);
                }
                assertEquals(0, others, "sessions left in the database");
            }
        }
    }

    /**
     * Without a user and password the driver takes them from the URL.
     */
    @Test
    void takesTheLoginFromTheUrl() throws Exception {
        try (PostgresServer.Database database = PostgresServer.newDatabase();
                PostgresTarget postgres = PostgresTarget.open(database.url() + "?user="
                        + URLEncoder.encode(PostgresServer.user(), StandardCharsets.UTF_8) + "&password="
                        + URLEncoder.encode(PostgresServer.password(), StandardCharsets.UTF_8), null, null)) {
            assertEquals("public", postgres.schema());
        }
    }

    /**
     * The tool lifts the session's timeouts and commits that, so a rollback later doesn't bring an
     * administrator's defaults back.
     */
    @Test
    void liftsTheTimeoutsForTheWholeSession() throws Exception {
        List<String> timeouts = List.of("statement_timeout", "lock_timeout", "idle_in_transaction_session_timeout");
        try (PostgresServer.Database database = PostgresServer.newDatabase()) {
            try (Connection admin = database.connect(); Statement statement = admin.createStatement()) {
                for (String timeout : timeouts) {
                    statement.execute("ALTER DATABASE " + Sql.quote(database.name()) + " SET " + timeout + " = '5min'");
                }
            }
            try (Connection control = database.connect()) {
                assertEquals("5min", show(control, "statement_timeout"), "a new session gets the database's default");
            }
            try (PostgresTarget postgres = PostgresTarget.open(database.url(), PostgresServer.user(), PostgresServer.password())) {
                postgres.connection().rollback();
                for (String timeout : timeouts) {
                    assertEquals("0", show(postgres.connection(), timeout), timeout);
                }
            }
        }
    }

    private static String show(Connection connection, String setting) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SHOW " + setting)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static long otherSessions(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT COUNT(*) "
                + "FROM pg_stat_activity WHERE datname = current_database() AND backend_type = 'client backend' "
                + "AND pid <> pg_backend_pid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /**
     * A row PostgreSQL refuses doesn't put its values in the error: by default the driver adds
     * "Failing row contains (...)" for a NOT NULL violation, and a message table's row is a message.
     */
    @Test
    void keepsARefusedRowsValuesOutOfTheError() throws Exception {
        try (PostgresServer.Database database = PostgresServer.newDatabase();
                PostgresTarget postgres = PostgresTarget.open(database.url(), PostgresServer.user(), PostgresServer.password())) {
            postgres.execute("CREATE TABLE refused (id INTEGER, content TEXT, required TEXT NOT NULL)");
            try (PreparedStatement statement = postgres.connection().prepareStatement("INSERT INTO refused VALUES (?, ?, ?)")) {
                statement.setInt(1, 7);
                statement.setString(2, "PATIENT SECRET TEXT");
                statement.setNull(3, Types.VARCHAR);
                statement.addBatch();
                String message = RowCopier.message(assertThrows(BatchUpdateException.class, statement::executeBatch));
                assertTrue(message.contains("violates not-null constraint"), message);
                assertFalse(message.contains("PATIENT SECRET TEXT"), message);
            }
        }
    }
}
