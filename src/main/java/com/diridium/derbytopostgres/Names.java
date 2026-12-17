// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The name a Derby table, column, index or constraint gets in PostgreSQL.
 *
 * Derby stores a name written without quotes in upper case, and PostgreSQL in lower case. So a
 * Derby name with no lower-case letters becomes lower case: the name the engine's own PostgreSQL
 * script gives its tables, and the name a plugin's SQL without quotes finds. A Derby name with a
 * lower-case letter was written in quotes and keeps its case.
 *
 * PostgreSQL keeps the first 63 bytes of a longer name, whether it is created or used, so the tool
 * cuts names the same way and can look them up in PostgreSQL's catalog afterwards.
 *
 * Letters outside A to Z are a guess either way. Derby upper-cases them in a name written without
 * quotes, and PostgreSQL, in a UTF-8 database, lower-cases only A to Z (measured on 18:
 * ÉVÉNEMENT_Probe became ÉvÉnement_probe). So Derby's ÉVÉNEMENT came from SQL that PostgreSQL
 * reads as événement, Événement or ÉvÉnement, depending on how it was written. The tool takes the
 * first, which is what SQL written in lower case, the usual way, gives.
 */
final class Names {

    /** The longest name PostgreSQL keeps, in bytes of UTF-8 (NAMEDATALEN - 1). */
    static final int MAX_BYTES = 63;

    private Names() {}

    static String postgres(String derbyName) {
        String name = derbyName.equals(derbyName.toUpperCase(Locale.ROOT)) ? derbyName.toLowerCase(Locale.ROOT) : derbyName;
        return truncate(name);
    }

    /**
     * Cuts a name to {@link #MAX_BYTES} bytes, never inside a character, as PostgreSQL does.
     */
    static String truncate(String name) {
        if (name.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES) {
            return name;
        }
        int bytes = 0;
        int end = 0;
        while (end < name.length()) {
            int codePoint = name.codePointAt(end);
            int size = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + size > MAX_BYTES) {
                break;
            }
            bytes += size;
            end += Character.charCount(codePoint);
        }
        return name.substring(0, end);
    }
}
