// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

/**
 * The engine's tables and each channel's tables in the converted database are the ones the engine
 * creates on PostgreSQL: the same columns, types, defaults, constraints, indexes and sequences as
 * in a database built with the engine's own script and Donkey's statements.
 */
class EngineSchemaTest extends ConversionTestBase {

    private static final Map<String, String> CUSTOM_METADATA = Map.of("SOURCE", "String", "SIZE_VALUE", "Number",
            "IS_URGENT", "Boolean", "SEEN_AT", "Timestamp");

    @Test
    void createsTheTablesTheEngineCreates() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            // A server with server.startuplocksleep set creates this table (derby-create-startup-lock-table.sql).
            derby.execute("CREATE TABLE STARTUP_LOCK (ID INTEGER NOT NULL PRIMARY KEY)");
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", CUSTOM_METADATA);
        }
        convert();

        try (PostgresServer.Database reference = PostgresServer.newDatabase()) {
            try (Connection engine = reference.connect()) {
                engine.setAutoCommit(false);
                try (Statement statement = engine.createStatement()) {
                    for (String script : new String[] { EngineScript.DATABASE, EngineScript.STARTUP_LOCK_TABLE }) {
                        for (String sql : EngineScript.statements(script)) {
                            statement.execute(sql);
                        }
                    }
                }
                ChannelTables channels = new ChannelTables("postgres.xml");
                channels.createChannelsTable(engine);
                channels.createChannel(engine, 1);
                for (Map.Entry<String, String> column : CUSTOM_METADATA.entrySet()) {
                    channels.addCustomMetaDataColumn(engine, 1, column.getKey(), column.getValue());
                }
                engine.commit();
            }
            try (Connection engine = reference.connect(); Connection pg = postgres.connect()) {
                Set<String> expected = structure(engine);
                assertEquals(expected, structure(pg));
                // The check means something only if it saw the custom metadata columns, the channel's two
                // and the four added. (Donkey's statements for their indexes are empty in 4.7.0's default.xml.)
                assertEquals(2 + CUSTOM_METADATA.size(), expected.stream().filter(line -> line.startsWith("column d_mcm1."))
                        .count(), String.join("\n", expected));
            }
        }
    }

    /**
     * Donkey creates D_CHANNELS when the engine starts, so an engine that stopped early can leave a
     * Derby database without it. The PostgreSQL database still gets the engine's empty table.
     */
    @Test
    void convertsADatabaseWithoutTheChannelsTable() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("DROP TABLE D_CHANNELS");
        }
        assertContains(convert(), "The PostgreSQL database is ready.");
        try (Connection pg = postgres.connect()) {
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM d_channels"));
        }
    }

    /**
     * The schema's tables, columns, constraints, indexes and sequences, one line each.
     */
    private static Set<String> structure(Connection connection) throws SQLException {
        Set<String> lines = new TreeSet<>();
        lines.addAll(strings(connection, "SELECT 'column ' || table_name || '.' || column_name || ' #' || ordinal_position || ' '"
                + " || data_type || ' ' || coalesce(character_maximum_length::text, '') || ' ' || coalesce(numeric_precision::text, '')"
                + " || ',' || coalesce(numeric_scale::text, '') || ' nullable ' || is_nullable || ' default '"
                + " || coalesce(column_default, '') FROM information_schema.columns WHERE table_schema = 'public'"));
        lines.addAll(strings(connection, "SELECT 'index ' || indexdef FROM pg_indexes WHERE schemaname = 'public'"));
        lines.addAll(strings(connection, "SELECT 'constraint ' || conrelid::regclass || ' ' || conname || ' '"
                + " || pg_get_constraintdef(oid) FROM pg_constraint WHERE connamespace = 'public'::regnamespace"));
        lines.addAll(strings(connection, "SELECT 'sequence ' || sequencename || ' ' || data_type || ' ' || start_value || ' '"
                + " || min_value || ' ' || max_value || ' ' || increment_by || ' ' || cycle FROM pg_sequences"
                + " WHERE schemaname = 'public'"));
        return lines;
    }
}
