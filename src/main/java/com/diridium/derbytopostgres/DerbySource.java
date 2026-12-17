// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import org.apache.derby.catalog.TypeDescriptor;

/**
 * The Derby database being converted, opened with the Derby release OIE 4.5.2 to 4.7.0 shipped
 * (10.10.2.0). No row is changed: the connection is read-only. Derby itself still
 * writes to the folder: its log, recovery after a crash, and (measured) some of its system tables
 * and the files of tables that had deleted rows.
 */
final class DerbySource implements AutoCloseable {

    private final Path folder;
    /** The login the database was opened with, which shutting it down needs too. */
    private final Properties login;
    private final Connection connection;
    private final String schema;

    private DerbySource(Path folder, Properties login, Connection connection, String schema) {
        this.folder = folder;
        this.login = login;
        this.connection = connection;
        this.schema = schema;
    }

    /**
     * @param user null for none: OIE doesn't turn on Derby's authentication
     * @param password null for none
     */
    static DerbySource open(Path folder, String user, String password) throws ConversionException {
        if (!Files.isRegularFile(folder.resolve("service.properties"))) {
            throw new ConversionException(folder + " is not a Derby database: it has no service.properties file.");
        }

        Properties login = new Properties();
        if (user != null) {
            login.setProperty("user", user);
        }
        if (password != null) {
            login.setProperty("password", password);
        }
        Connection connection;
        try {
            connection = DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(folder), login);
        } catch (SQLException e) {
            if (hasState(e, "XSDB6")) {
                throw new ConversionException("The Derby database at " + folder
                        + " is in use by another program. Stop the engine and run the tool again.", e);
            }
            if (hasState(e, "08004")) {
                throw new ConversionException("Derby refused the login to the database at " + folder + ": " + e.getMessage()
                        + " Give the login with " + Options.FROM_USER + " and " + Options.FROM_PASSWORD + ".", e);
            }
            throw new ConversionException("Could not open the Derby database at " + folder + ": " + e.getMessage(), e);
        }

