// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL that recreates, in PostgreSQL, a table that isn't the engine's own: a plugin's, or one a user
 * made. Names become what {@link Names} makes of them, CLOB becomes TEXT, binary types become
 * BYTEA, and identity columns become SERIAL, which is what a plugin's own PostgreSQL table files
 * use. Primary keys, unique constraints, indexes and foreign keys are kept. CHECK constraints are not.
 */
final class GenericTables {

    /** Derby's spellings of CURRENT_TIMESTAMP, CURRENT_DATE and CURRENT_TIME with a space. */
    private static final Pattern CURRENT_WITH_SPACE = Pattern.compile("(?i)\\s*CURRENT\\s+(TIMESTAMP|DATE|TIME)\\s*");
    /** Derby's CURRENT SCHEMA and its synonym CURRENT SQLID. */
    private static final Pattern CURRENT_SCHEMA = Pattern.compile("(?i)\\s*CURRENT\\s+(SCHEMA|SQLID)\\s*");
    /** A Derby binary literal, X'0A1B'. */
    private static final Pattern BINARY_LITERAL = Pattern.compile("(?i)\\s*X'([0-9A-F]*)'\\s*");
    /** The name Derby gives a constraint written without one: SQL and 15 digits, such as SQL261217105254110. */
    private static final Pattern DERBY_GENERATED_NAME = Pattern.compile("SQL\\d{15}");

    private GenericTables() {}

    /**
     * CREATE TABLE with the columns, the primary key and the unique constraints.
     */
    static String createTable(DerbyTable table) throws ConversionException {
        List<String> parts = new ArrayList<>();
        for (DerbyTable.Column column : table.columns()) {
            parts.add(columnDefinition(table, column));
        }
        if (table.primaryKey() != null) {
            parts.add(constraint(table.primaryKey().name()) + "PRIMARY KEY (" + names(table.primaryKey().columns()) + ")");
        }
        for (DerbyTable.Key unique : table.uniqueConstraints()) {
            parts.add(constraint(unique.name()) + "UNIQUE (" + names(unique.columns()) + ")");
        }
        return "CREATE TABLE " + name(table.name()) + " (" + String.join(", ", parts) + ")";
    }

    private static String columnDefinition(DerbyTable table, DerbyTable.Column column) throws ConversionException {
        StringBuilder sql = new StringBuilder(name(column.name())).append(' ');
        if (column.isIdentity()) {
            sql.append(serialType(table, column));
        } else {
            sql.append(type(table, column));
            if (column.defaultValue() != null) {
                sql.append(" DEFAULT ").append(defaultExpression(column.defaultValue()));
            }
        }
        if (!column.nullable()) {
            sql.append(" NOT NULL");
        }
        return sql.toString();
    }

    /**
     * Derby's default expression as PostgreSQL reads it. Derby also spells CURRENT_TIMESTAMP,
     * CURRENT_DATE and CURRENT_TIME with a space, has CURRENT SCHEMA and CURRENT SQLID for
     * PostgreSQL's CURRENT_SCHEMA, and writes binary literals as X'..'; it reports a default the way
     * the table was written. A default is a single expression, so only a whole default is
     * respelled, never the inside of a quoted text. Anything else goes across as written, and a
     * default PostgreSQL can't read stops the conversion with PostgreSQL's error.
     */
    static String defaultExpression(String derbyDefault) {
        Matcher current = CURRENT_WITH_SPACE.matcher(derbyDefault);
        if (current.matches()) {
            return "CURRENT_" + current.group(1).toUpperCase(Locale.ROOT);
        }
        if (CURRENT_SCHEMA.matcher(derbyDefault).matches()) {
            return "CURRENT_SCHEMA";
        }
        Matcher binary = BINARY_LITERAL.matcher(derbyDefault);
        if (binary.matches()) {
            return "'\\x" + binary.group(1) + "'::BYTEA";
        }
        return derbyDefault;
    }

    /**
     * The serial type for a Derby identity column. PostgreSQL creates its sequence, named
     * &lt;table&gt;_&lt;column&gt;_seq, and makes it the column's default.
     */
    static String serialType(DerbyTable table, DerbyTable.Column column) throws ConversionException {
        return switch (column.jdbcType()) {
            case Types.SMALLINT -> "SMALLSERIAL";
            case Types.INTEGER -> "SERIAL";
            case Types.BIGINT -> "BIGSERIAL";
            default -> throw unsupported(table, column);
        };
    }

