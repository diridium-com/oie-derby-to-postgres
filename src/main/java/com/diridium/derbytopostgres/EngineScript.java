// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

import java.io.IOException;
import java.util.List;

import com.mirth.connect.server.migration.Migrator;

/**
 * Reads one of the engine's PostgreSQL scripts from mirth-dbconf.jar into statements, with the
 * engine's own reader, the way a new server reads postgres-database.sql. The tool runs the
 * statements itself and commits them with the rest of the engine's tables: the engine's
 * executeScript would switch the connection to autocommit.
 */
final class EngineScript extends Migrator {

    static final String DATABASE = "/postgres/postgres-database.sql";
    static final String STARTUP_LOCK_TABLE = "/postgres/postgres-create-startup-lock-table.sql";

    private EngineScript() {}

    static List<String> statements(String script) throws IOException {
        return new EngineScript().readStatements(script);
    }

    @Override
    public void migrate() {
        // Not used: the tool only reads the statements.
    }

    @Override
    public void migrateSerializedData() {
        // Not used: the tool only reads the statements.
    }
}
