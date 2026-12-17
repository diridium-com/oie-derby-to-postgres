// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Small helpers for the SQL the tool writes itself.
 */
final class Sql {

    private Sql() {}

    /**
     * Quotes an identifier. Every name the tool writes is quoted, so it is exactly that name: the
     * upper-case name Derby's catalog reports, or the name {@link Names} gives it in PostgreSQL.
     * Quoting also lets a word either database reserves, such as VALUE, serve as a name.
     */
    static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    static String quoteAll(List<String> identifiers) {
        return identifiers.stream().map(Sql::quote).collect(Collectors.joining(", "));
    }

    /**
     * A database path as Derby accepts it in a URL: absolute, with forward slashes.
     */
    static String urlPath(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }
}
