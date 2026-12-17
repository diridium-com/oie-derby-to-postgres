// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The tables in PostgreSQL: the engine's, from its own script; each channel's, from Donkey's
 * statements; and the others, from Derby's catalog. Each piece is committed as it is made. Also the
 * plan for copying rows into them.
 */
final class TargetTables {

    static final String CONFIGURATION = "configuration";
    /**
     * CONFIGURATION's name until the conversion finishes. The engine creates its tables when
     * CONFIGURATION is missing (ServerMigrator.initDatabase), and that fails on the tables that are
     * already there.
     */
    static final String UNFINISHED_CONFIGURATION = "configuration_conversion_unfinished";
    private static final String SCHEMA_INFO = "schema_info";
    private static final String STARTUP_LOCK = "STARTUP_LOCK";
    private static final Set<String> BASE_METADATA_COLUMNS = Set.of("METADATA_ID", "MESSAGE_ID");

    /**
     * What create built: the tables to copy, by PostgreSQL name and parents first; each with its
     * Derby table and column names; the PostgreSQL column types; the tables made from Derby's
     * catalog; each channel's message id sequence; and the Derby schema's own sequences.
     */
    record Layout(List<String> copyOrder, Map<String, IdCounters.CopiedTable> copied, Map<String, Map<String, Integer>> columnTypes,
            List<DerbyTable> genericTables, List<IdCounters.MessageSequence> messageSequences, List<DerbySequence> sequences) {}

    private final DerbySource derby;
    private final PostgresTarget postgres;

    TargetTables(DerbySource derby, PostgresTarget postgres) {
        this.derby = derby;
        this.postgres = postgres;
    }

    /**
     * The table's name in PostgreSQL while the conversion runs: CONFIGURATION has another until the end.
     */
    static String current(String table) {
        return table.equals(CONFIGURATION) ? UNFINISHED_CONFIGURATION : table;
    }

    Layout create(Map<String, DerbyTable> derbyTables, List<DerbySequence> sequences, String version)
            throws SQLException, ConversionException {
        List<String> serverTables = createEngineTables(derbyTables, version);
        Map<String, String> derbyNames = new HashMap<>();
        for (String name : derbyTables.keySet()) {
            derbyNames.put(Names.postgres(name), name);
        }
        for (String table : serverTables) {
            if (!derbyNames.containsKey(table)) {
                throw new ConversionException("The Derby database has no " + table.toUpperCase(Locale.ROOT) + " table, which "
                        + "every OIE " + Refusals.supportedVersionsText() + " database has.");
            }
        }
        Set<String> sequenceTables = new HashSet<>();
        List<IdCounters.MessageSequence> messageSequences = createChannelTables(derbyTables, sequenceTables);
        List<DerbyTable> genericTables = createGenericTables(derbyTables, sequenceTables, sequences);

        // Copy every table Derby has, except SCHEMA_INFO, and only if both sides have the same columns.
        Map<String, Map<String, Integer>> columnTypes = postgres.columnTypes();
        columnTypes.put(CONFIGURATION, columnTypes.remove(UNFINISHED_CONFIGURATION));
        Set<String> fromCatalog = new HashSet<>();
        genericTables.forEach(table -> fromCatalog.add(table.name()));
        Map<String, IdCounters.CopiedTable> copied = new LinkedHashMap<>();
        for (String table : columnTypes.keySet()) {
            String derbyName = derbyNames.get(table);
            if (!table.equals(SCHEMA_INFO) && derbyName != null) {
                DerbyTable derbyTable = derbyTables.get(derbyName);
                copied.put(table, new IdCounters.CopiedTable(derbyTable, columnNames(derbyTable, columnTypes.get(table).keySet()),
                        fromCatalog.contains(derbyName)));
            }
        }
        List<String> copyOrder = TableOrder.parentsFirst(parents(new TreeSet<>(copied.keySet()), postgres.referencedTables()));
        return new Layout(copyOrder, copied, columnTypes, genericTables, messageSequences, sequences);
    }

    /**
     * The engine's tables, from its own script, minus the rows a new server starts with (the admin
     * user, default settings), with CONFIGURATION renamed until the end. SCHEMA_INFO keeps its row.
     *
     * @return the engine's tables, by the names the script gives them
     */
    private List<String> createEngineTables(Map<String, DerbyTable> derbyTables, String version)
            throws SQLException, ConversionException {
        runEngineScript(EngineScript.DATABASE);
        if (derbyTables.containsKey(STARTUP_LOCK)) {
            runEngineScript(EngineScript.STARTUP_LOCK_TABLE);
        }
        List<String> serverTables = postgres.tableNames();
        List<String> deleteOrder = new ArrayList<>(TableOrder.parentsFirst(parents(serverTables, postgres.referencedTables())));
        Collections.reverse(deleteOrder);
        for (String table : deleteOrder) {
            if (!table.equals(SCHEMA_INFO)) {
                postgres.execute("DELETE FROM " + postgres.qualified(table));
            }
        }
        postgres.execute("ALTER TABLE " + postgres.qualified(CONFIGURATION) + " RENAME TO " + UNFINISHED_CONFIGURATION);
        // The database keeps the version it had on Derby. The tables are the same from 4.5.2 to 4.7.0,
        // so the same engine starts on it, and a later engine upgrades it as it upgrades any database.
        try (PreparedStatement statement = postgres.connection().prepareStatement("UPDATE " + postgres.qualified(SCHEMA_INFO)
                + " SET version = ?")) {
            statement.setString(1, version);
            if (statement.executeUpdate() != 1) {
                throw new ConversionException("The engine's PostgreSQL script left no single SCHEMA_INFO row to set the version in.");
            }
        }
        postgres.commit();
        return serverTables;
    }

