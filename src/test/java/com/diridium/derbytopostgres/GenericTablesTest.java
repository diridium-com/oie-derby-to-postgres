// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.List;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;

class GenericTablesTest {

    private static DerbyTable.Column column(String name, int type, String typeName, int size, int scale, boolean nullable,
            String defaultValue) {
        return new DerbyTable.Column(name, type, typeName, size, scale, nullable, defaultValue, null);
    }

    @Test
    void usesNullsNotDistinctFromPostgreSql15() {
        assertEquals(false, GenericTables.hasNullsNotDistinct(14));
        assertEquals(true, GenericTables.hasNullsNotDistinct(15));
        assertEquals(true, GenericTables.hasNullsNotDistinct(18));
    }

    @Test
    void namesColumnsTheWayPostgreSqlWouldAndMapsTypes() throws Exception {
        DerbyTable table = new DerbyTable("MONITOR", List.of(
                new DerbyTable.Column("ID", Types.BIGINT, "BIGINT", 19, 0, false, null, 42L),
                column("VALUE", Types.VARCHAR, "VARCHAR", 10, 0, false, "'x'"),
                column("NOTES", Types.CLOB, "CLOB", 2147483647, 0, true, null),
                column("AMOUNT", Types.DECIMAL, "DECIMAL", 10, 3, true, null),
                column("ENABLED", Types.BOOLEAN, "BOOLEAN", 1, 0, false, "true"),
                column("TOKEN", Types.VARBINARY, "VARCHAR () FOR BIT DATA", 16, 0, true, null),
                column("Seen", Types.TIMESTAMP, "TIMESTAMP", 29, 9, true, "CURRENT TIMESTAMP")),
                new DerbyTable.Key("SQL0001", List.of("ID")), List.of(new DerbyTable.Key("MONITOR_UQ", List.of("VALUE"))),
                List.of(), List.of());
        assertEquals("CREATE TABLE \"monitor\" (\"id\" BIGSERIAL NOT NULL, "
                + "\"value\" CHARACTER VARYING(10) DEFAULT 'x' NOT NULL, \"notes\" TEXT, \"amount\" NUMERIC(10, 3), "
                + "\"enabled\" BOOLEAN DEFAULT true NOT NULL, \"token\" BYTEA, "
                + "\"Seen\" TIMESTAMP WITHOUT TIME ZONE DEFAULT CURRENT_TIMESTAMP, "
                + "CONSTRAINT \"sql0001\" PRIMARY KEY (\"id\"), CONSTRAINT \"monitor_uq\" UNIQUE (\"value\"))",
                GenericTables.createTable(table));
    }

    /**
     * A constraint Derby named itself gets no name, so PostgreSQL names it as it would in a plugin's
     * own table file.
     */
    @Test
    void leavesOutTheNamesDerbyGaveConstraintsItself() throws Exception {
        DerbyTable table = new DerbyTable("TAG", List.of(
                new DerbyTable.Column("ID", Types.INTEGER, "INTEGER", 10, 0, false, null, 1L),
                column("NAME", Types.VARCHAR, "VARCHAR", 10, 0, true, null),
                column("PERSON_ID", Types.INTEGER, "INTEGER", 10, 0, true, null)),
                new DerbyTable.Key("SQL261217105254110", List.of("ID")),
                List.of(new DerbyTable.Key("SQL261217105254111", List.of("NAME"))), List.of(),
                List.of(new DerbyTable.ForeignKey("SQL261217105254112", List.of("PERSON_ID"), "PERSON", List.of("ID"),
                        DatabaseMetaData.importedKeyNoAction, DatabaseMetaData.importedKeyNoAction)));
        assertEquals("CREATE TABLE \"tag\" (\"id\" SERIAL NOT NULL, \"name\" CHARACTER VARYING(10), \"person_id\" INTEGER, "
                + "PRIMARY KEY (\"id\"), UNIQUE (\"name\"))", GenericTables.createTable(table));
        assertEquals(List.of("ALTER TABLE \"tag\" ADD FOREIGN KEY (\"person_id\") REFERENCES \"person\" (\"id\") "
                + "ON DELETE NO ACTION ON UPDATE NO ACTION"), GenericTables.addForeignKeys(table, UnaryOperator.identity()));
        assertEquals("CONSTRAINT \"sql12\" ", GenericTables.constraint("SQL12"), "not Derby's pattern: a name someone chose");
    }

    @Test
    void makesEachIdentityColumnTheSerialTypeOfItsSize() throws Exception {
        DerbyTable table = new DerbyTable("T", List.of(), null, List.of(), List.of(), List.of());
        assertEquals("SMALLSERIAL", GenericTables.serialType(table,
                new DerbyTable.Column("A", Types.SMALLINT, "SMALLINT", 5, 0, false, null, 1L)));
        assertEquals("SERIAL", GenericTables.serialType(table,
                new DerbyTable.Column("B", Types.INTEGER, "INTEGER", 10, 0, false, null, 1L)));
        assertEquals("BIGSERIAL", GenericTables.serialType(table,
                new DerbyTable.Column("C", Types.BIGINT, "BIGINT", 19, 0, false, null, 1L)));
    }

