// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the conversion tests share: an appdata folder holding the Derby database, named mirthdb as
 * in an installation, a new empty PostgreSQL database, and the JVM's zone set to Chicago, where the
 * engine is taken to have run.
 */
abstract class ConversionTestBase {

    static final ZoneId CHICAGO = ZoneId.of("America/Chicago");

    @TempDir
    Path temp;

    private TimeZone originalZone;
    Path derbyPath;
    PostgresServer.Database postgres;
    String acceptVersion;
    /** The Derby login to give, for a Derby database that requires one. */
    String fromUser;
    String fromPassword;
    /** The PostgreSQL password to give, or null for the test server's. */
    String toPassword;
    boolean dropUnfinishedConversion;

    @BeforeAll
    static void quietDerby() {
        DerbyToPostgres.quietLibraries();
    }

    @BeforeEach
    void setUp() throws Exception {
        originalZone = TimeZone.getDefault();
        // The engine wrote Derby's dates with setTimestamp in its own zone; so does the fixture.
        TimeZone.setDefault(TimeZone.getTimeZone(CHICAGO));
        derbyPath = Files.createDirectory(temp.resolve("appdata")).resolve("mirthdb");
        postgres = PostgresServer.newDatabase();
    }

    @AfterEach
    void tearDown() throws Exception {
        TimeZone.setDefault(originalZone);
        postgres.close();
    }

    String convert() throws ConversionException {
        return convert(null);
    }

    /**
     * @param answers what the user types when asked, or null for a run with no one to ask
     * @param options options to add, such as Options.DISCARD_EVENTS_WITHOUT_OUTCOME
     */
    String convert(String answers, String... options) throws ConversionException {
        return convertAnswering(answers == null ? null : new BufferedReader(new StringReader(answers)), options);
    }

    /**
     * @param answers where the user's answers come from, or null for a run with no one to ask
     */
    String convertAnswering(BufferedReader answers, String... options) throws ConversionException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new Conversion(options(options), new PrintStream(output, true, StandardCharsets.UTF_8), answers).run();
        return output.toString(StandardCharsets.UTF_8);
    }

    /**
     * The options a user would type for this test's databases, read the way the tool reads them.
     */
    Options options(String... extra) {
        List<String> args = new ArrayList<>(List.of("--from", derbyPath.toString(), "--to", postgres.url(),
                "--to-user", PostgresServer.user(), "--to-password", toPassword == null ? PostgresServer.password() : toPassword,
                "--timezone", CHICAGO.getId()));
        if (fromUser != null) {
            args.addAll(List.of(Options.FROM_USER, fromUser));
        }
        if (fromPassword != null) {
            args.addAll(List.of(Options.FROM_PASSWORD, fromPassword));
        }
        if (acceptVersion != null) {
            args.addAll(List.of("--accept-version", acceptVersion));
        }
        if (dropUnfinishedConversion) {
            args.add(Options.DROP_UNFINISHED_CONVERSION);
        }
        args.addAll(List.of(extra));
        try {
            return Options.parse(args.toArray(String[]::new));
        } catch (Options.UsageException e) {
            throw new AssertionError("the test's options: " + e.getMessage(), e);
        }
    }

    String assertRefused(String expected) {
        return assertRefused(expected, null);
    }

    String assertRefused(String expected, String answers, String... options) {
        ConversionException e = assertThrows(ConversionException.class, () -> convert(answers, options),
                "the conversion should have been refused");
        assertContains(e.getMessage(), expected);
        return e.getMessage();
    }

    static void assertContains(String actual, String expected) {
        assertTrue(actual.contains(expected), () -> "expected to find\n  " + expected + "\nin\n  " + actual);
    }

    static void assertLacks(String actual, String unexpected) {
        assertTrue(!actual.contains(unexpected), () -> "expected not to find\n  " + unexpected + "\nin\n  " + actual);
    }

    /**
     * The PostgreSQL database still has nothing in its schema: the tool wrote nothing, or removed
     * what it had written.
     */
    void assertNothingWritten() throws SQLException {
        try (Connection connection = postgres.connect()) {
            assertEquals(List.of(), strings(connection, "SELECT c.relname FROM pg_class c JOIN pg_namespace n "
                    + "ON n.oid = c.relnamespace WHERE n.nspname = 'public' ORDER BY c.relname"), "relations in public");
        }
    }

    void shutdownDerby() {
        try {
            DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(derbyPath) + ";shutdown=true");
        } catch (SQLException e) {
            assertEquals("08006", e.getSQLState(), e.getMessage());
        }
    }

    static long number(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static String string(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    static List<String> strings(Connection connection, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    /**
     * A Derby table's columns, by their names in PostgreSQL, in Derby's order: the same name where
     * PostgreSQL has it, as for custom metadata columns, otherwise the name {@link Names} gives it.
     */
    List<String> postgresColumns(Connection pg, String derbyTable) throws Exception {
        List<String> pgColumns = strings(pg, "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' "
                + "AND table_name = '" + Names.postgres(derbyTable) + "'");
        List<String> columns = new ArrayList<>();
        for (String column : derbyColumns(derbyTable)) {
            columns.add(pgColumns.contains(column) ? column : Names.postgres(column));
        }
        return columns;
    }

    Map<String, List<String>> derbyContents() throws Exception {
        Map<String, List<String>> contents = new LinkedHashMap<>();
        try (Connection derby = DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(derbyPath))) {
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = derby.getMetaData().getTables(null, "APP", null, new String[] { "TABLE" })) {
                while (rs.next()) {
                    tables.add(rs.getString("TABLE_NAME"));
                }
            }
            for (String table : tables) {
                contents.put(table, TableContents.rows(derby, "APP." + Sql.quote(table), columns(derby, "APP", table)));
            }
        }
        shutdownDerby();
        return contents;
    }

    List<String> derbyColumns(String table) throws Exception {
        try (Connection derby = DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(derbyPath))) {
            return columns(derby, "APP", table);
        } finally {
            shutdownDerby();
        }
    }

    static List<String> columns(Connection connection, String schema, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (ResultSet rs = connection.getMetaData().getColumns(null, schema, table, null)) {
            while (rs.next()) {
                if (table.equals(rs.getString("TABLE_NAME"))) {
                    columns.add(rs.getString("COLUMN_NAME"));
                }
            }
        }
        return columns;
    }

    /**
     * table.index, by PostgreSQL names, for each index Derby has in the APP schema: the ones that
     * back a constraint, or the others.
     */
    Set<String> derbyIndexes(boolean backingConstraints) throws Exception {
        Set<String> indexes = new TreeSet<>();
        try (Connection derby = DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(derbyPath));
                Statement statement = derby.createStatement();
                ResultSet rs = statement.executeQuery("SELECT t.TABLENAME, g.CONGLOMERATENAME FROM SYS.SYSCONGLOMERATES g "
                        + "JOIN SYS.SYSTABLES t ON g.TABLEID = t.TABLEID JOIN SYS.SYSSCHEMAS s ON t.SCHEMAID = s.SCHEMAID "
                        + "WHERE s.SCHEMANAME = 'APP' AND g.ISINDEX AND g.ISCONSTRAINT = " + backingConstraints)) {
            while (rs.next()) {
                indexes.add(Names.postgres(rs.getString(1)) + "." + Names.postgres(rs.getString(2)));
            }
        } finally {
            shutdownDerby();
        }
        assertFalse(indexes.isEmpty(), "Derby has indexes of this kind");
        return indexes;
    }
}
