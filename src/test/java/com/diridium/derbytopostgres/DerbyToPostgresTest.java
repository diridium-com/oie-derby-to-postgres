// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

/**
 * What the tool prints when a conversion fails: a stack trace only for a failure nobody expected,
 * which is what a bug report needs.
 */
class DerbyToPostgresTest {

    @Test
    void printsTheStackTraceOfAnUnexpectedError() {
        String output = failed(new IllegalStateException("a bug"));
        ConversionTestBase.assertContains(output, "Conversion failed with an unexpected error:");
        ConversionTestBase.assertContains(output, "java.lang.IllegalStateException: a bug");
        ConversionTestBase.assertContains(output, "\tat ");
    }

    @Test
    void printsTheStackTraceOfAnUnexpectedCause() {
        String output = failed(new ConversionException("Unexpected error: x", new IllegalArgumentException("a bug")));
        ConversionTestBase.assertContains(output, "Conversion failed: Unexpected error: x");
        ConversionTestBase.assertContains(output, "java.lang.IllegalArgumentException: a bug");
    }

    /**
     * An Error other than running out of memory is a bug too.
     */
    @Test
    void printsTheStackTraceOfAnErrorCause() {
        String output = failed(new ConversionException("Unexpected error: x", new AssertionError("a bug")));
        ConversionTestBase.assertContains(output, "java.lang.AssertionError: a bug");
    }

    @Test
    void printsNoStackTraceWhenTheCauseIsRunningOutOfMemory() {
        String output = failed(new ConversionException("Copying table d_mc1 failed" + DerbyToPostgres.MORE_MEMORY,
                new OutOfMemoryError("Java heap space")));
        ConversionTestBase.assertContains(output, DerbyToPostgres.MORE_MEMORY.trim());
        ConversionTestBase.assertLacks(output, "\tat ");
    }

    /**
     * A database error is explained by its message; the driver's causes can hold the row's values.
     */
    @Test
    void printsOnlyTheMessageOfAnExpectedFailure() {
        String output = failed(new ConversionException("Copying table d_mc1 failed", new SQLException("refused")));
        ConversionTestBase.assertContains(output, "Conversion failed: Copying table d_mc1 failed");
        ConversionTestBase.assertLacks(output, "\tat ");
        ConversionTestBase.assertLacks(output, "refused");
    }

    @Test
    void advisesMoreMemoryInsteadOfAStackTrace() {
        String output = failed(new OutOfMemoryError("Java heap space"));
        ConversionTestBase.assertContains(output, "Conversion failed: java.lang.OutOfMemoryError: Java heap space");
        ConversionTestBase.assertContains(output, DerbyToPostgres.MORE_MEMORY.trim());
        ConversionTestBase.assertLacks(output, "\tat ");
    }

    private static String failed(Throwable failure) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertEquals(1, DerbyToPostgres.failed(failure, new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        String output = bytes.toString(StandardCharsets.UTF_8);
        // A blank line sets the failure apart from the progress lines above it.
        assertTrue(output.startsWith(System.lineSeparator() + "Conversion failed"), output);
        return output;
    }
}
