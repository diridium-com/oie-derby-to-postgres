// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

/**
 * Converts Derby databases built the way OIE 4.7.0 built them and checks the PostgreSQL result
 * value by value, plus the indexes, the sequences, the dates, and the check the tool makes at the
 * end. PluginTablesTest has the tables that aren't the engine's, ConversionRefusalTest the refusals.
 */
class ConversionTest extends ConversionTestBase {

    @Test
    void copiesEveryTableValueForValue() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            EngineData.populate(derby);
        }
        Map<String, List<String>> before = derbyContents();
        Set<String> derbyIndexes = derbyIndexes(false);
        Set<String> derbyConstraintIndexes = derbyIndexes(true);

        String output = convert();

        assertContains(output, "America/Chicago");
        assertContains(output, "Connected to PostgreSQL ");
        assertContains(output, " (encoding UTF8), schema public.");
        assertContains(output, "Checked: every table has the same number of rows as in Derby, and every sequence");
        assertContains(output, "The PostgreSQL database is ready.");
        Set<String> copiedTables = new TreeSet<>(before.keySet());
        copiedTables.removeIf(name -> name.equals("SCHEMA_INFO") || name.startsWith("D_MSQ"));
        long copiedRows = copiedTables.stream().mapToLong(name -> before.get(name).size()).sum();
        assertContains(output, String.format("Copied %,d rows from %d tables.", copiedRows, copiedTables.size()));

        Map<String, List<String>> after = derbyContents();
        assertEquals(before, after, "the Derby tables are unchanged");

        try (Connection pg = postgres.connect()) {
            for (String name : copiedTables) {
                String table = Names.postgres(name);
                assertEquals(before.get(name), TableContents.rows(pg, "public." + Sql.quote(table), postgresColumns(pg, name)),
                        "rows of " + table);
            }
            assertEquals("4.7.0", string(pg, "SELECT version FROM schema_info"), "the Derby database's own version");
            assertEquals(1, number(pg, "SELECT COUNT(*) FROM schema_info"));

            // The _ in PL_AB matches any character in a metadata search: PLXAB's keys and index stay PLXAB's.
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM pg_constraint WHERE conrelid = 'public.pl_ab'::regclass"));
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM pg_indexes WHERE tablename = 'pl_ab'"));
            assertEquals(2, number(pg, "SELECT COUNT(*) FROM pg_constraint WHERE conrelid = 'public.plxab'::regclass "
                    + "AND contype IN ('p', 'f')"));

            // Derby's message sequence tables became sequences; every other table is there, and nothing more.
            Set<String> expectedTables = new TreeSet<>();
            before.keySet().stream().filter(name -> !name.startsWith("D_MSQ")).forEach(name -> expectedTables.add(Names.postgres(name)));
            assertEquals(expectedTables, new TreeSet<>(strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'")));
            assertEquals(List.of("d_msq1", "d_msq2"), strings(pg, "SELECT sequencename FROM pg_sequences "
                    + "WHERE schemaname = 'public' AND sequencename LIKE 'd\\_msq%' ORDER BY sequencename"));

            // Every index Derby had is there by name; the ones Derby made for constraints are not
            // copied, because PostgreSQL makes its own.
            Set<String> pgIndexes = new TreeSet<>(strings(pg, "SELECT tablename || '.' || indexname FROM pg_indexes "
                    + "WHERE schemaname = 'public'"));
            Set<String> missing = new TreeSet<>(derbyIndexes);
            missing.removeAll(pgIndexes);
            assertEquals(Set.of(), missing, "Derby's indexes missing in PostgreSQL");
            Set<String> copiedConstraintIndexes = new TreeSet<>(derbyConstraintIndexes);
            copiedConstraintIndexes.retainAll(pgIndexes);
            assertEquals(Set.of(), copiedConstraintIndexes, "indexes Derby made for constraints, copied as indexes");
            Set<String> channelIndexes = new TreeSet<>(Set.of("d_m1.d_m1_index1", "d_mm1.d_mm1_index1", "d_mm1.d_mm1_index2",
                    "d_mm1.d_mm1_index3", "d_mm1.d_mm1_fki", "d_mc1.d_mc1_fki", "d_ma1.d_ma1_index1", "d_ma1.d_ma1_fki",
                    "d_ms1.d_ms1_index1"));
            channelIndexes.removeAll(pgIndexes);
            assertEquals(Set.of(), channelIndexes, "channel 1's indexes missing in PostgreSQL");
        }
    }

    /**
     * The engine wrote in Chicago time; the tool runs where the default zone is UTC and is told
     * --timezone America/Chicago.
     */
    @Test
    void readsDerbyDatesInTheGivenZone() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            EngineData.populate(derby);
        }
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        convert();

        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement();
                ResultSet rs = statement.executeQuery("SELECT date_created FROM event WHERE id = 1")) {
            rs.next();
            OffsetDateTime created = rs.getObject(1, OffsetDateTime.class);
            assertEquals(LocalDateTime.of(2026, 6, 1, 12, 0).atOffset(ZoneOffset.ofHours(-5)).toInstant(), created.toInstant());
        }
    }

    /**
     * Derby timestamps hold nanoseconds; PostgreSQL's hold microseconds. The engine writes
     * milliseconds, so only data written some other way loses anything.
     */
    @Test
    void roundsNanosecondsToMicroseconds() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("INSERT INTO PERSON_PASSWORD (PERSON_ID, PASSWORD, PASSWORD_DATE) VALUES (1, 'digest', ?)",
                    Timestamp.valueOf("2025-12-31 23:59:59.123456789"));
        }
        convert();

        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement();
                ResultSet rs = statement.executeQuery("SELECT password_date FROM person_password")) {
            rs.next();
            assertEquals(123_457_000, rs.getObject(1, OffsetDateTime.class).getNano());
        }
    }

    @Test
    void restartsEverySequencePastTheCopiedRows() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            EngineData.populate(derby);
        }
        convert();

        try (Connection pg = postgres.connect()) {
            // Derby's next values were ahead of the largest ids: the third event, person and role were deleted.
            assertEquals(4, number(pg, "SELECT nextval('event_sequence')"));
            assertEquals(4, number(pg, "SELECT nextval('person_sequence')"));
            assertEquals(2, number(pg, "SELECT nextval('debug_usage_sequence')"));
            // Channel 1's Derby counter said 10 with messages up to 3; channel 2 had none.
            assertEquals(10, number(pg, "SELECT nextval('d_msq1')"));
            assertEquals(1, number(pg, "SELECT nextval('d_msq2')"));

            try (Statement statement = pg.createStatement()) {
                statement.executeUpdate("INSERT INTO rbac_role (name) VALUES ('new')");
                assertEquals(4, number(pg, "SELECT id FROM rbac_role WHERE name = 'new'"));
                statement.executeUpdate("INSERT INTO sentinel_monitor (threshold, \"key\") VALUES (1.5, 'k3')");
                assertEquals(11, number(pg, "SELECT MAX(id) FROM sentinel_monitor"));
                statement.executeUpdate("INSERT INTO plugin_log (message) VALUES ('d')");
                assertEquals(4, number(pg, "SELECT id FROM plugin_log WHERE message = 'd'"));
            }
        }
    }

    /**
     * Derby's counters behind the data: the largest copied id decides where each sequence starts.
     */
    @Test
    void startsASequencePastTheLargestIdWhenDerbysIsBehind() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            for (String name : new String[] { "first", "second" }) {
                derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) "
                        + "VALUES (NULL, ?, 'INFORMATION', 'SUCCESS', 1)", name);
            }
            derby.execute("ALTER TABLE EVENT ALTER COLUMN ID RESTART WITH 1");
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
            for (long id = 1; id <= 3; id++) {
                derby.execute("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) VALUES (?, 'server-1', true)", id);
            }
            derby.execute("UPDATE D_MSQ1 SET ID = 2");
        }
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals(3, number(pg, "SELECT nextval('event_sequence')"));
            assertEquals(4, number(pg, "SELECT nextval('d_msq1')"));
        }
    }

    /**
     * At the end the tool compares each table's row count with Derby and reads each sequence back.
     * A row deleted and a sequence moved behind its back are what that check reports.
     */
    @Test
    void theCheckAtTheEndReportsMissingRowsAndMovedSequences() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
            for (long id = 1; id <= 2; id++) {
                derby.execute("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) VALUES (?, 'server-1', true)", id);
            }
            derby.execute("CREATE TABLE plugin_log (message VARCHAR(10), id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
            derby.execute("INSERT INTO plugin_log (message) VALUES ('a')");
            derby.execute("INSERT INTO plugin_log (message) VALUES ('b')");
        }
        convert();

        try (DerbySource derby = DerbySource.open(derbyPath, null, null);
                PostgresTarget pg = PostgresTarget.open(postgres.url(), PostgresServer.user(), PostgresServer.password())) {
            Map<String, DerbyTable> derbyTables = derby.tables();
            Map<String, IdCounters.CopiedTable> copied = new LinkedHashMap<>();
            for (String name : List.of("PERSON", "D_M1", "PLUGIN_LOG")) {
                Map<String, String> columns = new LinkedHashMap<>();
                derbyTables.get(name).columnNames().forEach(column -> columns.put(column, Names.postgres(column)));
                copied.put(Names.postgres(name), new IdCounters.CopiedTable(derbyTables.get(name), columns, name.startsWith("PLUGIN_")));
            }
            List<IdCounters.Counter> counters = IdCounters.restart(pg, derby, copied,
                    List.of(new IdCounters.MessageSequence("d_m1", "D_MSQ1", "d_msq1")), List.of());
            assertEquals(List.of(), Conversion.differences(derby, pg, copied, counters, Map.of()));

            pg.execute("DELETE FROM d_m1 WHERE id = 2");
            // Already called at 3, it hands out 4: the value alone matches.
            pg.execute("SELECT setval('d_msq1', 3, true)");
            pg.execute("SELECT setval('plugin_log_id_seq', 1, false)");
            assertEquals(List.of("d_m1 has 2 rows in Derby and 1 in PostgreSQL", "sequence plugin_log_id_seq hands out 1 next, "
                    + "expected 3", "sequence d_msq1 hands out 4 next, expected 3"),
                    Conversion.differences(derby, pg, copied, counters, Map.of()));
        }
    }

    /**
     * Derby puts tables in a schema named after the user that created them, so a server with a
     * database.username in mirth.properties has its tables outside APP.
     */
    @Test
    void convertsADatabaseWhoseTablesAreInAnotherSchema() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath, "oie")) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'in schema OIE' WHERE NAME = 'smtp.auth'");
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of("SOURCE", "String"));
            derby.execute("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) VALUES (1, 'server-1', true)");
        }
        String output = convert();
        assertContains(output, "schema OIE");

        try (Connection pg = postgres.connect()) {
            assertEquals("in schema OIE", string(pg, "SELECT value FROM configuration WHERE name = 'smtp.auth'"));
            assertEquals(1, number(pg, "SELECT COUNT(*) FROM d_m1"));
        }
    }

    /**
     * The PostgreSQL tables are the same from 4.5.2 to 4.7.0, so a 4.5.2 database stays 4.5.2: the
     * same engine starts on it, and a later one upgrades it.
     */
    @Test
    void keepsTheVersionTheDerbyDatabaseRecords() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE SCHEMA_INFO SET VERSION = '4.5.2'");
        }
        assertContains(convert(), "Derby database: OIE 4.5.2");

        try (Connection pg = postgres.connect()) {
            assertEquals("4.5.2", string(pg, "SELECT version FROM schema_info"));
        }
    }

    /**
     * The rows a new server starts with (the admin user, default settings) come from Derby, not
     * from the engine's script.
     */
    @Test
    void leavesOutTheRowsTheEnginesScriptAdds() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE PERSON SET USERNAME = 'renamed-admin' WHERE ID = 1");
            derby.execute("DELETE FROM CONFIGURATION WHERE NAME = 'smtp.timeout'");
        }
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals(List.of("renamed-admin"), strings(pg, "SELECT username FROM person"));
            assertEquals(0, number(pg, "SELECT COUNT(*) FROM configuration WHERE name = 'smtp.timeout'"));
        }
    }

    /**
     * A database whose administrator set a statement timeout: the tool's own session lifts it, as
     * pg_dump and pg_restore do, so a long copy isn't cut off.
     */
    @Test
    void liftsTheDatabasesTimeoutsForItsOwnSession() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            EngineData.populate(derby);
        }
        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.execute("ALTER DATABASE " + Sql.quote(postgres.name()) + " SET statement_timeout = '1ms'");
        }
        assertContains(convert(), "The PostgreSQL database is ready.");
    }

    /**
     * 02:30 on 2026-03-08 doesn't exist in Chicago, but does in UTC, where an engine wrote it. Read
     * with --timezone America/Chicago, columns without a time zone still keep it exactly. (Derby
     * itself moves such a time an hour on when it stores it in a zone where it doesn't exist;
     * measured with 10.10.2.0.)
     */
    @Test
    void keepsAWallClockTimeInsideADaylightSavingGap() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of("SEEN_AT", "Timestamp"));
            derby.execute("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) VALUES (1, 'server-1', true)");
            derby.execute("INSERT INTO D_MM1 (ID, MESSAGE_ID, SERVER_ID, STATUS, CHAIN_ID, ORDER_ID) "
                    + "VALUES (0, 1, 'server-1', 'T', 0, 0)");
            derby.execute("INSERT INTO D_MCM1 (METADATA_ID, MESSAGE_ID, SEEN_AT) VALUES (0, 1, TIMESTAMP('2026-03-08 02:30:00'))");
            derby.execute("CREATE TABLE plugin_times (at_time TIMESTAMP, on_day DATE, at_hour TIME)");
            derby.execute("INSERT INTO plugin_times VALUES (TIMESTAMP('2026-03-08 02:30:00.5'), DATE('2026-03-08'), "
                    + "TIME('02:30:00'))");
        }
        TimeZone.setDefault(TimeZone.getTimeZone(CHICAGO));
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals("2026-03-08 02:30:00", string(pg, "SELECT \"SEEN_AT\"::text FROM d_mcm1"));
            assertEquals("2026-03-08 02:30:00.5 2026-03-08 02:30:00", string(pg,
                    "SELECT at_time::text || ' ' || on_day::text || ' ' || at_hour::text FROM plugin_times"));
        }
    }

    /**
     * Dates and times without a time zone come across as Derby shows them whatever the JVM's
     * locale, and before 1582 too: read through a calendar, a Thai locale's is Buddhist (2026 read
     * as 1483) and any calendar is Julian before 1582 (measured with Derby 10.10.2.0).
     */
    @Test
    void keepsDatesWhateverTheLocaleAndBefore1582() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_dates (on_day DATE, at_time TIMESTAMP)");
            derby.execute("INSERT INTO plugin_dates VALUES (DATE('2026-03-09'), TIMESTAMP('2026-03-09 10:00:00'))");
            derby.execute("INSERT INTO plugin_dates VALUES (DATE('0001-01-01'), TIMESTAMP('1500-06-01 12:00:00'))");
            derby.execute("INSERT INTO EVENT (DATE_CREATED, NAME, EVENT_LEVEL, OUTCOME, USER_ID) "
                    + "VALUES (TIMESTAMP('2026-03-09 10:00:00'), 'dated', 'INFORMATION', 'SUCCESS', 1)");
        }
        Locale locale = Locale.getDefault();
        Locale.setDefault(new Locale("th", "TH"));
        try {
            convert();
        } finally {
            Locale.setDefault(locale);
        }

        try (Connection pg = postgres.connect()) {
            assertEquals(List.of("0001-01-01 1500-06-01 12:00:00", "2026-03-09 2026-03-09 10:00:00"),
                    strings(pg, "SELECT on_day::text || ' ' || at_time::text FROM plugin_dates ORDER BY on_day"));
            // The engine's columns with a time zone: 10:00 in Chicago, daylight saving time since 2026-03-08.
            assertEquals("2026-03-09 15:00:00+00", string(pg, "SELECT (date_created AT TIME ZONE 'UTC')::text || '+00' "
                    + "FROM event WHERE name = 'dated'"));
        }
    }

    /**
     * An upgraded database has the columns later releases added at the end of their tables
     * (derby-3.0.3-3.1.0.sql adds PERSON.INDUSTRY), where a new 4.7.0 database, like PostgreSQL, has
     * them in the middle. The rows go across by column name.
     */
    @Test
    void copiesColumnsAnUpgradeAddedAtTheEnd() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("ALTER TABLE PERSON DROP COLUMN INDUSTRY");
            derby.execute("ALTER TABLE PERSON ADD COLUMN INDUSTRY VARCHAR(255) DEFAULT NULL");
            derby.execute("UPDATE PERSON SET ORGANIZATION = 'clinic', INDUSTRY = 'healthcare', EMAIL = 'admin@example.com' "
                    + "WHERE USERNAME = 'admin'");
        }
        List<String> columns = derbyColumns("PERSON");
        assertEquals("INDUSTRY", columns.get(columns.size() - 1), "Derby's last PERSON column");
        List<String> before = derbyContents().get("PERSON");
        convert();

        try (Connection pg = postgres.connect()) {
            assertEquals(before, TableContents.rows(pg, "public.person", postgresColumns(pg, "PERSON")));
            assertEquals("healthcare", string(pg, "SELECT industry FROM person WHERE username = 'admin'"));
        }
    }
}
