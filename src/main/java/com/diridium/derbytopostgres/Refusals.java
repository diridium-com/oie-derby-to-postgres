// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What stops the conversion before anything is written, each check with the message that says why.
 */
final class Refusals {

    /**
     * Derby schema versions the tool accepts, oldest first. Their tables are identical, on Derby and
     * on PostgreSQL, and no migration step runs between them (ServerMigrator has none for 4.6.0 or
     * 4.7.0). e2e/engines.txt lists the same releases, and SupportedVersionsTest checks it does.
     */
    static final List<String> SUPPORTED_VERSIONS = List.of("4.5.2", "4.6.0", "4.7.0");

    private Refusals() {}

    static String supportedVersionsText() {
        return versionsText(SUPPORTED_VERSIONS);
    }

    /**
     * For example "4.5.2, 4.6.0 or 4.7.0".
     */
    static String versionsText(List<String> versions) {
        int last = versions.size() - 1;
        return last == 0 ? versions.get(0) : String.join(", ", versions.subList(0, last)) + " or " + versions.get(last);
    }

    /**
     * Mistakes in --from that Derby would otherwise report in its own terms.
     */
    static void badFrom(Path from) throws ConversionException {
        if (from.toAbsolutePath().toString().contains(";")) {
            throw new ConversionException(from.toAbsolutePath() + " contains a semicolon, which Derby reads as the start of a "
                    + "setting. Move or rename the folder.");
        }
        if (!Files.exists(from)) {
            throw new ConversionException("The Derby database folder " + from + " does not exist.");
        }
        if (!Files.isDirectory(from)) {
            throw new ConversionException(from + " is a file. --from names the Derby database folder, normally appdata/mirthdb.");
        }
    }

    /**
     * Takes the schema's lock for this run (PostgresTarget.lockSchema), or stops because another
     * conversion into the same schema holds it. Everything that drops tables relies on the lock.
     */
    static void lockSchema(PostgresTarget postgres) throws SQLException, ConversionException {
        if (!postgres.lockSchema()) {
            throw new ConversionException("Another conversion into schema " + postgres.schema() + " of the PostgreSQL "
                    + "database holds its lock. Wait for it to finish, or end its PostgreSQL session, then run the tool "
                    + "again.");
        }
    }

    /**
     * The tool fills only an empty schema, so that it can remove everything it created if it stops.
     * A schema with the renamed CONFIGURATION table holds a conversion that didn't finish.
     */
    static void nonEmptySchema(PostgresTarget postgres) throws SQLException, ConversionException {
        List<String> existing = postgres.relations();
        if (existing.contains(TargetTables.UNFINISHED_CONFIGURATION)) {
            throw new ConversionException("Schema " + postgres.schema() + " of the PostgreSQL database holds a conversion that "
                    + "did not finish: its CONFIGURATION table is still named " + TargetTables.UNFINISHED_CONFIGURATION
                    + ", so the engine won't start on it. To drop everything in the schema and convert again, run the tool "
                    + "with " + Options.DROP_UNFINISHED_CONVERSION + ".");
        }
        if (!existing.isEmpty()) {
            throw new ConversionException("Schema " + postgres.schema() + " of the PostgreSQL database already has " + existing.size()
                    + " tables, sequences or views: " + String.join(", ", existing.subList(0, Math.min(5, existing.size())))
                    + (existing.size() > 5 ? ", ..." : "") + ". The tool fills only an empty database. Create a new one, or "
                    + "empty this one, then run the tool again.");
        }
    }