    /**
     * The PostgreSQL type for a Derby column.
     */
    static String type(DerbyTable table, DerbyTable.Column column) throws ConversionException {
        return switch (column.jdbcType()) {
            case Types.SMALLINT -> "SMALLINT";
            case Types.INTEGER -> "INTEGER";
            case Types.BIGINT -> "BIGINT";
            case Types.DECIMAL, Types.NUMERIC -> "NUMERIC(" + column.size() + ", " + column.scale() + ")";
            case Types.REAL -> "REAL";
            case Types.DOUBLE, Types.FLOAT -> "DOUBLE PRECISION";
            case Types.BOOLEAN -> "BOOLEAN";
            case Types.CHAR -> "CHARACTER(" + column.size() + ")";
            case Types.VARCHAR -> "CHARACTER VARYING(" + column.size() + ")";
            case Types.LONGVARCHAR, Types.CLOB -> "TEXT";
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> "BYTEA";
            case Types.DATE -> "DATE";
            case Types.TIME -> "TIME";
            // Derby keeps the wall-clock time without a zone, and so does this type.
            case Types.TIMESTAMP -> "TIMESTAMP WITHOUT TIME ZONE";
            default -> throw unsupported(table, column);
        };
    }

    /**
     * Derby's XML columns and user-defined types can't be read through JDBC as values another
     * database can store, so a table that has one stops the conversion before anything is written.
     */
    static ConversionException unsupported(DerbyTable table, DerbyTable.Column column) {
        return new ConversionException("Column " + column.name() + " of table " + table.name() + " has Derby type "
                + column.typeName() + ", which the tool can't copy to PostgreSQL.");
    }

    /**
     * CREATE SEQUENCE for a Derby sequence. It starts where Derby's did; the tool then sets the value
     * it hands out next.
     */
    static String createSequence(DerbySequence sequence) {
        return "CREATE SEQUENCE " + name(sequence.name()) + " AS " + sequence.typeName() + " INCREMENT BY "
                + sequence.increment() + " MINVALUE " + sequence.minimum() + " MAXVALUE " + sequence.maximum() + " START WITH "
                + sequence.start() + (sequence.cycle() ? " CYCLE" : " NO CYCLE");
    }

    /**
     * Whether a PostgreSQL release has NULLS NOT DISTINCT for unique indexes: 15 and later.
     */
    static boolean hasNullsNotDistinct(int postgresMajorVersion) {
        return postgresMajorVersion >= 15;
    }

    /**
     * CREATE INDEX statements, run after the rows are in.
     *
     * @param nullsNotDistinct whether PostgreSQL has NULLS NOT DISTINCT (15 and later). A Derby
     *        unique index refuses a second NULL, and a PostgreSQL one takes it unless told otherwise;
     *        before 15 it is left to take them.
     */
    static List<String> createIndexes(DerbyTable table, boolean nullsNotDistinct) {
        List<String> statements = new ArrayList<>();
        for (DerbyTable.Index index : table.indexes()) {
            List<String> columns = new ArrayList<>();
            for (int i = 0; i < index.columns().size(); i++) {
                columns.add(name(index.columns().get(i)) + (index.descending().get(i) ? " DESC" : ""));
            }
            statements.add("CREATE " + (index.unique() ? "UNIQUE " : "") + "INDEX " + name(index.name()) + " ON "
                    + name(table.name()) + " (" + String.join(", ", columns) + ")"
                    + (index.unique() && nullsNotDistinct ? " NULLS NOT DISTINCT" : ""));
        }
        return statements;
    }

    /**
     * ALTER TABLE ... ADD CONSTRAINT ... FOREIGN KEY statements, run after every table's rows are
     * in, so PostgreSQL checks the copied rows against them.
     *
     * @param current the name a referenced table has in PostgreSQL while the conversion runs
     */
    static List<String> addForeignKeys(DerbyTable table, UnaryOperator<String> current) {
        List<String> statements = new ArrayList<>();
        for (DerbyTable.ForeignKey key : table.foreignKeys()) {
            String referenced = Sql.quote(current.apply(Names.postgres(key.referencedTable())));
            statements.add("ALTER TABLE " + name(table.name()) + " ADD " + constraint(key.name()) + "FOREIGN KEY ("
                    + names(key.columns()) + ") REFERENCES " + referenced + " (" + names(key.referencedColumns())
                    + ") ON DELETE " + rule(key.deleteRule()) + " ON UPDATE " + rule(key.updateRule()));
        }
        return statements;
    }

    /**
     * A constraint Derby named itself (DERBY_GENERATED_NAME) gets no name here, so PostgreSQL names
     * it the way it names one in a plugin's own table file: &lt;table&gt;_pkey,
     * &lt;table&gt;_&lt;column&gt;_key or &lt;table&gt;_&lt;column&gt;_fkey.
     */
    static String constraint(String derbyName) {
        return DERBY_GENERATED_NAME.matcher(derbyName).matches() ? "" : "CONSTRAINT " + name(derbyName) + " ";
    }

    private static String name(String derbyName) {
        return Sql.quote(Names.postgres(derbyName));
    }

    private static String names(List<String> derbyNames) {
        return Sql.quoteAll(derbyNames.stream().map(Names::postgres).toList());
    }

    private static String rule(int rule) {
        return switch (rule) {
            case DatabaseMetaData.importedKeyCascade -> "CASCADE";
            case DatabaseMetaData.importedKeySetNull -> "SET NULL";
            case DatabaseMetaData.importedKeySetDefault -> "SET DEFAULT";
            case DatabaseMetaData.importedKeyRestrict -> "RESTRICT";
            default -> "NO ACTION";
        };
    }
}
