// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.math.BigDecimal;
import java.sql.BatchUpdateException;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ObjLongConsumer;
import java.util.function.Supplier;

/**
 * Copies one table's rows from Derby to PostgreSQL, a row at a time from a forward-only cursor,
 * sent in batches, with a conversion chosen per column from the Derby type and the PostgreSQL type.
 * The caller commits.
 */
final class RowCopier {

    /** Rows per batch. */
    static final int BATCH_ROWS = 1000;
    /**
     * Bytes of text and binary values per batch, at most. A batch holds its values in memory until
     * it is sent, so a table of large attachments is sent a few rows at a time.
     */
    static final long BATCH_BYTES = 32L * 1024 * 1024;
    /** Rows between progress reports on a long table. */
    static final long PROGRESS_ROWS = 100_000;

    /**
     * Copies one column of the current row and returns the size of the value in bytes if it is text
     * or binary, otherwise 0.
     */
    @FunctionalInterface
    private interface ValueCopier {
        long copy(ResultSet from, int fromIndex, PreparedStatement to, int toIndex) throws SQLException, ConversionException;
    }

    private final DerbySource derby;
    private final PostgresTarget postgres;
    private final ZoneId zone;
    private final UnstorableCharacters unstorable;
    /** Told a table's name and the number of its rows read so far, every {@link #PROGRESS_ROWS} rows. */
    private final ObjLongConsumer<String> progress;
    /**
     * Reads a wall-clock date or time exactly. Measured with Derby 10.10.2.0, every other way moves
     * some values: the JVM's time zone moves a time inside a daylight saving gap an hour (Derby's
     * own text goes through it too), Calendar.getInstance follows the locale (a Thai locale's
     * calendar is Buddhist, so 2026 is read as 1483), and a GregorianCalendar is Julian before 1582
     * unless told otherwise. This one is UTC, which has no gaps, and Gregorian for every date.
     */
    private final GregorianCalendar wallClock = new GregorianCalendar(TimeZone.getTimeZone(ZoneOffset.UTC), Locale.ROOT);

    RowCopier(DerbySource derby, PostgresTarget postgres, ZoneId zone, UnstorableCharacters unstorable,
            ObjLongConsumer<String> progress) {
        this.derby = derby;
        this.postgres = postgres;
        this.zone = zone;
        this.unstorable = unstorable;
        this.progress = progress;
        wallClock.setGregorianChange(new Date(Long.MIN_VALUE));
    }

    /**
     * @param label the PostgreSQL table's final name, which messages use; the rows go into the name
     *        it has while the conversion runs ({@link TargetTables#current})
     * @param copied the Derby table, and the PostgreSQL name of each of its columns
     * @param targetTypes the PostgreSQL table's columns with their java.sql.Types codes
     * @param condition which rows to copy, or null for all of them
     * @return the number of rows copied
     */
    long copy(String label, IdCounters.CopiedTable copied, Map<String, Integer> targetTypes, String condition)
            throws SQLException, ConversionException {
        DerbyTable table = copied.derby();
        String target = TargetTables.current(label);
        List<String> targetColumns = table.columnNames().stream().map(copied.columns()::get).toList();
        String select = "SELECT " + Sql.quoteAll(table.columnNames()) + " FROM " + derby.qualified(table.name())
                + (condition == null ? "" : " WHERE " + condition);
        String insert = "INSERT INTO " + postgres.qualified(target) + " (" + Sql.quoteAll(targetColumns) + ") VALUES ("
                + String.join(", ", Collections.nCopies(targetColumns.size(), "?")) + ")";
        long sent = 0;
        try (Statement query = derby.connection().createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                ResultSet rs = query.executeQuery(select);
                PreparedStatement statement = postgres.connection().prepareStatement(insert)) {
            AtomicLong rowNumber = new AtomicLong();
            // A question names a row of the engine's tables by its primary key, ids and names, or by its
            // place where the table has none. A table made from Derby's catalog always has its rows named
            // by their place in the order Derby reads it: a plugin's key could be anything, such as a
            // patient identifier.
            Supplier<String> row = () -> copied.fromCatalog() ? "row " + rowNumber.get() : describeRow(table, rs, rowNumber.get());
            List<ValueCopier> copiers = new ArrayList<>();
            for (int i = 0; i < targetColumns.size(); i++) {
                String column = targetColumns.get(i);
                copiers.add(copier(table, table.columns().get(i), label, column, targetTypes.get(column), row));
            }

            int pendingRows = 0;
            long pendingBytes = 0;
            while (rs.next()) {
                if (rowNumber.incrementAndGet() % PROGRESS_ROWS == 0) {
                    progress.accept(label, rowNumber.get());
                }
                for (int i = 0; i < copiers.size(); i++) {
                    pendingBytes += copiers.get(i).copy(rs, i + 1, statement, i + 1);
                }
                statement.addBatch();
                pendingRows++;
                if (pendingRows == BATCH_ROWS || pendingBytes >= BATCH_BYTES) {
                    statement.executeBatch();
                    sent += pendingRows;
                    pendingRows = 0;
                    pendingBytes = 0;
                }
            }
            if (pendingRows > 0) {
                statement.executeBatch();
                sent += pendingRows;
            }
        } catch (SQLException e) {
            throw new ConversionException("Copying table " + label + " failed after " + sent + " of its rows had gone to "
                    + "PostgreSQL: " + message(e) + (outOfMemory(e) ? DerbyToPostgres.MORE_MEMORY : ""), e);
        }
        return sent;
    }