    /**
     * --accept-version lets through only a release from the oldest supported one on: the tool is
     * tested with the supported releases, and an older database is upgraded on Derby first.
     *
     * @param version the version SCHEMA_INFO records, or null when it records none
     * @param acceptVersion the version --accept-version names, or null
     */
    static void unsupportedVersion(String version, String acceptVersion) throws ConversionException {
        if (version == null) {
            throw new ConversionException("The Derby database records no OIE version: its SCHEMA_INFO table is empty. An "
                    + "engine that stopped during its first start leaves it so; start and stop the engine once, then convert.");
        }
        if (SUPPORTED_VERSIONS.contains(version)) {
            return;
        }
        String newest = SUPPORTED_VERSIONS.get(SUPPORTED_VERSIONS.size() - 1);
        if (olderThanSupported(version)) {
            throw new ConversionException("The Derby database is from OIE " + version + ", older than the releases the tool "
                    + "converts (" + supportedVersionsText() + "). Upgrade to " + newest + " on Derby, start and stop the engine "
                    + "once, then convert." + (version.equals(acceptVersion)
                            ? " --accept-version is for releases from " + SUPPORTED_VERSIONS.get(0) + " on." : ""));
        }
        if (version.equals(acceptVersion)) {
            return;
        }
        throw new ConversionException("The Derby database is from OIE " + version + ". The tool converts databases from "
                + supportedVersionsText() + ". For another release from " + SUPPORTED_VERSIONS.get(0) + " on whose tables "
                + "have the same columns, run the tool with --accept-version " + version + "; it still stops if one of the "
                + "engine's tables is missing, or has a column more or less.");
    }

    /**
     * Whether a version comes before the oldest the tool converts, compared number by number. A
     * version that isn't dotted numbers counts as not older.
     */
    static boolean olderThanSupported(String version) {
        int[] numbers = numbers(version);
        return numbers != null && Arrays.compare(numbers, numbers(SUPPORTED_VERSIONS.get(0))) < 0;
    }

    private static int[] numbers(String version) {
        String[] parts = version.split("\\.", -1);
        int[] numbers = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("[0-9]{1,9}")) {
                return null;
            }
            numbers[i] = Integer.parseInt(parts[i]);
        }
        return numbers;
    }

    /**
     * A table with something the tool can't carry over: a column type PostgreSQL can't store from
     * JDBC (Derby's XML, user-defined types), a column Derby computes, or a foreign key into another
     * schema.
     */
    static void whatCantBeCopied(Map<String, DerbyTable> derbyTables) throws ConversionException {
        for (DerbyTable table : derbyTables.values()) {
            for (DerbyTable.Column column : table.columns()) {
                GenericTables.type(table, column);
                if (column.defaultValue() != null && column.defaultValue().trim().toUpperCase(Locale.ROOT).startsWith("GENERATED")) {
                    throw new ConversionException("Column " + column.name() + " of table " + table.name()
                            + " is computed by Derby (" + column.defaultValue() + "), which the tool can't copy to PostgreSQL.");
                }
            }
            for (DerbyTable.ForeignKey key : table.foreignKeys()) {
                if (!derbyTables.containsKey(key.referencedTable())) {
                    throw new ConversionException("Table " + table.name() + " has a foreign key to " + key.referencedTable()
                            + ", which is outside the engine's schema. The tool copies only that schema.");
                }
            }
        }
    }

    /**
     * Two tables or sequences, or two columns of a table, that would get the same name in
     * PostgreSQL. Tables and sequences share one set of names there.
     */
    static void nameCollisions(Collection<DerbyTable> derbyTables, List<DerbySequence> sequences) throws ConversionException {
        Map<String, String> relations = new HashMap<>();
        for (DerbyTable table : derbyTables) {
            collision(relations, table.name(), "Tables or sequences ");
            Map<String, String> columns = new HashMap<>();
            for (String column : table.columnNames()) {
                collision(columns, column, "Columns of table " + table.name() + " ");
            }
        }
        for (DerbySequence sequence : sequences) {
            collision(relations, sequence.name(), "Tables or sequences ");
        }
    }

    private static void collision(Map<String, String> seen, String derbyName, String what) throws ConversionException {
        String name = Names.postgres(derbyName);
        String other = seen.putIfAbsent(name, derbyName);
        if (other != null) {
            throw new ConversionException(what + other + " and " + derbyName + " would both be named " + name + " in "
                    + "PostgreSQL, which keeps a name written without quotes in lower case, and only its first "
                    + Names.MAX_BYTES + " bytes. Rename one in Derby first.");
        }
    }
}
