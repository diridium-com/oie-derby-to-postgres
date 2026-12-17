// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * How the tool opens and closes the Derby database: read-only, and shut down cleanly afterwards,
 * whether the database is converted or refused, so Derby leaves it as a stopped engine would. Derby
 * keeps a db.lck file in the folder while it has the database open.
 */
class DerbySourceTest {

    @TempDir
    Path temp;

    @BeforeAll
    static void quietDerby() {
        DerbyToPostgres.quietLibraries();
    }

    @Test
    void readsWithoutWriting() throws Exception {
        Path folder = temp.resolve("mirthdb");
        DerbyFixture.create(folder).close();
        try (DerbySource derby = DerbySource.open(folder, null, null); Statement statement = derby.connection().createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> statement.execute("INSERT INTO SCHEMA_INFO VALUES ('9.9.9')"));
            assertEquals("25502", e.getSQLState(), e.getMessage());
        }
    }

    @Test
    void shutsTheDatabaseDownWhenClosed() throws Exception {
        Path folder = temp.resolve("mirthdb");
        DerbyFixture.create(folder).close();
        assertFalse(Files.exists(folder.resolve("db.lck")), "the fixture shut the database down");
        try (DerbySource derby = DerbySource.open(folder, null, null)) {
            assertTrue(Files.exists(folder.resolve("db.lck")), "Derby has the database open");
        }
        assertFalse(Files.exists(folder.resolve("db.lck")), "the tool shut the database down");
    }

    @Test
    void shutsTheDatabaseDownWhenItRefusesIt() throws Exception {
        Path folder = temp.resolve("mirthdb");
        try (Connection connection = DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(folder) + ";create=true");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE SOMETHING (ID INTEGER)");
        }
        SQLException shutdown = assertThrows(SQLException.class,
                () -> DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(folder) + ";shutdown=true"));
        assertEquals("08006", shutdown.getSQLState(), shutdown.getMessage());

        ConversionException e = assertThrows(ConversionException.class, () -> DerbySource.open(folder, null, null));
        assertTrue(e.getMessage().contains("not an OIE database"), e.getMessage());
        assertFalse(e.getMessage().startsWith("Could not read the Derby database"), "the refusal keeps its own message: "
                + e.getMessage());
        assertFalse(Files.exists(folder.resolve("db.lck")), "the tool shut the database down");
    }
}