        try {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            return new DerbySource(folder, login, connection, findEngineSchema(connection));
        } catch (SQLException | ConversionException e) {
            closeQuietly(connection);
            shutdown(folder, login);
            if (e instanceof ConversionException) {
                throw (ConversionException) e;
            }
            throw new ConversionException("Could not read the Derby database: " + e.getMessage(), e);
        }
    }

    /**
     * The schema that holds the engine's tables. Derby puts tables in a schema named after the user
     * that created them, APP when the user name is blank, as it is by default.
     */
    private static String findEngineSchema(Connection connection) throws SQLException, ConversionException {
        List<String> schemas = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT s.SCHEMANAME FROM SYS.SYSTABLES t "
                        + "JOIN SYS.SYSSCHEMAS s ON t.SCHEMAID = s.SCHEMAID "
                        + "WHERE t.TABLENAME = 'SCHEMA_INFO' AND t.TABLETYPE = 'T'")) {
            while (rs.next()) {
                schemas.add(rs.getString(1));
            }
        }
        if (schemas.isEmpty()) {
            throw new ConversionException("The Derby database has no SCHEMA_INFO table, so it is not an OIE database.");
        }
        if (schemas.size() > 1) {
            throw new ConversionException("The Derby database has a SCHEMA_INFO table in more than one schema " + schemas
                    + ", so the tool can't tell which one holds the engine's tables.");
        }
        return schemas.get(0);
    }

    String schema() {
        return schema;
    }

    Connection connection() {
        return connection;
    }

    String qualified(String table) {
        return Sql.quote(schema) + "." + Sql.quote(table);
    }

    String schemaVersion() throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT VERSION FROM " + qualified("SCHEMA_INFO"))) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    List<String> tableNames() throws SQLException {
        List<String> names = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT t.TABLENAME FROM SYS.SYSTABLES t "
                + "JOIN SYS.SYSSCHEMAS s ON t.SCHEMAID = s.SCHEMAID WHERE s.SCHEMANAME = ? AND t.TABLETYPE = 'T' "
                + "ORDER BY t.TABLENAME")) {
            statement.setString(1, schema);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    /**
     * Reads every table's catalog entry: the columns, identity values and unique constraints of all
     * tables in one query each, then the indexes, primary keys and foreign keys table by table, through
     * calls whose cost doesn't grow with the catalog.
     */
    Map<String, DerbyTable> tables() throws SQLException {
        Map<String, List<DerbyTable.Column>> columns = columns(identityNextValues());
        Map<String, Map<String, String>> uniqueConstraintIndexes = uniqueConstraintIndexes();
        Set<String> constraintIndexes = constraintIndexNames();
        DatabaseMetaData metaData = connection.getMetaData();

        Map<String, DerbyTable> tables = new LinkedHashMap<>();
        for (String name : tableNames()) {
            Map<String, List<IndexColumn>> indexColumns = indexColumns(metaData, name);
            tables.put(name, new DerbyTable(name, columns.getOrDefault(name, List.of()), primaryKey(metaData, name),
                    uniqueConstraints(uniqueConstraintIndexes.getOrDefault(name, Map.of()), indexColumns),
                    indexes(indexColumns, constraintIndexes), foreignKeys(metaData, name)));
        }
        return tables;
    }

    /**
     * Every column of every table in the schema, in column order, from one query of the system
     * tables. DatabaseMetaData.getColumns reads the whole catalog on every call, whatever table it
     * is asked for, and even a single call for the whole schema grows faster than the number of
     * columns, so on a database with a few hundred channels it is far too slow.
     * The values are the ones getColumns gives: the type's JDBC code and name, the precision of a
     * decimal or the width of anything else, the scale, nullability and the default.
     */
    private Map<String, List<DerbyTable.Column>> columns(Map<String, Map<String, Long>> identities) throws SQLException {
        Map<String, Map<Integer, DerbyTable.Column>> byTable = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT t.TABLENAME, c.COLUMNNAME, c.COLUMNNUMBER, "
                + "c.COLUMNDATATYPE, CAST(c.COLUMNDEFAULT AS VARCHAR(32672)) FROM SYS.SYSCOLUMNS c "
                + "JOIN SYS.SYSTABLES t ON c.REFERENCEID = t.TABLEID JOIN SYS.SYSSCHEMAS s ON t.SCHEMAID = s.SCHEMAID "
                + "WHERE s.SCHEMANAME = ? AND t.TABLETYPE = 'T'")) {
            statement.setString(1, schema);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String table = rs.getString(1);
                    String name = rs.getString(2);
                    TypeDescriptor type = (TypeDescriptor) rs.getObject(4);
                    int jdbcType = type.getJDBCTypeId();
                    boolean decimal = jdbcType == Types.DECIMAL || jdbcType == Types.NUMERIC;
                    Long nextIdentity = identities.getOrDefault(table, Map.of()).get(name);
                    byTable.computeIfAbsent(table, t -> new TreeMap<>()).put(rs.getInt(3), new DerbyTable.Column(name,
                            jdbcType, type.getTypeName(), decimal ? type.getPrecision() : type.getMaximumWidth(),
                            type.getScale(), type.isNullable(), nextIdentity == null ? rs.getString(5) : null, nextIdentity));
                }
            }
        }
        Map<String, List<DerbyTable.Column>> columns = new HashMap<>();
        byTable.forEach((table, byNumber) -> columns.put(table, List.copyOf(byNumber.values())));
        return columns;
    }

    /**
     * Identity columns and the value Derby would have generated next. That value can be ahead of the
     * largest id in the table, after deletes, rolled-back inserts or a crash.
     */
    private Map<String, Map<String, Long>> identityNextValues() throws SQLException {
        Map<String, Map<String, Long>> identities = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT t.TABLENAME, c.COLUMNNAME, c.AUTOINCREMENTVALUE FROM SYS.SYSCOLUMNS c "
                        + "JOIN SYS.SYSTABLES t ON c.REFERENCEID = t.TABLEID "
                        + "JOIN SYS.SYSSCHEMAS s ON t.SCHEMAID = s.SCHEMAID "
                        + "WHERE s.SCHEMANAME = ? AND c.AUTOINCREMENTINC IS NOT NULL")) {
            statement.setString(1, schema);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    identities.computeIfAbsent(rs.getString(1), t -> new HashMap<>()).put(rs.getString(2), rs.getLong(3));
                }
            }
        }
        return identities;
    }

    private DerbyTable.Key primaryKey(DatabaseMetaData metaData, String table) throws SQLException {
        String name = null;
        Map<Integer, String> columns = new TreeMap<>();
        try (ResultSet rs = metaData.getPrimaryKeys(null, schema, table)) {
            while (rs.next()) {
                name = rs.getString("PK_NAME");
                columns.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        return name == null ? null : new DerbyTable.Key(name, List.copyOf(columns.values()));
    }

    private record IndexColumn(boolean unique, String column, boolean descending) {}

    /**
     * Every index on the table, keyed by Derby's name for it, including the ones Derby made for
     * its constraints.
     */
    private Map<String, List<IndexColumn>> indexColumns(DatabaseMetaData metaData, String table) throws SQLException {
        Map<String, Map<Integer, IndexColumn>> byName = new LinkedHashMap<>();
        try (ResultSet rs = metaData.getIndexInfo(null, schema, table, false, true)) {
            while (rs.next()) {
                if (rs.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) {
                    continue;
                }
                byName.computeIfAbsent(rs.getString("INDEX_NAME"), n -> new TreeMap<>()).put(rs.getInt("ORDINAL_POSITION"),
                        new IndexColumn(!rs.getBoolean("NON_UNIQUE"), rs.getString("COLUMN_NAME"),
                                "D".equals(rs.getString("ASC_OR_DESC"))));
            }
        }
        Map<String, List<IndexColumn>> indexes = new LinkedHashMap<>();
        byName.forEach((name, columns) -> indexes.put(name, List.copyOf(columns.values())));
        return indexes;
    }

    /**
     * The indexes Derby created to back a primary key, unique or foreign key constraint. PostgreSQL
     * creates its own for the constraints, so these are not copied as indexes.
     */
    private Set<String> constraintIndexNames() throws SQLException {
        Set<String> names = new HashSet<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT g.CONGLOMERATENAME FROM SYS.SYSCONGLOMERATES g "
                + "JOIN SYS.SYSSCHEMAS s ON g.SCHEMAID = s.SCHEMAID WHERE s.SCHEMANAME = ? AND g.ISINDEX AND g.ISCONSTRAINT")) {
            statement.setString(1, schema);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    /**
     * Each table's unique constraints, by name, with the index Derby made for each, from one query:
     * the query's cost grows with the whole catalog, so one per table would add up as the tables do.
     */
    private Map<String, Map<String, String>> uniqueConstraintIndexes() throws SQLException {
        Map<String, Map<String, String>> byTable = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT t.TABLENAME, c.CONSTRAINTNAME, g.CONGLOMERATENAME "
                + "FROM SYS.SYSCONSTRAINTS c JOIN SYS.SYSTABLES t ON c.TABLEID = t.TABLEID "
                + "JOIN SYS.SYSSCHEMAS s ON t.SCHEMAID = s.SCHEMAID "
                + "JOIN SYS.SYSKEYS k ON k.CONSTRAINTID = c.CONSTRAINTID "
                + "JOIN SYS.SYSCONGLOMERATES g ON g.CONGLOMERATEID = k.CONGLOMERATEID "
                + "WHERE s.SCHEMANAME = ? AND c.TYPE = 'U'")) {
            statement.setString(1, schema);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    byTable.computeIfAbsent(rs.getString(1), t -> new TreeMap<>()).put(rs.getString(2), rs.getString(3));
                }
            }
        }
        return byTable;
    }

    private static List<DerbyTable.Key> uniqueConstraints(Map<String, String> constraintIndexes,
            Map<String, List<IndexColumn>> indexColumns) {
        List<DerbyTable.Key> keys = new ArrayList<>();
        constraintIndexes.forEach((name, index) -> keys.add(new DerbyTable.Key(name,
                indexColumns.getOrDefault(index, List.of()).stream().map(IndexColumn::column).toList())));
        return keys;
    }

    private static List<DerbyTable.Index> indexes(Map<String, List<IndexColumn>> indexColumns, Set<String> constraintIndexes) {
        List<DerbyTable.Index> indexes = new ArrayList<>();
        indexColumns.forEach((name, columns) -> {
            if (!constraintIndexes.contains(name)) {
                indexes.add(new DerbyTable.Index(name, columns.get(0).unique(),
                        columns.stream().map(IndexColumn::column).toList(),
                        columns.stream().map(IndexColumn::descending).toList()));
            }
        });
        return indexes;
    }

    private List<DerbyTable.ForeignKey> foreignKeys(DatabaseMetaData metaData, String table) throws SQLException {
        record Part(String referencedSchema, String referencedTable, String column, String referencedColumn, int deleteRule,
                int updateRule) {}
        Map<String, Map<Integer, Part>> byName = new LinkedHashMap<>();
        try (ResultSet rs = metaData.getImportedKeys(null, schema, table)) {
            while (rs.next()) {
                byName.computeIfAbsent(rs.getString("FK_NAME"), n -> new TreeMap<>()).put(rs.getInt("KEY_SEQ"),
                        new Part(rs.getString("PKTABLE_SCHEM"), rs.getString("PKTABLE_NAME"), rs.getString("FKCOLUMN_NAME"),
                                rs.getString("PKCOLUMN_NAME"), rs.getInt("DELETE_RULE"), rs.getInt("UPDATE_RULE")));
            }
        }
        List<DerbyTable.ForeignKey> keys = new ArrayList<>();
        byName.forEach((name, parts) -> {
            Part first = parts.values().iterator().next();
            String referenced = schema.equals(first.referencedSchema()) ? first.referencedTable()
                    : first.referencedSchema() + "." + first.referencedTable();
            keys.add(new DerbyTable.ForeignKey(name, parts.values().stream().map(Part::column).toList(), referenced,
                    parts.values().stream().map(Part::referencedColumn).toList(), first.deleteRule(), first.updateRule()));
        });
        return keys;
    }

    /**
     * @param condition which rows to count, or null for all of them
     */
    long count(String table, String condition) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM " + qualified(table)
                        + (condition == null ? "" : " WHERE " + condition))) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /**
     * The schema's sequences (CREATE SEQUENCE; the engine uses none, a plugin might), each with the
     * value it hands out next.
     */
    List<DerbySequence> sequences() throws SQLException, ConversionException {
        List<DerbySequence> sequences = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT q.SEQUENCENAME, q.SEQUENCEDATATYPE, "
                + "q.STARTVALUE, q.INCREMENT, q.MINIMUMVALUE, q.MAXIMUMVALUE, q.CYCLEOPTION FROM SYS.SYSSEQUENCES q "
                + "JOIN SYS.SYSSCHEMAS s ON q.SCHEMAID = s.SCHEMAID WHERE s.SCHEMANAME = ? ORDER BY q.SEQUENCENAME")) {
            statement.setString(1, schema);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    sequences.add(new DerbySequence(rs.getString(1), ((TypeDescriptor) rs.getObject(2)).getTypeName(),
                            rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), "Y".equals(rs.getString(7)), 0));
                }
            }
        }
        List<DerbySequence> withNext = new ArrayList<>();
        // Measured with Derby 10.10.2.0: in one transaction the 34th peek fails, and with a commit after
        // each, the reused statement can return the previous sequence's value. With autocommit on, each
        // peek is its own transaction, which gives the values a fresh connection gives.
        connection.setAutoCommit(true);
        try (PreparedStatement peek = connection.prepareStatement("VALUES SYSCS_UTIL.SYSCS_PEEK_AT_SEQUENCE(?, ?)")) {
            for (DerbySequence sequence : sequences) {
                peek.setString(1, schema);
                peek.setString(2, sequence.name());
                try (ResultSet rs = peek.executeQuery()) {
                    rs.next();
                    long next = rs.getLong(1);
                    if (rs.wasNull()) {
                        throw new ConversionException("Derby sequence " + sequence.name() + " has handed out its last value, "
                                + "and the tool can't copy a sequence that has.");
                    }
                    withNext.add(sequence.withNext(next));
                }
            }
        } finally {
            connection.setAutoCommit(false);
        }
        return withNext;
    }

    /**
     * The id a channel's message sequence table would hand out next; Derby keeps it in a one-row table.
     */
    long nextMessageId(String sequenceTable) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT MAX(ID) FROM " + qualified(sequenceTable))) {
            rs.next();
            long id = rs.getLong(1);
            return rs.wasNull() ? 1 : id;
        }
    }

    List<Long> longs(String sql) throws SQLException {
        List<Long> values = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getLong(1));
            }
        }
        return values;
    }

    @Override
    public void close() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            // Nothing was written; the connection is closed next either way.
        }
        closeQuietly(connection);
        shutdown(folder, login);
    }

    /**
     * Shuts the database down cleanly, so Derby leaves it as a stopped engine would. A successful
     * shutdown is reported as SQLState 08006.
     */
    private static void shutdown(Path folder, Properties login) {
        try {
            DriverManager.getConnection("jdbc:derby:" + Sql.urlPath(folder) + ";shutdown=true", login).close();
        } catch (SQLException e) {
            if (!"08006".equals(e.getSQLState())) {
                System.err.println("Warning: Derby did not shut down cleanly: " + e.getMessage());
            }
        }
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            // Closing is best effort here; the database shutdown that follows reports any problem.
        }
    }

    private static boolean hasState(SQLException e, String state) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlException) {
                for (SQLException next = sqlException; next != null; next = next.getNextException()) {
                    if (state.equals(next.getSQLState())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
