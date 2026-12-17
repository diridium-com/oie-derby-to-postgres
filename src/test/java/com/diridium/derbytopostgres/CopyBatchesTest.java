// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.PreparedStatement;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * How rows go to PostgreSQL: in batches of 1,000 rows or 32 MiB of text and binary values,
 * whichever comes first, with a progress line every 100,000 rows. When a batch fails, the message
 * says how many of the table's rows had gone before it, which is how these tests see the batches.
 */
class CopyBatchesTest extends ConversionTestBase {

    private static final String CHANNEL = "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01";

    @Test
    void reportsProgressEveryHundredThousandRows() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.execute("CREATE TABLE plugin_rows (n INTEGER)");
            try (PreparedStatement insert = derby.connection.prepareStatement("INSERT INTO plugin_rows (n) VALUES (?)")) {
                for (int n = 1; n <= 100_000; n++) {
                    insert.setInt(1, n);
                    insert.addBatch();
                    if (n % 10_000 == 0) {
                        insert.executeBatch();
                    }
                }
            }
            derby.connection.commit();
        }
        String output = convert();
        assertEquals(1, output.split("rows so far", -1).length - 1, output);
        assertContains(output, String.format("  %-40s %,15d rows so far", "plugin_rows", 100_000));
    }

    @Test
    void sendsTheRowsAThousandAtATime() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, CHANNEL, Map.of());
            messages(derby, 1_500, "message text");
            orphanContent(derby);
        }
        assertRefused("Copying table d_mc1 failed after 1000 of its rows had gone to PostgreSQL");
        assertNothingWritten();
    }

    /**
     * Text counts two bytes a character, so two values of 8 MiB characters make 32 MiB exactly, and
     * the batch goes then.
     */
    @Test
    void sendsABatchWhenItsTextReaches32MiB() throws Exception {
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, CHANNEL, Map.of());
            messages(derby, 2, "x".repeat(8 * 1024 * 1024));
            orphanContent(derby);
        }
        assertRefused("Copying table d_mc1 failed after 2 of its rows had gone to PostgreSQL");
    }

    @Test
    void sendsABatchWhenItsBinaryValuesPass32MiB() throws Exception {
        byte[] attachment = new byte[12 * 1024 * 1024];
        try (DerbyFixture derby = DerbyFixture.create(derbyPath)) {
            derby.addChannel(1, CHANNEL, Map.of());
            messages(derby, 1, "message text");
            derby.execute("ALTER TABLE D_MA1 DROP CONSTRAINT D_MA1_FKEY");
            for (int i = 1; i <= 3; i++) {
                derby.execute("INSERT INTO D_MA1 (ID, MESSAGE_ID, SEGMENT_ID, ATTACHMENT_SIZE, CONTENT) VALUES (?, 1, 1, ?, ?)",
                        "a" + i, attachment.length, attachment);
            }
            // An attachment of a message that doesn't exist; PostgreSQL's foreign key refuses it.
            derby.execute("INSERT INTO D_MA1 (ID, MESSAGE_ID, SEGMENT_ID, ATTACHMENT_SIZE, CONTENT) VALUES ('orphan', 99999, 1, 1, ?)",
                    new byte[1]);
        }
        assertRefused("Copying table d_ma1 failed after 3 of its rows had gone to PostgreSQL");
    }

    /**
     * Messages 1 to count on channel 1, each with one content row holding content and no data type.
     */
    private static void messages(DerbyFixture derby, int count, String content) throws Exception {
        try (PreparedStatement message = derby.connection.prepareStatement("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) "
                + "VALUES (?, 'server-1', true)");
                PreparedStatement connector = derby.connection.prepareStatement("INSERT INTO D_MM1 (ID, MESSAGE_ID, SERVER_ID, "
                        + "STATUS, CHAIN_ID, ORDER_ID) VALUES (0, ?, 'server-1', 'T', 0, 0)");
                PreparedStatement contentRow = derby.connection.prepareStatement("INSERT INTO D_MC1 (METADATA_ID, MESSAGE_ID, "
                        + "CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) VALUES (0, ?, 1, ?, false, NULL)")) {
            for (long id = 1; id <= count; id++) {
                message.setLong(1, id);
                message.executeUpdate();
                connector.setLong(1, id);
                connector.executeUpdate();
                contentRow.setLong(1, id);
                contentRow.setString(2, content);
                contentRow.executeUpdate();
            }
        }
        derby.connection.commit();
    }

    /**
     * A content row whose connector message doesn't exist, after the others; PostgreSQL's foreign
     * key refuses it.
     */
    private static void orphanContent(DerbyFixture derby) throws Exception {
        derby.execute("ALTER TABLE D_MC1 DROP CONSTRAINT D_MC1_FKEY");
        derby.execute("INSERT INTO D_MC1 (METADATA_ID, MESSAGE_ID, CONTENT_TYPE, CONTENT, IS_ENCRYPTED, DATA_TYPE) "
                + "VALUES (0, 99999, 1, 'orphan', false, NULL)");
    }
}
