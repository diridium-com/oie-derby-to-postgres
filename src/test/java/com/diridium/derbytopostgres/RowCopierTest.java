// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.BatchUpdateException;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

class RowCopierTest {

    @Test
    void recognisesRunningOutOfMemoryReportedAsAnSqlException() {
        assertTrue(RowCopier.outOfMemory(new SQLException("Java exception: 'Java heap space: java.lang.OutOfMemoryError'.",
                "XJ001")));
        assertTrue(RowCopier.outOfMemory(new SQLException("General error", new OutOfMemoryError("Java heap space"))));
        assertFalse(RowCopier.outOfMemory(new SQLException("null value in column \"outcome\"", "23502")));
    }

    /**
     * A failed batch's own message quotes the statement and its values; the server's error, which
     * the driver chains to it, is what the tool shows.
     */
    @Test
    void showsTheServersErrorForAFailedBatch() {
        BatchUpdateException batch = new BatchUpdateException("Batch entry 0 INSERT INTO d_mc1 VALUES ('patient data') "
                + "was aborted", "23503", new int[0]);
        batch.setNextException(new SQLException("ERROR: insert or update on table \"d_mc1\" violates foreign key constraint"));
        assertEquals("ERROR: insert or update on table \"d_mc1\" violates foreign key constraint", RowCopier.message(batch));
        assertEquals("plain", RowCopier.message(new SQLException("plain")));
        SQLException chained = new SQLException("Derby's own error");
        chained.setNextException(new SQLException("more detail"));
        assertEquals("Derby's own error", RowCopier.message(chained), "only a failed batch is shown by its chained error");
    }
}
