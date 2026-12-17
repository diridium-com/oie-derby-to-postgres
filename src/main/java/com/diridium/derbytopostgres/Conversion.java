// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * One conversion, start to finish. The tool commits after each piece of work (PostgresTarget says
 * why), so two things stand in for a single transaction. The engine's CONFIGURATION table keeps
 * another name until the last commit: an engine started on a half-built database finds no
 * CONFIGURATION, runs its create script, fails on the first table, and doesn't start. And if the
 * conversion stops, the tool drops everything it created, which it can because it starts only in
 * an empty schema that it holds a lock on.
 */
final class Conversion {

    static final String CLEANED_UP = "The tool removed the tables it had created, so the PostgreSQL database is empty again.";

    private static final String EVENT = "EVENT";

    private final Options options;
    private final PrintStream out;
    private final BufferedReader answers;
    /** Whether the tool is writing, from the first table to the last commit; a failure then means removing it all. */
    private boolean writing;

    /**
     * @param answers where the user's answers come from, or null when no one can be asked, as when
     *        the tool runs from a script
     */
    Conversion(Options options, PrintStream out, BufferedReader answers) {
        this.options = options;
        this.out = out;
        this.answers = answers;
    }

    void run() throws ConversionException {
        Refusals.badFrom(options.from());

        // Derby's getTimestamp reads the JVM's default time zone. (PostgreSQL is sent each instant
        // with its offset, or the wall-clock time, so its session time zone doesn't matter.)
        TimeZone.setDefault(TimeZone.getTimeZone(options.timeZone()));
        out.println("Dates in the Derby database are read as " + options.timeZone() + " time.");

        UnstorableCharacters unstorable = new UnstorableCharacters(options.replaceUnstorableCharacters(), this::confirmed);
        try (PostgresTarget postgres = connect()) {
            try {
                out.println("Connected to " + postgres.describe() + ".");
                Refusals.lockSchema(postgres);
                if (options.dropUnfinishedConversion() && postgres.relations().contains(TargetTables.UNFINISHED_CONFIGURATION)) {
                    out.println("Dropping what a conversion that did not finish left in schema " + postgres.schema() + ".");
                    postgres.dropEverything(TargetTables.UNFINISHED_CONFIGURATION);
                }
                Refusals.nonEmptySchema(postgres);
            } catch (SQLException e) {
                throw new ConversionException(e.getMessage(), e);
            }
            try {
                convert(postgres, unstorable);
            } catch (ConversionException e) {
                throw stopped(postgres, e.getMessage(), e.getCause());
            } catch (SQLException e) {
                throw stopped(postgres, e.getMessage(), e);
            } catch (OutOfMemoryError e) {
                throw stopped(postgres, e + DerbyToPostgres.MORE_MEMORY, e);
            } catch (RuntimeException | Error e) {
                throw stopped(postgres, "Unexpected error: " + e, e);
            }
        }

        out.println();
        out.println("The PostgreSQL database is ready.");
        reportReplacements(unstorable);
        out.println("Next, as the README says: in conf/mirth.properties set database to postgres, and database.url, "
                + "database.username and database.password for this database, then start the engine. The Derby database "
                + "is left where it was.");
    }

    /**
     * The failure to report. If the tool was writing, it first drops what it created, and the
     * message says whether that worked.
     */
    private ConversionException stopped(PostgresTarget postgres, String message, Throwable cause) {
        if (!writing) {
            return new ConversionException(message, cause);
        }
        try {
            postgres.dropEverything(TargetTables.UNFINISHED_CONFIGURATION);
            return new ConversionException(message + System.lineSeparator() + CLEANED_UP, cause);
        } catch (SQLException e) {
            ConversionException failure = new ConversionException(message + System.lineSeparator() + "The tool could not "
                    + "remove the tables it had created (" + e.getMessage() + "). Run it again with "
                    + Options.DROP_UNFINISHED_CONVERSION + ", or create a new database. Until then the engine won't start on "
                    + "it: its CONFIGURATION table is named " + TargetTables.UNFINISHED_CONFIGURATION + ".", cause);
            failure.addSuppressed(e);
            return failure;
        }
    }

