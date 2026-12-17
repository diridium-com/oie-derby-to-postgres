// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The releases the tool converts: listed in the tool (Refusals.SUPPORTED_VERSIONS) and in
 * e2e/engines.txt, from which CI runs the end-to-end check, which must agree, or a release added
 * to one would be converted untested or tested and refused; written out for a person; and the
 * comparison that decides which versions are older.
 */
class SupportedVersionsTest {

    @Test
    void theToolAndTheEndToEndCheckListTheSameReleases() throws Exception {
        List<String> engines = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of("e2e", "engines.txt"), StandardCharsets.UTF_8)) {
            if (!line.isBlank() && !line.startsWith("#")) {
                engines.add(line.trim().split("\\s+")[0]);
            }
        }
        assertEquals(engines, Refusals.SUPPORTED_VERSIONS, "e2e/engines.txt against Refusals.SUPPORTED_VERSIONS");
    }

    /**
     * The refusal for an older database names the first release as the oldest.
     */
    @Test
    void listsTheOldestReleaseFirst() {
        for (String version : Refusals.SUPPORTED_VERSIONS) {
            assertFalse(Refusals.olderThanSupported(version), version);
        }
    }

    @Test
    void writesTheListOutForAPerson() {
        assertEquals("4.7.0", Refusals.versionsText(List.of("4.7.0")));
        assertEquals("4.6.0 or 4.7.0", Refusals.versionsText(List.of("4.6.0", "4.7.0")));
        assertEquals("4.5.2, 4.6.0 or 4.7.0", Refusals.versionsText(List.of("4.5.2", "4.6.0", "4.7.0")));
    }

    @Test
    void comparesVersionsNumberByNumber() {
        for (String older : List.of("4.4.0", "4.5.1", "3.12.0", "4.5", "4.05.1")) {
            assertTrue(Refusals.olderThanSupported(older), older);
        }
        for (String later : List.of("4.5.2", "4.5.10", "4.7.1", "4.10.0", "5.0.0", "4.8.0-SNAPSHOT", "")) {
            assertFalse(Refusals.olderThanSupported(later), later);
        }
    }
}
