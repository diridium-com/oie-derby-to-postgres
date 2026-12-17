// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * The PostgreSQL database being filled, in the schema the connection uses (current_schema()), as
 * the engine's connection does. The tool commits after each piece of work, a channel's tables or a
 * table's rows, because a single transaction holds a lock on every table, index and sequence it
 * creates until it ends, and PostgreSQL's lock table runs out at a few hundred channels (measured:
 * 500 channels failed with "out of shared memory" on PostgreSQL 18's default settings).
 */
final class PostgresTarget implements AutoCloseable {

    /**
     * A sequence's state as PostgreSQL stores it: the next nextval() returns lastValue when
     * isCalled is false.
     */
    record SequenceState(long lastValue, boolean isCalled) {}

    private final Connection connection;
    private final String schema;

    private PostgresTarget(Connection connection, String schema) {
        this.connection = connection;
        this.schema = schema;
    }

    /**
     * @param user null to take the user from the URL
     * @param password null to take the password from the URL
     */
    static PostgresTarget open(String url, String user, String password) throws SQLException, ConversionException {
        Properties properties = new Properties();
        if (user != null) {
            properties.setProperty("user", user);
        }
        if (password != null) {
            properties.setProperty("password", password);
        }
        // Sends each batch of inserts as multi-row INSERT statements.
        properties.setProperty("reWriteBatchedInserts", "true");
        // Keeps the values of a failed row out of error messages: by default the driver adds the
        // server's detail, which for a NOT NULL violation is "Failing row contains (...)", every
        // value in the row (measured with 42.7.12). The error still names the table and constraint.
        properties.setProperty("logServerErrorDetail", "false");
        Connection connection = DriverManager.getConnection(url, properties);
        try {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                // A long copy, or a question the tool waits on, must not end the transaction. pg_dump
                // and pg_restore set the same for their sessions; it lasts only for this one.
                statement.execute("SET statement_timeout = 0");
                statement.execute("SET lock_timeout = 0");
                statement.execute("SET idle_in_transaction_session_timeout = 0");
            }
            // Committed, so a rollback later can't undo them.
            connection.commit();
            String schema;
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("SELECT current_schema()")) {
                rs.next();
                schema = rs.getString(1);
            }
            if (schema == null) {
                throw new ConversionException("The PostgreSQL connection has no schema to create tables in: no schema on its "
                        + "search_path exists. Create the schema, or name one with currentSchema in the URL.");
            }
            return new PostgresTarget(connection, schema);
        } catch (SQLException | ConversionException | RuntimeException e) {
            try {
                connection.close();
            } catch (SQLException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    Connection connection() {
        return connection;
    }

    String schema() {
        return schema;
    }

    int majorVersion() throws SQLException {
        return connection.getMetaData().getDatabaseMajorVersion();
    }

    /**
     * For example "PostgreSQL 18.7, database mirthdb (encoding UTF8), schema public".
     */
    String describe() throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT current_database(), "
                        + "pg_encoding_to_char(encoding) FROM pg_database WHERE datname = current_database()")) {
            rs.next();
            return "PostgreSQL " + connection.getMetaData().getDatabaseProductVersion() + ", database " + rs.getString(1)
                    + " (encoding " + rs.getString(2) + "), schema " + schema;
        }
    }

    /**
     * Every table, sequence, view and other relation in the schema, by name.
     */
    List<String> relations() throws SQLException {
        return names("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'S', 'v', 'm', 'f') ORDER BY c.relname");
    }

    List<String> tableNames() throws SQLException {
        return names("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p') ORDER BY c.relname");
    }

    private List<String> names(String sql) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    /**
     * Every table's columns in order, with a java.sql.Types code for each column's type, as
     * {table: {column: type}}. The codes come from the type names: the driver reports boolean as
     * BIT and both timestamp types as TIMESTAMP (measured with 42.7.12).
     */
    Map<String, Map<String, Integer>> columnTypes() throws SQLException {
        Map<String, Map<String, Integer>> tables = new HashMap<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT c.relname, a.attname, t.typname FROM pg_attribute a "
                        + "JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "JOIN pg_type t ON t.oid = a.atttypid WHERE n.nspname = current_schema() "
                        + "AND c.relkind IN ('r', 'p') AND a.attnum > 0 AND NOT a.attisdropped ORDER BY c.relname, a.attnum")) {
            while (rs.next()) {
                tables.computeIfAbsent(rs.getString(1), t -> new LinkedHashMap<>()).put(rs.getString(2), jdbcType(rs.getString(3)));
            }
        }
        return tables;
    }

    static int jdbcType(String typeName) {
        return switch (typeName) {
            case "bool" -> Types.BOOLEAN;
            case "int2" -> Types.SMALLINT;
            case "int4" -> Types.INTEGER;
            case "int8" -> Types.BIGINT;
            case "numeric" -> Types.NUMERIC;
            case "float4" -> Types.REAL;
            case "float8" -> Types.DOUBLE;
            case "bpchar" -> Types.CHAR;
            case "varchar", "text" -> Types.VARCHAR;
            case "bytea" -> Types.BINARY;
            case "date" -> Types.DATE;
            case "time" -> Types.TIME;
            case "timestamp" -> Types.TIMESTAMP;
            case "timestamptz" -> Types.TIMESTAMP_WITH_TIMEZONE;
            default -> Types.OTHER;
        };
    }

    /**
     * The tables each table's foreign keys point at, as {table: [table]}.
     */
    Map<String, Set<String>> referencedTables() throws SQLException {
        Map<String, Set<String>> referenced = new HashMap<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT c.relname, p.relname FROM pg_constraint k "
                        + "JOIN pg_class c ON c.oid = k.conrelid JOIN pg_class p ON p.oid = k.confrelid "
                        + "JOIN pg_namespace n ON n.oid = c.relnamespace WHERE k.contype = 'f' AND n.nspname = current_schema()")) {
            while (rs.next()) {
                referenced.computeIfAbsent(rs.getString(1), t -> new LinkedHashSet<>()).add(rs.getString(2));
            }
        }
        return referenced;
    }

    /**
     * Each column whose default draws from a sequence, as {table: {column: sequence}}: the engine's
     * EVENT.ID from EVENT_SEQUENCE, for example, and the serial columns of tables made from Derby's
     * catalog. Read from the dependency PostgreSQL records between a default and its sequence; the
     * engine's sequences aren't owned by their columns, so pg_get_serial_sequence doesn't find them.
     */
    Map<String, Map<String, String>> sequenceDefaults() throws SQLException {
        Map<String, Map<String, String>> defaults = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT c.relname, a.attname, s.relname FROM pg_attrdef d "
                        + "JOIN pg_depend dep ON dep.classid = 'pg_attrdef'::regclass AND dep.objid = d.oid "
                        + "AND dep.refclassid = 'pg_class'::regclass "
                        + "JOIN pg_class s ON s.oid = dep.refobjid AND s.relkind = 'S' "
                        + "JOIN pg_class c ON c.oid = d.adrelid "
                        + "JOIN pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum "
                        + "JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = current_schema() "
                        + "ORDER BY c.relname, a.attnum")) {
            while (rs.next()) {
                defaults.computeIfAbsent(rs.getString(1), t -> new LinkedHashMap<>()).put(rs.getString(2), rs.getString(3));
            }
        }
        return defaults;
    }

    void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    long count(String table) throws SQLException {
        return singleLong("SELECT COUNT(*) FROM " + qualified(table));
    }

    /**
     * The largest value in a column, or 0 when the table is empty.
     */
    long max(String table, String column) throws SQLException {
        return singleLong("SELECT COALESCE(MAX(" + Sql.quote(column) + "), 0) FROM " + qualified(table));
    }

    private long singleLong(String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /**
     * Makes a sequence's next value {@code next}.
     */
    void restartSequence(String sequence, long next) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT setval(CAST(? AS regclass), ?, false)")) {
            statement.setString(1, qualified(sequence));
            statement.setLong(2, next);
            statement.executeQuery().close();
        }
    }

    SequenceState sequence(String sequence) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT last_value, is_called FROM " + qualified(sequence))) {
            rs.next();
            return new SequenceState(rs.getLong(1), rs.getBoolean(2));
        }
    }

    String qualified(String name) {
        return Sql.quote(schema) + "." + Sql.quote(name);
    }

    void commit() throws SQLException {
        connection.commit();
    }

    /**
     * Takes a lock, for as long as this session lasts, that only one conversion into this schema
     * can hold: a second one would find the first's tables and, when it stopped, drop them.
     *
     * @return false if another session holds it
     */
    boolean lockSchema() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))")) {
            statement.setString(1, "oie-derby-to-postgres " + schema);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                boolean locked = rs.getBoolean(1);
                connection.commit();
                return locked;
            }
        }
    }

    /**
     * Reads without a transaction around them, so a check of thousands of tables doesn't hold a
     * lock on each until it ends.
     */
    void autoCommit(boolean autoCommit) throws SQLException {
        connection.setAutoCommit(autoCommit);
    }

    /**
     * Drops every table and sequence in the schema, one at a time, each in its own transaction:
     * the tables and sequences the tool creates. Only for removing what the tool created in a
     * schema it found empty, and holds the lock for ({@link #lockSchema}).
     *
     * @param lastTable dropped last, after the sequences, so that a cleanup that stops partway
     *        leaves it, and with it the name that tells a rerun what it is looking at
     */
    void dropEverything(String lastTable) throws SQLException {
        if (connection.getAutoCommit()) {
            connection.setAutoCommit(false);
        } else {
            connection.rollback();
        }
        List<String> tables = tableNames();
        boolean hasLastTable = tables.remove(lastTable);
        for (String table : tables) {
            execute("DROP TABLE IF EXISTS " + qualified(table) + " CASCADE");
            connection.commit();
        }
        // The engine's sequences and the channels' aren't owned by a column, so dropping the tables leaves them.
        for (String sequence : names("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind = 'S' ORDER BY c.relname")) {
            execute("DROP SEQUENCE IF EXISTS " + qualified(sequence) + " CASCADE");
            connection.commit();
        }
        if (hasLastTable) {
            execute("DROP TABLE IF EXISTS " + qualified(lastTable) + " CASCADE");
            connection.commit();
        }
    }

    /**
     * Rolls back anything not committed, then closes the connection.
     */
    @Override
    public void close() {
        try {
            if (!connection.isClosed() && !connection.getAutoCommit()) {
                connection.rollback();
            }
        } catch (SQLException e) {
            // A connection that broke has nothing to roll back: PostgreSQL ends the transaction.
        }
        try {
            connection.close();
        } catch (SQLException e) {
            // Nothing left to do with it.
        }
    }
}