    private PostgresTarget connect() throws ConversionException {
        try {
            return PostgresTarget.open(options.to(), options.toUser(), options.toPassword());
        } catch (SQLException e) {
            throw new ConversionException("Could not connect to PostgreSQL: " + e.getMessage(), e);
        }
    }

    private void convert(PostgresTarget postgres, UnstorableCharacters unstorable) throws ConversionException, SQLException {
        out.println("Opening the Derby database at " + options.from() + ". If the engine was not stopped cleanly, "
                + "Derby recovers the database first, which can take a while.");
        try (DerbySource derby = DerbySource.open(options.from(), options.fromUser(), options.fromPassword())) {
            String version = derby.schemaVersion();
            Refusals.unsupportedVersion(version, options.acceptVersion());
            Map<String, DerbyTable> derbyTables = derby.tables();
            List<DerbySequence> sequences = derby.sequences();
            out.println("Derby database: OIE " + version + ", schema " + derby.schema() + ", " + derbyTables.size() + " tables"
                    + (sequences.isEmpty() ? "" : ", " + sequences.size() + " sequences") + ".");
            Refusals.whatCantBeCopied(derbyTables);
            Refusals.nameCollisions(derbyTables.values(), sequences);
            Map<String, String> rowsToCopy = derbyTables.containsKey(EVENT) ? eventsWithoutOutcome(derby) : Map.of();

            // Derby's recovery and the question above can take a while: the schema is checked again.
            Refusals.nonEmptySchema(postgres);
            writing = true;
            TargetTables tables = new TargetTables(derby, postgres);
            TargetTables.Layout layout = tables.create(derbyTables, sequences, version);
            copyRows(derby, postgres, layout, rowsToCopy, unstorable);
            if (!layout.genericTables().isEmpty()) {
                out.println("Adding indexes and foreign keys to " + layout.genericTables().size() + " tables made from Derby's "
                        + "catalog.");
            }
            tables.finishGenericTables(layout);
            out.println("Setting the sequences, then checking every table against Derby.");
            List<IdCounters.Counter> counters = IdCounters.restart(postgres, derby, layout.copied(), layout.messageSequences(),
                    layout.sequences());

            List<String> problems;
            postgres.autoCommit(true);
            try {
                problems = differences(derby, postgres, layout.copied(), counters, rowsToCopy);
            } finally {
                postgres.autoCommit(false);
            }
            if (!problems.isEmpty()) {
                throw new ConversionException("The PostgreSQL database does not match the Derby database: "
                        + String.join("; ", problems) + ".");
            }

            // The last commit: from here the engine starts on the database.
            postgres.execute("ALTER TABLE " + postgres.qualified(TargetTables.UNFINISHED_CONFIGURATION) + " RENAME TO "
                    + TargetTables.CONFIGURATION);
            postgres.commit();
            writing = false;
            out.println("Checked: every table has the same number of rows as in Derby"
                    + (rowsToCopy.isEmpty() ? "" : ", apart from the rows left out") + ", and every sequence hands out "
                    + "the next id.");
        }
    }

    /**
     * Events with no outcome. Derby's EVENT table allows them; the engine's PostgreSQL table, like
     * its table on every other database it supports, does not, and the engine never writes one. They
     * are left out only if the user says so, before anything is written.
     *
     * @return the rows of each table to copy, as a condition, for the tables not copied whole
     */
    private Map<String, String> eventsWithoutOutcome(DerbySource derby) throws SQLException, ConversionException {
        long count = derby.count(EVENT, "OUTCOME IS NULL");
        if (count == 0) {
            return Map.of();
        }
        out.println("Found " + events(count) + " without an outcome, which the engine's PostgreSQL table refuses:");
        try (Statement statement = derby.connection().createStatement();
                ResultSet rs = statement.executeQuery("SELECT ID, DATE_CREATED, NAME FROM " + derby.qualified(EVENT)
                        + " WHERE OUTCOME IS NULL ORDER BY ID FETCH FIRST 5 ROWS ONLY")) {
            while (rs.next()) {
                String name = rs.getString(3);
                out.println("  event " + rs.getLong(1) + ", " + rs.getTimestamp(2) + ", "
                        + (name.length() > 80 ? name.substring(0, 80) + "..." : name));
            }
        }
        if (!options.discardEventsWithoutOutcome() && !confirmed("Leave out the events without an outcome? [y/N] ")) {
            throw new ConversionException("Stopped because of " + events(count) + " without an outcome. To convert without "
                    + "them, answer y when the tool asks, or add " + Options.DISCARD_EVENTS_WITHOUT_OUTCOME + ".");
        }
        out.println("Leaving out " + events(count) + " without an outcome.");
        return Map.of(EVENT, "OUTCOME IS NOT NULL");
    }

