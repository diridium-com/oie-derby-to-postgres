// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * A Derby database filled the way a used OIE 4.7.0 server fills it: users, events, settings, two
 * channels with messages, content, attachments and custom metadata, and tables in the shapes plugins
 * and older upgrades leave.
 */
final class EngineData {

    private EngineData() {}

    static void populate(DerbyFixture derby) throws Exception {
        // Server tables. The script already added the admin user (id 1) and default settings.
        derby.execute("INSERT INTO PERSON (USERNAME, FIRSTNAME, LAST_LOGIN, LOGGED_IN, USERCONSENT) VALUES (?, ?, ?, 1, true)",
                "jane", "Jäne Ünïcode", Timestamp.valueOf("2026-03-08 03:30:00"));
        derby.execute("INSERT INTO PERSON (USERNAME, LOGGED_IN) VALUES ('temporary', 0)");
        derby.execute("DELETE FROM PERSON WHERE USERNAME = 'temporary'");
        derby.execute("INSERT INTO PERSON_PASSWORD (PERSON_ID, PASSWORD, PASSWORD_DATE) VALUES (1, 'digest-1', ?)",
                Timestamp.valueOf("2025-12-31 23:59:59.123456"));
        derby.execute("INSERT INTO PERSON_PASSWORD (PERSON_ID, PASSWORD, PASSWORD_DATE) VALUES (2, 'digest-2', NULL)");
        derby.execute("INSERT INTO PERSON_PREFERENCE (PERSON_ID, NAME, VALUE) VALUES (2, 'firstlogin', 'false')");

        derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, ATTRIBUTES, USER_ID, IP_ADDRESS, SERVER_ID) "
                + "VALUES (?, 'summer', 'INFORMATION', 'SUCCESS', 'a=1', 1, '10.0.0.1', 'server-1')",
                Timestamp.valueOf("2026-06-01 12:00:00"));
        // 01:30 happens twice in Chicago that night; Derby can't tell which, and neither could the engine.
        derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) "
                + "VALUES (?, 'clocks go back', 'WARNING', 'FAILURE', 2)", Timestamp.valueOf("2026-11-01 01:30:00"));
        derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) "
                + "VALUES (NULL, 'deleted', 'INFORMATION', 'SUCCESS', 1)");
        derby.execute("DELETE FROM EVENT WHERE ID = 3");

        derby.execute("INSERT INTO CHANNEL (ID, NAME, REVISION, CHANNEL) VALUES (?, 'ADT in', 3, ?)",
                "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", "<channel>" + "x".repeat(200_000) + "</channel>");
        derby.execute("INSERT INTO SCRIPT (GROUP_ID, ID, SCRIPT) VALUES ('Global', 'Deploy', 'return;')");
        derby.execute("INSERT INTO ALERT (ID, NAME, ALERT) VALUES ('0b6c1f2e-3d4a-4b5c-8d7e-9f0a1b2c3d4e', 'errors', '<alert/>')");
        derby.execute("INSERT INTO CODE_TEMPLATE_LIBRARY (ID, NAME, REVISION, LIBRARY) VALUES ('l1', 'Library', 1, '<lib/>')");
        derby.execute("INSERT INTO CODE_TEMPLATE (ID, NAME, REVISION, CODE_TEMPLATE) VALUES ('t1', 'Template', 1, '<t/>')");
        derby.execute("INSERT INTO CHANNEL_GROUP (ID, NAME, REVISION, CHANNEL_GROUP) VALUES ('g1', 'Group', 1, '<g/>')");
        derby.execute("INSERT INTO CONFIGURATION (CATEGORY, NAME, VALUE) VALUES ('core', 'server.name', 'Ünïcode ✓')");
        derby.execute("INSERT INTO DEBUGGER_USAGE (SERVER_ID, DUPP_COUNT, INVOCATION_COUNT) VALUES ('server-1', 2, 7)");

        // Channel 1 with messages and custom metadata; channel 2 never received anything.
        Map<String, String> customMetaData = new LinkedHashMap<>();
        customMetaData.put("SOURCE", "String");
        customMetaData.put("AMOUNT", "Number");
        customMetaData.put("FLAG", "Boolean");
        customMetaData.put("SEEN_AT", "Timestamp");
        derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", customMetaData);
        derby.addChannel(2, "9d8e7c6b-5a49-4838-a7b6-c5d4e3f2a1b0", Map.of());

        // MLLP's framing characters and other controls PostgreSQL stores; UnstorableConversionTest
        // has the two characters it can't.
        String odd = "controls[\u0001\u000B\u001C\u007F] pair[\uD83D\uDE00] backslash[^~\\&] crlf[\r\n] umlaut[ß]";
        String large = "MSH|^~\\&|" + "0123456789".repeat(300_000);
        byte[] attachment = new byte[1_000_000];
        new Random(42).nextBytes(attachment);
        for (long id = 1; id <= 3; id++) {
            derby.execute("INSERT INTO D_M1 (ID, SERVER_ID, RECEIVED_DATE, PROCESSED, ORIGINAL_ID) VALUES (?, 'server-1', ?, ?, ?)",
                    id, Timestamp.valueOf("2026-02-0" + id + " 08:00:00.5"), id != 3, id == 2 ? 1L : null);
            derby.execute("INSERT INTO D_MM1 (ID, MESSAGE_ID, SERVER_ID, RECEIVED_DATE, STATUS, CONNECTOR_NAME, SEND_ATTEMPTS, "
                    + "SEND_DATE, CHAIN_ID, ORDER_ID) VALUES (0, ?, 'server-1', ?, 'T', 'Source', 1, NULL, 0, 0)",
                    id, Timestamp.valueOf("2026-02-0" + id + " 08:00:01"));
            derby.execute("INSERT INTO D_MC1 (METADATA_ID, MESSAGE_ID, CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) "
                    + "VALUES (0, ?, 1, ?, false, 'HL7V2')", id, id == 1 ? odd : id == 2 ? large : null);
            derby.execute("INSERT INTO D_MCM1 (METADATA_ID, MESSAGE_ID, SOURCE, AMOUNT, FLAG, SEEN_AT) VALUES (0, ?, ?, ?, ?, ?)",
                    id, "lab-" + id, new BigDecimal("12.345678901234567").add(BigDecimal.valueOf(id)),
                    id % 2 == 0, Timestamp.valueOf("2026-03-08 04:30:00"));
        }
        derby.execute("INSERT INTO D_MA1 (ID, MESSAGE_ID, TYPE, SEGMENT_ID, ATTACHMENT_SIZE, CONTENT) "
                + "VALUES ('att-1', 2, 'application/pdf', 0, ?, ?)", attachment.length, attachment);
        derby.execute("INSERT INTO D_MS1 (METADATA_ID, SERVER_ID, RECEIVED, RECEIVED_LIFETIME, SENT) VALUES (0, 'server-1', 3, 30, 2)");
        derby.execute("INSERT INTO D_MS1 (METADATA_ID, SERVER_ID) VALUES (NULL, 'server-1')");
        derby.execute("UPDATE D_MSQ1 SET ID = 10");

        // Tables in the shape role-based-access-control (rbac_*) and oie-sentinel (sentinel_monitor) create on Derby.
        derby.execute("CREATE TABLE rbac_role (id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY, "
                + "name VARCHAR(255) NOT NULL, description CLOB, CONSTRAINT rbac_role_name_uq UNIQUE (name))");
        derby.execute("CREATE TABLE rbac_role_permission (id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY, "
                + "role_id INTEGER NOT NULL, permission VARCHAR(255) NOT NULL, "
                + "CONSTRAINT rbac_rp_role_fk FOREIGN KEY (role_id) REFERENCES rbac_role(id) ON DELETE CASCADE)");
        for (String role : new String[] { "admins", "auditors", "removed" }) {
            derby.execute("INSERT INTO rbac_role (name, description) VALUES (?, ?)", role, role + " role");
        }
        derby.execute("INSERT INTO rbac_role_permission (role_id, permission) VALUES (1, 'viewChannels')");
        derby.execute("INSERT INTO rbac_role_permission (role_id, permission) VALUES (2, 'viewEvents')");
        derby.execute("DELETE FROM rbac_role WHERE name = 'removed'");

        derby.execute("CREATE TABLE sentinel_monitor (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "enabled BOOLEAN DEFAULT true NOT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, "
                + "threshold DECIMAL(10, 3), state VARCHAR(32) DEFAULT 'INSUFFICIENT_DATA', value VARCHAR(10), "
                + "\"KEY\" VARCHAR(10), \"YEAR\" SMALLINT, ratio DOUBLE, starts_on DATE, starts_at TIME, "
                + "token VARCHAR(16) FOR BIT DATA, notes LONG VARCHAR, updated_at TIMESTAMP DEFAULT CURRENT TIMESTAMP)");
        derby.execute("CREATE INDEX sentinel_monitor_state ON sentinel_monitor (state, created_at DESC)");
        derby.execute("CREATE UNIQUE INDEX sentinel_monitor_key ON sentinel_monitor (\"KEY\")");
        derby.execute("INSERT INTO sentinel_monitor (id, enabled, created_at, threshold, state, value, \"KEY\", \"YEAR\", ratio, "
                + "starts_on, starts_at, token, notes) VALUES (10, false, ?, 99.125, 'OK', 'v', 'k', 2026, 0.25, ?, ?, ?, ?)",
                Timestamp.valueOf("2026-07-04 09:15:00"), Date.valueOf("2026-07-04"), Time.valueOf("09:15:00"),
                new byte[] { 0, 1, 2, (byte) 0xFF }, "long text ✓");
        derby.execute("INSERT INTO sentinel_monitor (threshold) VALUES (NULL)");
        // Two rows the index on (state, created_at), which isn't unique, has to take; no updated_at.
        for (String key : new String[] { "d1", "d2" }) {
            derby.execute("INSERT INTO sentinel_monitor (threshold, state, created_at, \"KEY\", updated_at) "
                    + "VALUES (7, 'DUP', ?, ?, NULL)", Timestamp.valueOf("2026-07-04 09:15:00"), key);
        }

        // An identity column that isn't the first; with the last row deleted, Derby's next id (4) is ahead.
        derby.execute("CREATE TABLE plugin_log (message VARCHAR(10), id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
        for (String message : new String[] { "a", "b", "c" }) {
            derby.execute("INSERT INTO plugin_log (message) VALUES (?)", message);
        }
        derby.execute("DELETE FROM plugin_log WHERE id = 3");

        // A plugin table with a key into one of the engine's tables.
        derby.execute("CREATE TABLE plugin_audit (person_id INTEGER NOT NULL, note VARCHAR(20), "
                + "CONSTRAINT plugin_audit_person_fk FOREIGN KEY (person_id) REFERENCES PERSON (ID) ON DELETE CASCADE)");
        derby.execute("INSERT INTO plugin_audit (person_id, note) VALUES (2, 'jane')");

        // Constraints without names, which Derby names itself.
        derby.execute("CREATE TABLE plugin_tag (id INTEGER NOT NULL PRIMARY KEY, person_id INTEGER REFERENCES PERSON (ID) "
                + "ON DELETE SET NULL, "
                + "tag VARCHAR(10) UNIQUE)");
        derby.execute("INSERT INTO plugin_tag (id, person_id, tag) VALUES (1, 2, 'x')");

        // A server with server.startuplocksleep set creates this table (derby-create-startup-lock-table.sql).
        derby.execute("CREATE TABLE STARTUP_LOCK (ID INTEGER NOT NULL PRIMARY KEY)");

        // In a metadata search, the _ in PL_AB matches any character, PLXAB's X included.
        derby.execute("CREATE TABLE pl_ab (x INTEGER)");
        derby.execute("CREATE TABLE plxab (y VARCHAR(10) NOT NULL PRIMARY KEY, z INTEGER, "
                + "CONSTRAINT plxab_role_fk FOREIGN KEY (z) REFERENCES rbac_role (id))");
        derby.execute("CREATE INDEX plxab_zy ON plxab (z, y)");
        derby.execute("INSERT INTO pl_ab (x) VALUES (1)");
        derby.execute("INSERT INTO plxab (y, z) VALUES ('y', 2)");

        // What an upgrade through 3.3.0 leaves behind: Migrate3_3_0 renames the old CODE_TEMPLATE table
        // and never drops it.
        derby.execute("CREATE TABLE CODE_TEMPLATE_32 (ID VARCHAR(255) NOT NULL PRIMARY KEY, NAME VARCHAR(40) NOT NULL, "
                + "CODE_TEMPLATE CLOB)");
        derby.execute("RENAME TABLE CODE_TEMPLATE_32 TO OLD_CODE_TEMPLATE");
        derby.execute("INSERT INTO OLD_CODE_TEMPLATE (ID, NAME, CODE_TEMPLATE) VALUES ('t0', 'Before 3.3', '<codeTemplate/>')");
    }
}
