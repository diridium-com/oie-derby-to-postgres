// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tables that aren't the engine's, made from Derby's catalog: their constraints, defaults, names
 * and sequences.
 */
class PluginTablesTest extends ConversionTestBase {

    @Test
    void keepsTheConstraintsAndDefaultsOfOtherTables() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            EngineData.populate(derby);
        }
        convert();

        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            assertEquals("23505", assertThrows(SQLException.class,
                    () -> statement.executeUpdate("INSERT INTO rbac_role (name) VALUES ('admins')"),
                    "the unique constraint on rbac_role.name was not copied").getSQLState());
            assertEquals("23502", assertThrows(SQLException.class,
                    () -> statement.executeUpdate("INSERT INTO rbac_role_permission (role_id) VALUES (2)"),
                    "NOT NULL on rbac_role_permission.permission was not copied").getSQLState());

            statement.executeUpdate("DELETE FROM rbac_role WHERE name = 'admins'");
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM rbac_role_permission WHERE permission = 'viewChannels'"),
                    "ON DELETE CASCADE was copied");

            statement.executeUpdate("INSERT INTO sentinel_monitor (threshold, \"key\") VALUES (2, 'k2')");
            try (ResultSet rs = statement.executeQuery("SELECT enabled, state, created_at, updated_at FROM sentinel_monitor "
                    + "WHERE threshold = 2")) {
                rs.next();
                assertTrue(rs.getBoolean(1));
                assertEquals("INSUFFICIENT_DATA", rs.getString(2));
                assertNotNull(rs.getTimestamp(3));
                assertNotNull(rs.getTimestamp(4), "Derby's DEFAULT CURRENT TIMESTAMP");
            }

            // Derby's unique index took one NULL key and refused a second. PostgreSQL 15 and later do
            // the same with NULLS NOT DISTINCT; before 15 the index takes it.
            if (pg.getMetaData().getDatabaseMajorVersion() >= 15) {
                assertEquals("23505", assertThrows(SQLException.class,
                        () -> statement.executeUpdate("INSERT INTO sentinel_monitor (threshold) VALUES (3)"),
                        "a second NULL in the unique index on key was accepted").getSQLState());
            } else {
                assertEquals(1, statement.executeUpdate("INSERT INTO sentinel_monitor (threshold) VALUES (3)"));
            }

            assertEquals(1, number(pg, "SELECT COUNT(*) FROM pg_indexes WHERE tablename = 'sentinel_monitor' "
                    + "AND indexname = 'sentinel_monitor_state'"));

            Map<String, String> customTypes = new LinkedHashMap<>();
            try (ResultSet rs = statement.executeQuery("SELECT column_name, data_type FROM information_schema.columns "
                    + "WHERE table_name = 'd_mcm1' ORDER BY ordinal_position")) {
                while (rs.next()) {
                    customTypes.put(rs.getString(1), rs.getString(2));
                }
            }
            // The engine names custom metadata columns in quotes, so they keep Derby's upper case.
            assertEquals(Map.of("metadata_id", "integer", "message_id", "bigint", "SOURCE", "character varying",
                    "AMOUNT", "numeric", "FLAG", "boolean", "SEEN_AT", "timestamp without time zone"), customTypes);

            // Plugin columns keep their exact size: a decimal's precision and scale, the others' length.
            Map<String, String> sizes = new LinkedHashMap<>();
            try (ResultSet rs = statement.executeQuery("SELECT column_name, data_type, numeric_precision, numeric_scale, "
                    + "character_maximum_length FROM information_schema.columns WHERE table_name = 'sentinel_monitor' "
                    + "AND column_name IN ('threshold', 'state', 'key', 'token') ORDER BY ordinal_position")) {
                while (rs.next()) {
                    sizes.put(rs.getString(1), rs.getString(2) + " " + (rs.getString(5) != null ? rs.getString(5)
                            : rs.getString(3) + "," + rs.getString(4)));
                }
            }
            assertEquals(Map.of("threshold", "numeric 10,3", "state", "character varying 32", "key", "character varying 10",
                    "token", "bytea null,null"), sizes);

            // Constraints Derby named itself are named by PostgreSQL, as a plugin's own table file
            // would have them; the ones with names keep them.
            assertEquals(List.of("plugin_log_pkey", "plugin_tag_person_id_fkey", "plugin_tag_pkey", "plugin_tag_tag_key",
                    "plxab_pkey", "plxab_role_fk", "rbac_role_name_uq", "rbac_role_pkey"),
                    strings(pg, "SELECT conname FROM pg_constraint WHERE conrelid IN ('public.plugin_log'::regclass, "
                            + "'public.plugin_tag'::regclass, 'public.plxab'::regclass, 'public.rbac_role'::regclass) "
                            + "AND contype IN ('p', 'u', 'f') ORDER BY conname"));

            // A plugin table's key into the engine's PERSON table.
            assertEquals("23503", assertThrows(SQLException.class,
                    () -> statement.executeUpdate("INSERT INTO plugin_audit (person_id, note) VALUES (99, 'nobody')"),
                    "the key from plugin_audit into person was not copied").getSQLState());
            statement.executeUpdate("DELETE FROM person WHERE username = 'jane'");
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM plugin_audit"), "ON DELETE CASCADE into person was copied");
        }
    }

    /**
     * Derby keeps a name written without quotes in upper case and PostgreSQL in lower case. A
     * name written in quotes, with lower-case letters, keeps its case on both.
     */
    @Test
    void foldsUnquotedNamesToLowerCaseAndKeepsQuotedOnes() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_settings (setting_key VARCHAR(20) NOT NULL PRIMARY KEY, \"Value\" VARCHAR(20))");
            derby.execute("CREATE TABLE \"MixedCase\" (\"Id\" INTEGER NOT NULL, \"Name\" VARCHAR(20))");
            derby.execute("INSERT INTO plugin_settings (setting_key, \"Value\") VALUES ('a', 'b')");
            derby.execute("INSERT INTO \"MixedCase\" (\"Id\", \"Name\") VALUES (1, 'one')");
        }
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals("b", string(pg, "SELECT \"Value\" FROM plugin_settings WHERE setting_key = 'a'"));
            assertEquals("one", string(pg, "SELECT \"Name\" FROM \"MixedCase\" WHERE \"Id\" = 1"));
        }
    }

    /**
     * A plugin table with a key into the engine's CONFIGURATION table, which has another name
     * until the conversion ends.
     */
    @Test
    void addsAPluginKeyIntoConfiguration() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_setting_use (category VARCHAR(255) NOT NULL, name VARCHAR(255) NOT NULL, "
                    + "FOREIGN KEY (category, name) REFERENCES CONFIGURATION (CATEGORY, NAME) ON DELETE CASCADE)");
            derby.execute("INSERT INTO plugin_setting_use VALUES ('core', 'smtp.auth')");
        }
        convert();

        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.executeUpdate("DELETE FROM configuration WHERE name = 'smtp.auth'");
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM plugin_setting_use"), "the key into configuration was copied");
        }
    }

    /**
     * Derby sequences (CREATE SEQUENCE) come across with their type, step and limits, and hand out
     * the value Derby would have handed out next.
     */
    @Test
    void copiesDerbySequences() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE SEQUENCE plugin_ticket AS BIGINT START WITH 100 INCREMENT BY 5");
            derby.execute("CREATE SEQUENCE plugin_slot AS SMALLINT START WITH 1 MAXVALUE 3 CYCLE");
            try (Statement statement = derby.connection.createStatement()) {
                for (int i = 0; i < 3; i++) {
                    try (ResultSet rs = statement.executeQuery("VALUES NEXT VALUE FOR plugin_ticket")) {
                        rs.next();
                    }
                }
                derby.connection.commit();
                // The control: Derby itself hands out 115 next.
                try (ResultSet rs = statement.executeQuery("VALUES SYSCS_UTIL.SYSCS_PEEK_AT_SEQUENCE('APP', 'PLUGIN_TICKET')")) {
                    rs.next();
                    assertEquals(115, rs.getLong(1));
                }
            }
        }
        assertContains(convert(), "2 sequences");

        try (Connection pg = postgres.connect()) {
            // Derby's default minimum is the type's smallest value, where a cycling sequence starts again.
            assertEquals(List.of("plugin_slot smallint 1 -32768 3 true",
                    "plugin_ticket bigint 5 -9223372036854775808 9223372036854775807 false"),
                    strings(pg, "SELECT sequencename || ' ' || data_type || ' ' || increment_by || ' ' || min_value || ' ' "
                            + "|| max_value || ' ' || cycle FROM pg_sequences WHERE sequencename LIKE 'plugin%' "
                            + "ORDER BY sequencename"));
            assertEquals(115, number(pg, "SELECT nextval('plugin_ticket')"));
            assertEquals(1, number(pg, "SELECT nextval('plugin_slot')"));
        }
    }

    /**
     * Derby's spellings PostgreSQL doesn't read: X'..' for binary, and CURRENT SCHEMA and its
     * synonym CURRENT SQLID.
     */
    @Test
    void translatesDerbyDefaultsPostgreSqlSpellsDifferently() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_defaults (id INTEGER NOT NULL PRIMARY KEY, "
                    + "marker VARCHAR(4) FOR BIT DATA DEFAULT X'0A1B', owner_schema VARCHAR(128) DEFAULT CURRENT SCHEMA, "
                    + "sql_id VARCHAR(128) DEFAULT CURRENT SQLID)");
        }
        convert();

        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.executeUpdate("INSERT INTO plugin_defaults (id) VALUES (1)");
            assertEquals("\\x0a1b public public", string(pg, "SELECT marker::text || ' ' || owner_schema || ' ' || sql_id "
                    + "FROM plugin_defaults"));
        }
    }
}
