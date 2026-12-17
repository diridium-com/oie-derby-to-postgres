// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.fail;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.UUID;

/**
 * The PostgreSQL server the tests convert into, named by three environment variables:
 * OIE_TEST_POSTGRES_SERVER, a JDBC URL ending in a slash, such as jdbc:postgresql://127.0.0.1:5432/,
 * and OIE_TEST_POSTGRES_USER and OIE_TEST_POSTGRES_PASSWORD, a user that may create databases. Each
 * test gets a new, empty database of its own, dropped afterwards.
 *
 * Without the variables the tests fail rather than skip, so a build that passes has run them.
 */
final class PostgresServer {

    private PostgresServer() {}

    record Database(String name, String url) implements AutoCloseable {

        Connection connect() throws SQLException {
            return DriverManager.getConnection(url, user(), password());
        }

        @Override
        public void close() throws SQLException {
            try (Connection admin = admin(); Statement statement = admin.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + Sql.quote(name) + " WITH (FORCE)");
            }
        }
    }

    static Database newDatabase() throws SQLException {
        String name = "derbytopg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toLowerCase(Locale.ROOT);
        try (Connection admin = admin(); Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + Sql.quote(name) + " ENCODING 'UTF8' TEMPLATE template0");
        }
        return new Database(name, server() + name);
    }

    static String user() {
        return setting("OIE_TEST_POSTGRES_USER");
    }

    static String password() {
        return setting("OIE_TEST_POSTGRES_PASSWORD");
    }

    private static Connection admin() throws SQLException {
        return DriverManager.getConnection(server() + "postgres", user(), password());
    }

    private static String server() {
        String server = setting("OIE_TEST_POSTGRES_SERVER");
        if (!server.startsWith(Options.URL_PREFIX) || !server.endsWith("/")) {
            fail("OIE_TEST_POSTGRES_SERVER must be a JDBC URL ending in a slash, such as jdbc:postgresql://127.0.0.1:5432/");
        }
        return server;
    }

    private static String setting(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            fail(name + " is not set. The tests need a PostgreSQL server: set OIE_TEST_POSTGRES_SERVER, "
                    + "OIE_TEST_POSTGRES_USER and OIE_TEST_POSTGRES_PASSWORD (see README.md, Building).");
        }
        return value;
    }
}
