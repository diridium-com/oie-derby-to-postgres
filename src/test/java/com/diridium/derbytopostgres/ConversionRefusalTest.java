// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * The databases the tool refuses, and what it leaves in PostgreSQL when it does: nothing, whether
 * it refuses before writing or stops halfway.
 */
class ConversionRefusalTest extends ConversionTestBase {

    /**
     * An older release's tables differ from the ones the tool creates, so --accept-version doesn't
     * let it through.
     */
    @Test
    void refusesAnOlderDatabaseEvenWhenTold() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE SCHEMA_INFO SET VERSION = '4.4.0'");
        }
        String message = assertRefused("The Derby database is from OIE 4.4.0, older than the releases the tool converts "
                + "(4.5.2, 4.6.0 or 4.7.0). Upgrade to 4.7.0 on Derby");
        assertLacks(message, "--accept-version");
        assertLacks(message, Conversion.CLEANED_UP);
        assertNothingWritten();
        acceptVersion = "4.4.0";
        assertContains(assertRefused("older than the releases the tool converts"), "--accept-version is for releases from 4.5.2 on.");
        assertNothingWritten();
    }

    /**
     * A first start that stopped before it wrote the version leaves SCHEMA_INFO empty.
     */
    @Test
    void refusesADatabaseThatRecordsNoVersion() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("DELETE FROM SCHEMA_INFO");
        }
        assertContains(assertRefused("The Derby database records no OIE version"), "start and stop the engine once");
        assertNothingWritten();
    }

    /**
     * A version the tool doesn't list, such as a 4.7 maintenance release, converts only when the
     * user names it.
     */
    @Test
    void convertsAnUnlistedVersionOnlyWhenTold() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE SCHEMA_INFO SET VERSION = '4.7.1'");
        }
        acceptVersion = "4.7.2";
        assertRefused("run the tool with --accept-version 4.7.1");
        assertNothingWritten();
        acceptVersion = "4.7.1";
        assertContains(convert(), "Derby database: OIE 4.7.1");
        try (Connection pg = postgres.connect()) {
            assertEquals("4.7.1", string(pg, "SELECT version FROM schema_info"));
        }
    }

    @Test
    void refusesADatabaseThatAlreadyHasTables() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.execute("CREATE TABLE leftover (id INTEGER)");
            statement.execute("INSERT INTO leftover VALUES (7)");
        }
        assertRefused("Schema public of the PostgreSQL database already has 1 tables, sequences or views: "
                + "leftover. The tool fills only an empty database.");
        try (Connection pg = postgres.connect()) {
            assertEquals(List.of("leftover"), strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"));
            assertEquals(7, number(pg, "SELECT id FROM leftover"));
        }
    }

    /**
     * A conversion that was killed leaves its tables, with CONFIGURATION under another name. The tool
     * says so, and leaves them alone.
     */
    @Test
    void refusesADatabaseAnUnfinishedConversionLeft() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.execute("CREATE TABLE " + TargetTables.UNFINISHED_CONFIGURATION + " (category VARCHAR(255))");
            statement.execute("CREATE TABLE event (id INTEGER)");
        }
        String message = assertRefused("holds a conversion that did not finish");
        assertContains(message, TargetTables.UNFINISHED_CONFIGURATION);
        assertContains(message, "run the tool with --drop-unfinished-conversion");
        try (Connection pg = postgres.connect()) {
            assertEquals(2, number(pg, "SELECT COUNT(*) FROM pg_tables WHERE schemaname = 'public'"));
        }

        dropUnfinishedConversion = true;
        assertContains(convert(), "Dropping what a conversion that did not finish left in schema public.");
        try (Connection pg = postgres.connect()) {
            assertEquals("x", string(pg, "SELECT value FROM configuration WHERE name = 'smtp.auth'"));
        }
    }

    /**
     * The option drops only an unfinished conversion: other tables still stop the tool.
     */
    @Test
    void dropsNothingButAnUnfinishedConversion() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        try (Connection pg = postgres.connect(); Statement statement = pg.createStatement()) {
            statement.execute("CREATE TABLE leftover (id INTEGER)");
        }
        dropUnfinishedConversion = true;
        assertRefused("already has 1 tables, sequences or views: leftover");
        try (Connection pg = postgres.connect()) {
            assertEquals(List.of("leftover"), strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"));
        }
    }

    /**
     * The lock comes before the drop: a second run with the option leaves the first run's tables,
     * marker included, while the first holds the lock.
     */
    @Test
    void dropsNothingWhileAnotherConversionHoldsTheLock() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        try (PostgresTarget other = PostgresTarget.open(postgres.url(), PostgresServer.user(), PostgresServer.password())) {
            assertTrue(other.lockSchema());
            other.execute("CREATE TABLE " + TargetTables.UNFINISHED_CONFIGURATION + " (category VARCHAR(255))");
            other.commit();
            dropUnfinishedConversion = true;
            assertRefused("holds its lock");
            try (Connection pg = postgres.connect()) {
                assertEquals(List.of(TargetTables.UNFINISHED_CONFIGURATION),
                        strings(pg, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"));
            }
        }
    }

    /**
     * Two conversions into one schema would drop each other's tables when one stopped.
     */
    @Test
    void refusesASchemaAnotherConversionIsFilling() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        try (PostgresTarget other = PostgresTarget.open(postgres.url(), PostgresServer.user(), PostgresServer.password())) {
            assertTrue(other.lockSchema());
            assertRefused("Another conversion into schema public of the PostgreSQL database holds its lock.");
        }
        assertNothingWritten();
        assertContains(convert(), "The PostgreSQL database is ready.");
    }

    @Test
    void refusesToConvertIntoADatabaseItAlreadyFilled() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        convert();
        assertRefused("already has");
        try (Connection pg = postgres.connect()) {
            assertEquals("x", string(pg, "SELECT value FROM configuration WHERE name = 'smtp.auth'"));
        }
    }

    @Test
    void reportsALoginPostgreSqlRefuses() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("UPDATE CONFIGURATION SET VALUE = 'x' WHERE NAME = 'smtp.auth'");
        }
        toPassword = "wrong password";
        assertContains(assertRefused("Could not connect to PostgreSQL:"), "password authentication failed");
        assertNothingWritten();
    }

    /**
     * OIE doesn't turn on Derby's authentication, but an administrator can. Derby then refuses the
     * tool's login until it is given one.
     */
    @Test
    void asksForTheDerbyLoginWhenDerbyRequiresOne() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CALL SYSCS_UTIL.SYSCS_SET_DATABASE_PROPERTY('derby.user.oieadmin', 'secret')");
            derby.execute("CALL SYSCS_UTIL.SYSCS_SET_DATABASE_PROPERTY('derby.authentication.provider', 'BUILTIN')");
            derby.execute("CALL SYSCS_UTIL.SYSCS_SET_DATABASE_PROPERTY('derby.connection.requireAuthentication', 'true')");
        }
        assertContains(assertRefused("Derby refused the login"), "Give the login with --from-user and --from-password.");
        assertNothingWritten();
        fromUser = "oieadmin";
        fromPassword = "secret";
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream err = System.err;
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
        try {
            assertContains(convert(), "The PostgreSQL database is ready.");
        } finally {
            System.setErr(err);
        }
        // Derby's shutdown needs the login too.
        assertLacks(errors.toString(StandardCharsets.UTF_8), "did not shut down cleanly");
    }

    @Test
    void refusesAColumnTypePostgreSqlCantStore() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TYPE PLUGIN_THING EXTERNAL NAME 'java.util.ArrayList' LANGUAGE JAVA");
            derby.execute("CREATE TABLE PLUGIN_DATA (ID INTEGER, THING PLUGIN_THING)");
        }
        assertRefused("THING of table PLUGIN_DATA");
        assertNothingWritten();
    }

    @Test
    void refusesAColumnDerbyComputes() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE PLUGIN_CALC (A INTEGER, B INTEGER GENERATED ALWAYS AS (A * 2))");
        }
        assertRefused("Column B of table PLUGIN_CALC is computed by Derby");
        assertNothingWritten();
    }

    @Test
    void refusesAForeignKeyIntoAnotherSchema() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE SCHEMA OTHER");
            derby.execute("CREATE TABLE OTHER.PARENT (ID INTEGER NOT NULL PRIMARY KEY)");
            derby.execute("CREATE TABLE PLUGIN_CHILD (PARENT_ID INTEGER REFERENCES OTHER.PARENT (ID))");
        }
        assertRefused("Table PLUGIN_CHILD has a foreign key to OTHER.PARENT");
        assertNothingWritten();
    }

    @Test
    void refusesSchemaInfoInTwoSchemas() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE SCHEMA OTHER");
            derby.execute("CREATE TABLE OTHER.SCHEMA_INFO (VERSION VARCHAR(40))");
        }
        assertRefused("more than one schema");
        assertNothingWritten();
    }

    /**
     * A table written without quotes and one written in quotes in lower case are two tables in
     * Derby and one name in PostgreSQL.
     */
    @Test
    void refusesTwoTablesThatWouldGetTheSameName() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_state (ID INTEGER)");
            derby.execute("CREATE TABLE \"plugin_state\" (ID INTEGER)");
        }
        assertRefused("would both be named plugin_state in PostgreSQL");
        assertNothingWritten();
    }

    /**
     * A database that went through other upgrades than OIE's can have columns the engine's
     * PostgreSQL tables lack, or lack some they have. The tool stops before copying any rows.
     */
    @Test
    void refusesAnEngineTableWithAColumnPostgreSqlDoesNotHave() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("ALTER TABLE CONFIGURATION ADD COLUMN NOTE VARCHAR(40)");
        }
        String message = assertRefused("Table CONFIGURATION differs");
        assertContains(message, "only in Derby [NOTE]");
        assertNothingWritten();
    }

    @Test
    void refusesAnEngineTableMissingAColumnPostgreSqlHas() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("ALTER TABLE PERSON DROP COLUMN INDUSTRY");
        }
        assertContains(assertRefused("Table PERSON differs"), "only in PostgreSQL [industry]");
        assertNothingWritten();
    }

    @Test
    void refusesADatabaseMissingAnEngineTable() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("DROP TABLE DEBUGGER_USAGE");
        }
        assertRefused("The Derby database has no DEBUGGER_USAGE table");
        assertNothingWritten();
    }

    @Test
    void refusesSomethingThatIsNotAnOieDatabase() throws Exception {
        try (Connection derby = DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(derbyPath) + ";create=true");
                Statement statement = derby.createStatement()) {
            statement.execute("CREATE TABLE SOMETHING (ID INTEGER)");
        }
        shutdownDerby();
        assertRefused("not an OIE database");
        assertNothingWritten();
    }

    @Test
    void refusesAFolderThatIsNotADerbyDatabase() throws Exception {
        Files.createDirectories(derbyPath);
        assertRefused("not a Derby database");
    }

    @Test
    void reportsADerbyDatabaseDerbyCannotOpen() throws Exception {
        Files.createDirectories(derbyPath);
        Files.writeString(derbyPath.resolve("service.properties"), "damaged\n");
        assertLacks(assertRefused("Could not open the Derby database"), "in use");
        assertNothingWritten();
    }

    /**
     * The engine still running is the likeliest mistake. Derby refuses a database another JVM has
     * booted, and the tool says what to do about it.
     */
    @Test
    void refusesADerbyDatabaseAnotherProgramHasOpen() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
        }
        Path errors = temp.resolve("holder-errors.txt");
        String classPath = String.join(File.pathSeparator, codeLocation(Class.forName("org.apache.derby.jdbc.EmbeddedDriver")),
                codeLocation(HoldDerbyOpen.class));
        Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", classPath, HoldDerbyOpen.class.getName(),
                "jdbc:derby:" + Sql.urlPath(derbyPath))
                .directory(temp.toFile()).redirectError(errors.toFile()).start();
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("open", output.readLine(), () -> "the other JVM opened the database; its errors: " + read(errors));
            assertContains(assertRefused("is in use by another program"), "Stop the engine");
            assertNothingWritten();
        } finally {
            holder.getOutputStream().close();
            assertTrue(holder.waitFor(1, TimeUnit.MINUTES), "the other JVM closed the database");
        }
    }

    /**
     * A row PostgreSQL won't take stops the conversion, and the tool removes what it had created.
     * Derby keeps a channel's keys even through Remove All Messages, so a content row without its
     * connector message needs a key someone dropped by hand.
     */
    @Test
    void aFailedCopyLeavesNothingBehind() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of());
            derby.execute("INSERT INTO CONFIGURATION (CATEGORY, NAME, VALUE) VALUES ('core', 'copied.first', 'yes')");
            derby.execute("ALTER TABLE D_MC1 DROP CONSTRAINT D_MC1_FKEY");
            derby.execute("INSERT INTO D_MC1 (METADATA_ID, MESSAGE_ID, CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) "
                    + "VALUES (0, 99, 1, 'orphan message text', false, 'HL7V2')");
        }
        String message = assertRefused("Copying table d_mc1 failed after 0 of its rows had gone to PostgreSQL");
        assertContains(message, "violates foreign key constraint");
        assertContains(message, Conversion.CLEANED_UP);
        assertLacks(message, "orphan message text");
        assertLacks(message, DerbyToPostgres.MORE_MEMORY.trim());
        assertNothingWritten();
    }

    @Test
    void refusesADerbyFolderThatDoesNotExist() throws Exception {
        assertRefused("The Derby database folder " + derbyPath + " does not exist.");
        assertNothingWritten();
    }

    @Test
    void refusesAFileAsTheDerbyFolder() throws Exception {
        Files.write(derbyPath, new byte[0]);
        assertRefused(derbyPath + " is a file.");
        assertNothingWritten();
    }

    /**
     * Derby reads a semicolon in a URL as the start of a setting.
     */
    @Test
    void refusesASemicolonInThePath() throws Exception {
        derbyPath = Files.createDirectory(derbyPath.resolveSibling("a;b")).resolve("mirthdb");
        assertRefused("contains a semicolon");
    }

    private static String codeLocation(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (Exception e) {
            return e.toString();
        }
    }
}