    /**
     * The error to show for a failure. A failed batch's own message quotes the statement with its
     * values, which for a message table is the whole message; the server's error is the one that
     * says what went wrong.
     */
    static String message(SQLException e) {
        SQLException next = e instanceof BatchUpdateException ? e.getNextException() : null;
        return (next != null ? next : e).getMessage();
    }

    /**
     * A driver can report running out of memory as an SQLException whose cause, or message, is the
     * error; Derby does.
     */
    static boolean outOfMemory(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof OutOfMemoryError || String.valueOf(t.getMessage()).contains("OutOfMemoryError")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The current row, by its primary key in Derby, or by its place in the table when it has none.
     */
    private static String describeRow(DerbyTable table, ResultSet rs, long rowNumber) {
        if (table.primaryKey() == null) {
            return "row " + rowNumber;
        }
        List<String> parts = new ArrayList<>();
        try {
            for (String column : table.primaryKey().columns()) {
                parts.add(column + " " + rs.getString(table.columnNames().indexOf(column) + 1));
            }
        } catch (SQLException e) {
            return "row " + rowNumber;
        }
        return String.join(", ", parts);
    }

    private ValueCopier copier(DerbyTable table, DerbyTable.Column column, String target, String targetColumn, int targetType,
            Supplier<String> row) throws ConversionException {
        int derbyType = column.jdbcType();

        // Derby stores some flags, such as PERSON.LOGGED_IN, as SMALLINT; the PostgreSQL tables have BOOLEAN.
        if (targetType == Types.BOOLEAN && derbyType != Types.BOOLEAN) {
            return (from, i, to, j) -> {
                long value = from.getLong(i);
                if (from.wasNull()) {
                    to.setNull(j, Types.BOOLEAN);
                } else {
                    to.setBoolean(j, value != 0);
                }
                return 0;
            };
        }

        return switch (derbyType) {
            // Derby keeps the wall-clock time the engine wrote in its Java time zone; reading it in
            // that zone gives the instant the engine meant, which TIMESTAMP WITH TIME ZONE stores.
            // A column without a time zone keeps the wall-clock time, as the engine writes it there. It,
            // DATE and TIME are read through wallClock.
            case Types.TIMESTAMP -> targetType == Types.TIMESTAMP_WITH_TIMEZONE ? (from, i, to, j) -> {
                Timestamp value = from.getTimestamp(i);
                to.setObject(j, value == null ? null : OffsetDateTime.ofInstant(value.toInstant(), zone),
                        Types.TIMESTAMP_WITH_TIMEZONE);
                return 0;
            } : (from, i, to, j) -> {
                Timestamp value = from.getTimestamp(i, wallClock);
                to.setObject(j, value == null ? null : LocalDateTime.ofInstant(value.toInstant(), ZoneOffset.UTC), Types.TIMESTAMP);
                return 0;
            };
            case Types.DATE -> (from, i, to, j) -> {
                Date value = from.getDate(i, wallClock);
                to.setObject(j, value == null ? null : LocalDate.ofInstant(Instant.ofEpochMilli(value.getTime()), ZoneOffset.UTC),
                        Types.DATE);
                return 0;
            };
            case Types.TIME -> (from, i, to, j) -> {
                Time value = from.getTime(i, wallClock);
                to.setObject(j, value == null ? null : LocalTime.ofInstant(Instant.ofEpochMilli(value.getTime()), ZoneOffset.UTC),
                        Types.TIME);
                return 0;
            };
            // Read whole as a String, as the engine writes text, which also lets the cursor move on:
            // Derby can read a CLOB only until it does.
            case Types.CLOB, Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR -> (from, i, to, j) -> {
                String value = unstorable.clean(from.getString(i), target, targetColumn, row);
                to.setString(j, value);
                return value == null ? 0 : 2L * value.length();
            };
            case Types.BLOB, Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> (from, i, to, j) -> {
                byte[] value = from.getBytes(i);
                to.setBytes(j, value);
                return value == null ? 0 : value.length;
            };
            case Types.DECIMAL, Types.NUMERIC -> (from, i, to, j) -> {
                BigDecimal value = from.getBigDecimal(i);
                to.setBigDecimal(j, value);
                return 0;
            };
            case Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.REAL, Types.DOUBLE, Types.FLOAT, Types.BOOLEAN ->
                (from, i, to, j) -> {
                    Object value = from.getObject(i);
                    if (value == null) {
                        to.setNull(j, targetType);
                    } else {
                        to.setObject(j, value);
                    }
                    return 0;
                };
            default -> throw GenericTables.unsupported(table, column);
        };
    }
}
