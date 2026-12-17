// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class NamesTest {

    @Test
    void foldsANameWithoutLowerCaseLetters() {
        assertEquals("d_mc12", Names.postgres("D_MC12"));
        assertEquals("rbac_role", Names.postgres("RBAC_ROLE"));
        assertEquals("événement", Names.postgres("ÉVÉNEMENT"));
    }

    @Test
    void keepsANameThatHasLowerCaseLetters() {
        assertEquals("MixedCase", Names.postgres("MixedCase"));
        assertEquals("already_lower", Names.postgres("already_lower"));
    }

    @Test
    void cutsANameAt63Bytes() {
        assertEquals("t_" + "x".repeat(61), Names.postgres("T_" + "X".repeat(70)));
        assertEquals("short", Names.truncate("short"));
    }

    /**
     * A character of two bytes that would end at byte 64 is left out whole, as PostgreSQL does.
     */
    @Test
    void neverCutsInsideACharacter() {
        String cut = Names.truncate("é".repeat(40));
        assertEquals(31, cut.length());
        assertEquals(62, cut.getBytes(StandardCharsets.UTF_8).length);
        assertEquals("a" + "é".repeat(31), Names.truncate("a" + "é".repeat(40)));
        String emoji = "\uD83D\uDE00".repeat(20);
        assertEquals("\uD83D\uDE00".repeat(15), Names.truncate(emoji));
    }
}
