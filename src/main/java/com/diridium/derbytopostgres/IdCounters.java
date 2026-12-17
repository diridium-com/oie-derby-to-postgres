// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Moves every sequence in the new database past the copied rows. PostgreSQL does not advance a
 * sequence when rows are inserted with explicit ids, so without this the first new event, user or
 * message would reuse an id.
 *
 * A sequence behind an id column restarts at whichever is larger: the value Derby would have handed
 * out next, or one more than the largest copied id. Derby's value can be ahead after deletes or a
 * crash, and taking it keeps ids from ever being reused, as on Derby. A Derby sequence (CREATE
 * SEQUENCE) numbers no column and restarts at the value Derby would have handed out next.
 */
final class IdCounters {

    /**
     * A sequence and the value it was set to hand out next, so the check at the end can read it back.
     */
    record Counter(String sequence, long next) {}

    /**
     * A copied table: its Derby definition, the PostgreSQL name of each Derby column, and whether the
     * tool made it from Derby's catalog, as it makes a plugin's table, or from the engine's statements.
     */
    record CopiedTable(DerbyTable derby, Map<String, String> columns, boolean fromCatalog) {

        /**
         * The Derby column a PostgreSQL column was copied from, or null.
         */
        DerbyTable.Column derbyColumn(String postgresColumn) {
            return columns.entrySet().stream().filter(e -> e.getValue().equals(postgresColumn)).findFirst()
                    .map(e -> derby.column(e.getKey())).orElse(null);
        }
    }

    private IdCounters() {}

    /**
     * Each restart is committed on its own: a transaction holds a lock on every sequence it sets
     * until it ends, and an installation can have thousands.
     *
     * @param copied the copied tables, by PostgreSQL name
     * @param messageSequences each channel's message table (d_m&lt;n&gt;) with its Derby sequence table
     *        (D_MSQ&lt;n&gt;) and its PostgreSQL sequence (d_msq&lt;n&gt;)
     * @param derbySequences the Derby schema's own sequences, created in PostgreSQL under the names
     *        {@link Names} gives them
     */
    static List<Counter> restart(PostgresTarget postgres, DerbySource derby, Map<String, CopiedTable> copied,
            List<MessageSequence> messageSequences, List<DerbySequence> derbySequences) throws SQLException {
        List<Counter> counters = new ArrayList<>();

        // Columns whose default draws from a sequence: the engine's (EVENT.ID from EVENT_SEQUENCE, ...)
        // and the serial columns of the tables made from Derby's catalog.
        for (Map.Entry<String, Map<String, String>> table : postgres.sequenceDefaults().entrySet()) {
            for (Map.Entry<String, String> column : table.getValue().entrySet()) {
                CopiedTable copiedTable = copied.get(table.getKey());
                DerbyTable.Column derbyColumn = copiedTable == null ? null : copiedTable.derbyColumn(column.getKey());
                long derbyNext = derbyColumn != null && derbyColumn.isIdentity() ? derbyColumn.nextIdentityValue() : 1;
                long next = Math.max(derbyNext, postgres.max(table.getKey(), column.getKey()) + 1);
                postgres.restartSequence(column.getValue(), next);
                postgres.commit();
                counters.add(new Counter(column.getValue(), next));
            }
        }

        // Derby keeps each channel's next message id in a one-row table; PostgreSQL has a sequence.
        for (MessageSequence channel : messageSequences) {
            long next = Math.max(channel.derbyTable() != null ? derby.nextMessageId(channel.derbyTable()) : 1,
                    postgres.max(channel.messageTable(), "id") + 1);
            postgres.restartSequence(channel.sequence(), next);
            postgres.commit();
            counters.add(new Counter(channel.sequence(), next));
        }

        // A Derby sequence isn't tied to a column, so it hands out what Derby would have next.
        for (DerbySequence sequence : derbySequences) {
            String name = Names.postgres(sequence.name());
            postgres.restartSequence(name, sequence.next());
            postgres.commit();
            counters.add(new Counter(name, sequence.next()));
        }
        return counters;
    }

    /**
     * @param derbyTable the Derby table holding the next message id, or null if the Derby database has none
     */
    record MessageSequence(String messageTable, String derbyTable, String sequence) {}

    /**
     * Reads each sequence back and returns the ones that don't hand out the value they were set to.
     */
    static List<String> mismatches(PostgresTarget postgres, List<Counter> counters) throws SQLException {
        List<String> mismatches = new ArrayList<>();
        for (Counter counter : counters) {
            PostgresTarget.SequenceState state = postgres.sequence(counter.sequence());
            if (state.isCalled() || state.lastValue() != counter.next()) {
                mismatches.add("sequence " + counter.sequence() + " hands out "
                        + (state.isCalled() ? state.lastValue() + 1 : state.lastValue()) + " next, expected " + counter.next());
            }
        }
        return mismatches;
    }
}