    @Test
    void writesIndexesAndForeignKeys() {
        DerbyTable table = new DerbyTable("PERMISSION", List.of(), null, List.of(),
                List.of(new DerbyTable.Index("PERMISSION_IDX", false, List.of("ROLE_ID", "CREATED"), List.of(false, true))),
                List.of(new DerbyTable.ForeignKey("PERMISSION_FK", List.of("ROLE_ID"), "ROLE", List.of("ID"),
                        DatabaseMetaData.importedKeyCascade, DatabaseMetaData.importedKeyNoAction)));
        assertEquals(List.of("CREATE INDEX \"permission_idx\" ON \"permission\" (\"role_id\", \"created\" DESC)"),
                GenericTables.createIndexes(table, true));
        assertEquals(List.of("ALTER TABLE \"permission\" ADD CONSTRAINT \"permission_fk\" FOREIGN KEY (\"role_id\") "
                + "REFERENCES \"role\" (\"id\") ON DELETE CASCADE ON UPDATE NO ACTION"),
                GenericTables.addForeignKeys(table, UnaryOperator.identity()));
    }

    /**
     * A Derby unique index refuses a second NULL; PostgreSQL 15 and later can be told to, and
     * earlier releases can't.
     */
    @Test
    void keepsADerbyUniqueIndexFromTakingASecondNullWherePostgreSqlCan() {
        DerbyTable table = new DerbyTable("MONITOR", List.of(), null, List.of(),
                List.of(new DerbyTable.Index("MONITOR_KEY", true, List.of("KEY"), List.of(false))), List.of());
        assertEquals(List.of("CREATE UNIQUE INDEX \"monitor_key\" ON \"monitor\" (\"key\") NULLS NOT DISTINCT"),
                GenericTables.createIndexes(table, true));
        assertEquals(List.of("CREATE UNIQUE INDEX \"monitor_key\" ON \"monitor\" (\"key\")"),
                GenericTables.createIndexes(table, false));
    }

    @Test
    void spellsDerbysCurrentDefaultsTheWayPostgreSqlReadsThem() {
        assertEquals("CURRENT_TIMESTAMP", GenericTables.defaultExpression("CURRENT TIMESTAMP"));
        assertEquals("CURRENT_DATE", GenericTables.defaultExpression("current  date"));
        assertEquals("CURRENT_TIME", GenericTables.defaultExpression("CURRENT TIME"));
        assertEquals("CURRENT_TIMESTAMP", GenericTables.defaultExpression("CURRENT_TIMESTAMP"));
        assertEquals("'CURRENT TIME'", GenericTables.defaultExpression("'CURRENT TIME'"));
        assertEquals("0", GenericTables.defaultExpression("0"));
        assertEquals("CURRENT_SCHEMA", GenericTables.defaultExpression("CURRENT SCHEMA"));
        assertEquals("CURRENT_SCHEMA", GenericTables.defaultExpression("current sqlid"));
        assertEquals("'\\x0A1b'::BYTEA", GenericTables.defaultExpression("X'0A1b'"));
        assertEquals("'X''0A'''", GenericTables.defaultExpression("'X''0A'''"));
    }

    @Test
    void createsADerbySequenceAsDerbyDescribesIt() {
        assertEquals("CREATE SEQUENCE \"plugin_ticket\" AS BIGINT INCREMENT BY 5 MINVALUE -9223372036854775808 MAXVALUE "
                + "9223372036854775807 START WITH 100 NO CYCLE", GenericTables.createSequence(new DerbySequence("PLUGIN_TICKET",
                        "BIGINT", 100, 5, Long.MIN_VALUE, Long.MAX_VALUE, false, 115)));
        assertEquals("CREATE SEQUENCE \"Slot\" AS SMALLINT INCREMENT BY 1 MINVALUE 1 MAXVALUE 3 START WITH 1 CYCLE",
                GenericTables.createSequence(new DerbySequence("Slot", "SMALLINT", 1, 1, 1, 3, true, 2)));
    }

    @Test
    void refusesTypesItCantCopy() {
        DerbyTable.Column xml = column("DOC", Types.SQLXML, "XML", 0, 0, true, null);
        ConversionException e = assertThrows(ConversionException.class,
                () -> GenericTables.type(new DerbyTable("T", List.of(xml), null, List.of(), List.of(), List.of()), xml));
        assertEquals("Column DOC of table T has Derby type XML, which the tool can't copy to PostgreSQL.", e.getMessage());
    }
}
