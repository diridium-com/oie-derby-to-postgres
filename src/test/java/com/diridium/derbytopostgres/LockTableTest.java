// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * The tool commits after each piece of work because one transaction holds a lock on everything it
 * creates or drops until it ends. These tests make more of each piece than one transaction can lock
 * on the test server, which runs with a small lock table (README, Building).
 */
class LockTableTest extends ConversionTestBase {

    /**
     * More channels than one transaction can create on a server with a small lock table: the tool
     * commits as it goes. The test servers run with max_locks_per_transaction 10, max_connections 6
     * and max_wal_senders 0 (README, Building); 30 channels' tables, indexes and sequences take about
     * 780 locks. The size of the lock table also depends on settings a PostgreSQL release can
     * change, so the test first shows that one transaction runs out on this server.
     */
    @Test
    void convertsMoreChannelsThanOneTransactionCouldLock() throws Exception {
        try (Connection pg = postgres.connect()) {
            int locks = Integer.parseInt(string(pg, "SHOW max_locks_per_transaction"));
            int connections = Integer.parseInt(string(pg, "SHOW max_connections"));
            int walSenders = Integer.parseInt(string(pg, "SHOW max_wal_senders"));
            assertTrue(locks <= 10 && connections <= 6 && walSenders == 0, "the test server must run with "
                    + "max_locks_per_transaction 10, max_connections 6 and max_wal_senders 0 (README, Building); it has "
                    + locks + ", " + connections + " and " + walSenders);
        }
        int channels = 30;
        try (Connection pg = postgres.connect()) {
            pg.setAutoCommit(false);
            ChannelTables tables = new ChannelTables("postgres.xml");
            SQLException e = assertThrows(SQLException.class, () -> {
                for (int id = 1; id <= channels; id++) {
                    tables.createChannel(pg, id);
                }
            }, "one transaction should run out of locks creating " + channels + " channels");
            assertEquals("53200", e.getSQLState(), e.getMessage());
            pg.rollback();
        }
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            for (int id = 1; id <= channels; id++) {
                derby.addChannel(id, String.format("00000000-0000-4000-8000-%012d", id), Map.of("SOURCE", "String"));
                derby.execute("INSERT INTO D_M" + id + " (ID, SERVER_ID, PROCESSED) VALUES (1, 's', true)");
            }
        }
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals(channels, number(pg, "SELECT COUNT(*) FROM d_channels"));
            assertEquals(channels, number(pg, "SELECT COUNT(*) FROM pg_sequences WHERE sequencename LIKE 'd\\_msq%'"));
            assertEquals(1, number(pg, "SELECT COUNT(*) FROM d_m30"));
        }
    }

    /**
     * The cleanup commits each drop: dropping a stopped conversion of 30 channels in one transaction
     * runs out of locks on the test server, as creating them does, which the test shows first in a
     * database of its own.
     */
    @Test
    void cleansUpMoreChannelsThanOneTransactionCouldDrop() throws Exception {
        try (PostgresServer.Database scratch = PostgresServer.newDatabase(); Connection pg = scratch.connect()) {
            ChannelTables tables = new ChannelTables("postgres.xml");
            for (int id = 1; id <= 30; id++) {
                tables.createChannel(pg, id);
            }
            pg.setAutoCommit(false);
            SQLException e = assertThrows(SQLException.class, () -> {
                try (Statement statement = pg.createStatement()) {
                    for (String table : strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'")) {
                        statement.execute("DROP TABLE " + Sql.quote(table) + " CASCADE");
                    }
                }
            }, "one transaction should run out of locks dropping 30 channels' tables");
            assertEquals("53200", e.getSQLState(), e.getMessage());
            pg.rollback();
        }
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            for (int id = 1; id <= 30; id++) {
                derby.addChannel(id, String.format("00000000-0000-4000-8000-%012d", id), Map.of());
            }
            derby.execute("ALTER TABLE D_MC30 DROP CONSTRAINT D_MC30_FKEY");
            derby.execute("INSERT INTO D_MC30 (METADATA_ID, MESSAGE_ID, CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) "
                    + "VALUES (0, 99, 1, 'orphan message text', false, 'HL7V2')");
        }
        String message = assertRefused("Copying table d_mc30 failed");
        assertContains(message, Conversion.CLEANED_UP);
        assertNothingWritten();
    }

    /**
     * The cleanup commits each sequence it drops too: more Derby sequences than one transaction can
     * lock here, then a copy that fails. The test shows first, in a database of its own, that dropping
     * that many sequences in one transaction runs out of locks.
     */
    @Test
    void cleansUpMoreSequencesThanOneTransactionCouldDrop() throws Exception {
        int count = lockTableRoom() + 100;
        try (PostgresServer.Database scratch = PostgresServer.newDatabase(); Connection pg = scratch.connect();
                Statement statement = pg.createStatement()) {
            for (int i = 1; i <= count; i++) {
                statement.execute("CREATE SEQUENCE control_" + i);
            }
            pg.setAutoCommit(false);
            SQLException e = assertThrows(SQLException.class, () -> {
                for (int i = 1; i <= count; i++) {
                    statement.execute("DROP SEQUENCE control_" + i);
                }
            }, "one transaction should run out of locks dropping " + count + " sequences");
            assertEquals("53200", e.getSQLState(), e.getMessage());
            pg.rollback();
        }
        try (DerbyFixture derby = DerbyFixture.create(derbyPath); Statement statement = derby.connection.createStatement()) {
            for (int i = 1; i <= count; i++) {
                statement.execute("CREATE SEQUENCE plugin_s" + i);
            }
            derby.connection.commit();
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
            derby.execute("ALTER TABLE D_MC1 DROP CONSTRAINT D_MC1_FKEY");
            derby.execute("INSERT INTO D_MC1 (METADATA_ID, MESSAGE_ID, CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) "
                    + "VALUES (0, 99, 1, 'orphan message text', false, 'HL7V2')");
        }
        String message = assertRefused("Copying table d_mc1 failed");
        assertContains(message, Conversion.CLEANED_UP);
        assertNothingWritten();
    }

    /**
     * Tables made from Derby's catalog, their indexes, their foreign keys, their rows and Derby's
     * sequences each get a commit of their own, and so does each sequence restart. The test makes 100
     * more of each than the sequences one transaction can create here, one lock each, and every
     * table, index, foreign key, copy and restart takes at least one lock too. The Derby sequences
     * also number more than Derby 10.10.2.0 peeks at in one transaction (33), each starting at its own
     * value, so a peek that returned another sequence's value would show.
     */
    @Test
    void convertsMorePluginTablesThanOneTransactionCouldLock() throws Exception {
        int count = lockTableRoom() + 100;
        try (DerbyFixture derby = DerbyFixture.create(derbyPath); Statement statement = derby.connection.createStatement()) {
            for (int i = 1; i <= count; i++) {
                statement.execute("CREATE TABLE plugin_t" + i + " (id INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "parent INTEGER" + (i > 1 ? " REFERENCES plugin_t" + (i - 1) + " (id)" : "") + ", note VARCHAR(20))");
                statement.execute("CREATE INDEX plugin_t" + i + "_note ON plugin_t" + i + " (note)");
                statement.execute("CREATE SEQUENCE plugin_s" + i + " START WITH " + (1000 + i));
                // A row each, so copying the rows and restarting the identity sequences take a lock per table too.
                statement.execute("INSERT INTO plugin_t" + i + " (note) VALUES ('row')");
            }
            derby.connection.commit();
        }
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals(count, number(pg, "SELECT COUNT(*) FROM pg_tables WHERE schemaname = 'public' "
                    + "AND tablename LIKE 'plugin\\_t%'"));
            assertEquals(count, number(pg, "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = 'public' "
                    + "AND indexname LIKE 'plugin\\_t%\\_note'"));
            assertEquals(count - 1, number(pg, "SELECT COUNT(*) FROM pg_constraint WHERE contype = 'f' "
                    + "AND conrelid::regclass::text LIKE 'plugin\\_t%'"));
            // pg_class, not pg_sequences, which reads every sequence and so locks each one.
            assertEquals(count, number(pg, "SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = 'public' AND c.relkind = 'S' AND c.relname LIKE 'plugin\\_s%'"));
            for (int i = 1; i <= count; i++) {
                assertEquals(1000 + i, number(pg, "SELECT last_value FROM plugin_s" + i), "plugin_s" + i + " hands out next");
                assertEquals("f", string(pg, "SELECT is_called FROM plugin_s" + i), "plugin_s" + i + " not yet called");
            }
        }
    }

    /**
     * How many sequences one transaction can create on this server before PostgreSQL runs out of
     * locks. Servers with the same settings differ (measured: 400 fit on some CI runners' PostgreSQL
     * 18 and not on others, and 314 on a local one), so the tests that make hundreds of objects
     * measure it rather than assume it.
     */
    private static int lockTableRoom() throws SQLException {
        try (PostgresServer.Database scratch = PostgresServer.newDatabase(); Connection pg = scratch.connect();
                Statement statement = pg.createStatement()) {
            pg.setAutoCommit(false);
            for (int i = 1; i <= 5000; i++) {
                try {
                    statement.execute("CREATE SEQUENCE room_" + i);
                } catch (SQLException e) {
                    assertEquals("53200", e.getSQLState(), e.getMessage());
                    pg.rollback();
                    return i - 1;
                }
            }
            return fail("5,000 sequences fit in one transaction: the test server's lock table isn't small (README, Building)");
        }
    }
}