    private static String events(long count) {
        return String.format("%,d event%s", count, count == 1 ? "" : "s");
    }

    /**
     * Asks a yes or no question; no answer, or no one to ask, is a no.
     */
    private boolean confirmed(String question) {
        if (answers == null) {
            return false;
        }
        out.print(question);
        out.flush();
        try {
            String answer = answers.readLine();
            return answer != null && (answer.trim().equalsIgnoreCase("y") || answer.trim().equalsIgnoreCase("yes"));
        } catch (IOException e) {
            out.println();
            out.println("Could not read the answer (" + e.getMessage() + "), so it counts as no.");
            return false;
        }
    }

    /**
     * Each table's rows, committed one table at a time.
     */
    private void copyRows(DerbySource derby, PostgresTarget postgres, TargetTables.Layout layout, Map<String, String> rowsToCopy,
            UnstorableCharacters unstorable) throws SQLException, ConversionException {
        RowCopier copier = new RowCopier(derby, postgres, options.timeZone(), unstorable,
                (table, soFar) -> out.println(String.format("  %-40s %,15d rows so far", table, soFar)));
        long total = 0;
        for (String table : layout.copyOrder()) {
            IdCounters.CopiedTable copied = layout.copied().get(table);
            long rows = copier.copy(table, copied, layout.columnTypes().get(table), rowsToCopy.get(copied.derby().name()));
            postgres.commit();
            total += rows;
            out.println(String.format("  %-40s %,15d rows", table, rows));
        }
        out.println(String.format("Copied %,d rows from %d tables.", total, layout.copyOrder().size()));
    }

    /**
     * Each table whose row count in PostgreSQL differs from the number of Derby rows it was to get,
     * and each sequence that doesn't hand out the value it was set to. Runs before CONFIGURATION gets
     * its name back.
     *
     * @param copied the copied tables, by their final PostgreSQL names
     * @param rowsToCopy the rows each Derby table was to give, as a condition, for the tables not copied whole
     */
    static List<String> differences(DerbySource derby, PostgresTarget postgres, Map<String, IdCounters.CopiedTable> copied,
            List<IdCounters.Counter> counters, Map<String, String> rowsToCopy) throws SQLException {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, IdCounters.CopiedTable> table : copied.entrySet()) {
            String derbyName = table.getValue().derby().name();
            String name = TargetTables.current(table.getKey());
            long derbyRows = derby.count(derbyName, rowsToCopy.get(derbyName));
            long postgresRows = postgres.count(name);
            if (derbyRows != postgresRows) {
                problems.add(table.getKey() + " has " + derbyRows + " rows in Derby and " + postgresRows + " in PostgreSQL");
            }
        }
        problems.addAll(IdCounters.mismatches(postgres, counters));
        return problems;
    }

    private void reportReplacements(UnstorableCharacters unstorable) {
        if (unstorable.characters() == 0) {
            return;
        }
        long values = unstorable.valuesPerTable().values().stream().mapToLong(Long::longValue).sum();
        out.println(String.format("Replaced %,d character%s PostgreSQL can't store with U+FFFD, in %,d value%s:",
                unstorable.characters(), unstorable.characters() == 1 ? "" : "s", values, values == 1 ? "" : "s"));
        unstorable.valuesPerTable().forEach((table, count) -> out.println(String.format("  %-40s %,15d values", table, count)));
    }
}