    /**
     * Each channel's message tables, from Donkey's statements, with its custom metadata columns,
     * committed one channel at a time.
     *
     * @param sequenceTables filled with the Derby tables that hold each channel's next message id
     */
    private List<IdCounters.MessageSequence> createChannelTables(Map<String, DerbyTable> derbyTables, Set<String> sequenceTables)
            throws SQLException, ConversionException {
        Connection connection = postgres.connection();
        ChannelTables channels = new ChannelTables("postgres.xml");
        channels.createChannelsTable(connection);
        postgres.commit();
        List<IdCounters.MessageSequence> messageSequences = new ArrayList<>();
        if (!derbyTables.containsKey(ChannelTables.CHANNELS_TABLE)) {
            return messageSequences;
        }
        for (long id : derby.longs("SELECT LOCAL_CHANNEL_ID FROM " + derby.qualified(ChannelTables.CHANNELS_TABLE)
                + " ORDER BY LOCAL_CHANNEL_ID")) {
            channels.createChannel(connection, id);
            DerbyTable customMetaData = derbyTables.get("D_MCM" + id);
            if (customMetaData != null) {
                for (DerbyTable.Column column : customMetaData.columns()) {
                    if (!BASE_METADATA_COLUMNS.contains(column.name())) {
                        channels.addCustomMetaDataColumn(connection, id, column.name(), ChannelTables.customMetaDataType(id, column));
                    }
                }
            }
            postgres.commit();
            String sequenceTable = "D_MSQ" + id;
            sequenceTables.add(sequenceTable);
            messageSequences.add(new IdCounters.MessageSequence("d_m" + id,
                    derbyTables.containsKey(sequenceTable) ? sequenceTable : null, "d_msq" + id));
        }
        return messageSequences;
    }

    /**
     * Everything else in the schema: plugin tables, any table a user made, and Derby's sequences.
     */
    private List<DerbyTable> createGenericTables(Map<String, DerbyTable> derbyTables, Set<String> sequenceTables,
            List<DerbySequence> sequences) throws SQLException, ConversionException {
        Set<String> engineTables = new HashSet<>(postgres.tableNames());
        engineTables.add(CONFIGURATION);
        List<DerbyTable> genericTables = new ArrayList<>();
        for (DerbyTable table : derbyTables.values()) {
            if (!engineTables.contains(Names.postgres(table.name())) && !sequenceTables.contains(table.name())) {
                genericTables.add(table);
            }
        }
        for (DerbyTable table : genericTables) {
            executeFor(table.name(), GenericTables.createTable(table));
            postgres.commit();
        }
        for (DerbySequence sequence : sequences) {
            executeFor(sequence.name(), GenericTables.createSequence(sequence));
            postgres.commit();
        }
        return genericTables;
    }

    /**
     * Indexes and foreign keys for the tables made from Derby's catalog, now that the rows are in.
     */
    void finishGenericTables(Layout layout) throws SQLException, ConversionException {
        boolean nullsNotDistinct = GenericTables.hasNullsNotDistinct(postgres.majorVersion());
        for (DerbyTable table : layout.genericTables()) {
            for (String statement : GenericTables.createIndexes(table, nullsNotDistinct)) {
                executeFor(table.name(), statement);
                postgres.commit();
            }
        }
        for (DerbyTable table : layout.genericTables()) {
            for (String statement : GenericTables.addForeignKeys(table, TargetTables::current)) {
                executeFor(table.name(), statement);
                postgres.commit();
            }
        }
    }

    private void runEngineScript(String script) throws ConversionException {
        List<String> statements;
        try {
            statements = EngineScript.statements(script);
        } catch (IOException e) {
            throw new ConversionException("Could not read the engine's script " + script + ": " + e.getMessage(), e);
        }
        for (String statement : statements) {
            try {
                postgres.execute(statement);
            } catch (SQLException e) {
                throw new ConversionException("Creating the engine's tables failed: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Each Derby column's name in the PostgreSQL table: the same name where the table has it, as for
     * custom metadata columns, otherwise the name {@link Names} gives it.
     */
    private static Map<String, String> columnNames(DerbyTable table, Set<String> postgresColumns) throws ConversionException {
        Map<String, String> columns = new LinkedHashMap<>();
        for (String column : table.columnNames()) {
            String name = postgresColumns.contains(column) ? column : Names.postgres(column);
            if (postgresColumns.contains(name)) {
                columns.put(column, name);
            }
        }
        Set<String> derbyOnly = new TreeSet<>(table.columnNames());
        derbyOnly.removeAll(columns.keySet());
        Set<String> postgresOnly = new TreeSet<>(postgresColumns);
        postgresOnly.removeAll(columns.values());
        if (!derbyOnly.isEmpty() || !postgresOnly.isEmpty()) {
            throw new ConversionException("Table " + table.name() + " differs between the Derby database and the engine's "
                    + "PostgreSQL definition: only in Derby " + derbyOnly + ", only in PostgreSQL " + postgresOnly + ".");
        }
        return columns;
    }

    /**
     * Runs a statement built from Derby's catalog, naming the table or sequence if PostgreSQL
     * refuses it.
     */
    private void executeFor(String name, String sql) throws ConversionException {
        try {
            postgres.execute(sql);
        } catch (SQLException e) {
            throw new ConversionException("PostgreSQL refused a statement for " + name + ", built from Derby's definition: "
                    + e.getMessage(), e);
        }
    }

    private static Map<String, Set<String>> parents(Collection<String> tables, Map<String, Set<String>> referenced) {
        Map<String, Set<String>> parents = new LinkedHashMap<>();
        for (String table : tables) {
            parents.put(table, referenced.getOrDefault(current(table), Set.of()));
        }
        return parents;
    }
}
