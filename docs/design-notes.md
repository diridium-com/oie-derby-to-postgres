# Design notes

These notes are for anyone changing the tool. Written 2026-12-17; later notes go below this one.

## Commits

The tool commits after each piece of work: the engine's tables, then each channel's tables, each
other table, each table's rows, each index or foreign key, and each sequence. A transaction holds a
lock on every table, index and sequence it creates until it ends, about 26 locks for a channel, and
PostgreSQL's shared lock table has room for only a few thousand by default. Measured on PostgreSQL 18 with
its default settings, a single transaction converted 150 channels and failed at 500 with "out of
shared memory". The tests run against a server with a small lock table. One test first creates 30
channels' tables in a single transaction on that server and checks that it runs out of locks, then
has the tool convert 30 channels. The size of the lock table also depends on settings beyond the
three the README sets, and the test fails if the server has room for those 30 channels in one
transaction. The room also differs between servers with the same settings (measured: 400 sequences
fit in one transaction on some CI runners' PostgreSQL 18 and not on others), so the tests that make
hundreds of plugin tables and sequences first measure it and make 100 more.

The tool fills only an empty schema, and holds a session lock on it (`pg_try_advisory_lock`) so a
second run can't fill it at the same time. It checks the schema is empty before it opens Derby and
again just before it writes. When it stops, it drops every table and sequence in the schema, one
per transaction.

Until the last commit, the engine's CONFIGURATION table is named
`configuration_conversion_unfinished`. The engine creates its tables when CONFIGURATION is missing
(`ServerMigrator.initDatabase`), and the first statement of its script fails on the tables already
there. Measured with 4.7.0 on a database left by killing the tool in the middle of a copy: the
engine logged "Failed to migrate database schema", never served its API, and changed nothing.
4.5.2 and 4.6.0 run the same code. The engine looks for CONFIGURATION in every schema of the
database (`DatabaseUtil.tableExists`), so the guard works only where no other schema has one.

The version in `SCHEMA_INFO` can't do what the renamed table does. An engine that finds no version
there, or a version it doesn't know, takes the oldest version and runs every migration from there
(`ServerMigrator.migrate`).

The cleanup drops the other tables first, then the sequences, which the tables don't own, and the
renamed table last. A cleanup that stops partway leaves the name a rerun recognises, and
`--drop-unfinished-conversion` then drops every table and sequence in the schema.

The tool's session lifts `statement_timeout`, `lock_timeout` and
`idle_in_transaction_session_timeout` for itself, as pg_dump and pg_restore do. An administrator's
default for applications would otherwise end a long copy, or the transaction left open while the
tool waits for an answer.

## The version the database records

`SCHEMA_INFO` keeps the version the Derby database had. The engine's PostgreSQL tables are the same
in 4.5.2, 4.6.0 and 4.7.0, so the tool creates them with 4.7.0's script for all three and records
the source's version. The release that made the Derby database starts on the converted database
without a migration, and a later release upgrades it.

## The engine's own scripts and statements

The engine's tables come from `postgres/postgres-database.sql` in the release's `mirth-dbconf.jar`,
read into statements by the engine's own reader (`Migrator.readStatements` in mirth-server). Each
channel's tables come from the statements of Donkey, the engine's message store, in `default.xml`
and `postgres.xml` (donkey-server), run in the order `JdbcDao.createChannel` runs them. The tool
runs the statements itself; the engine's `Migrator.executeScript` would switch the connection to
autocommit. The script also adds the rows a new server starts with (an admin user, default
settings). The tool deletes those rows, and the real ones come from Derby.

The jar carries these files and the few engine classes involved, from the release `mc.version` in
`pom.xml` names, and runs without an engine installation.

## Names

Derby stores a name written without quotes in capitals and PostgreSQL in lower case. A Derby name
with no lower-case letters therefore becomes lower case. That is the name the engine's script and a
plugin's own PostgreSQL table file give it, and the name their SQL looks for. A name with a
lower-case letter was written in quotes and keeps its case. PostgreSQL lower-cases only A to Z,
while Derby capitalises other letters too, so Derby's É could stand for é or É in the plugin's own
SQL. The tool writes é, as the `Names` class explains.

Custom metadata columns keep the capitals they have in Derby. The engine upper-cases every such
name (`MetaDataColumn`); Donkey's Derby statement writes it without quotes and its PostgreSQL
statement in quotes, so on both databases the column has the upper-case name.

PostgreSQL keeps the first 63 bytes of a name, so the tool cuts names the same way. It refuses a
database where two tables or sequences, or two columns of a table, would end up with one name.
Index and constraint names that clash with another name in PostgreSQL aren't checked beforehand:
PostgreSQL refuses them, and the tool stops and cleans up.

Derby names a constraint written without a name `SQL` followed by 15 digits. The tool leaves such a
constraint unnamed, so PostgreSQL names it as it does one in a plugin's own table file
(`<table>_pkey`, `<table>_<column>_key`, `<table>_<column>_fkey`).

## Plugin tables and sequences

A table that isn't the engine's is created from Derby's catalog. Identity columns become `SERIAL`,
`SMALLSERIAL` or `BIGSERIAL`, as in a plugin's own PostgreSQL file, CLOB becomes `TEXT`, and binary
types become `BYTEA`. Indexes and foreign keys are added after the rows, so PostgreSQL checks the
copied rows against the keys. A Derby unique index takes a single NULL; PostgreSQL 15 and later are
told the same with `NULLS NOT DISTINCT`, and earlier releases, which can't be, take any number.
CHECK constraints are not copied.

Derby defaults go across as written, except the spellings PostgreSQL reads differently:
`CURRENT TIMESTAMP` and its date and time forms, `CURRENT SCHEMA` and `CURRENT SQLID`, and `X'..'`
binary literals. Any other default PostgreSQL can't read stops the conversion.

A Derby sequence is created with Derby's type, step, limits and cycle setting, and set to the value
Derby would hand out next (`SYSCS_UTIL.SYSCS_PEEK_AT_SEQUENCE`). Derby's default minimum is the
type's smallest value, which is where a cycling sequence starts again, and the copy keeps it.
Measured with Derby 10.10.2.0: the 34th peek in one transaction fails with an error inside Derby,
and with a commit after each peek, the reused statement can return the previous sequence's value.
The tool peeks with autocommit on, which with 400 sequences gave the values a fresh connection
gives.

## Text PostgreSQL can't store

Measured with PostgreSQL 18.7 and the driver OIE 4.7.0 ships (42.7.12): PostgreSQL refuses text
containing U+0000, and the driver stores half of a surrogate pair without its other half as `?`,
without an error. The engine on PostgreSQL meets the same limits when it writes such a value. The
tool checks every text value, stops at the first such character, and asks before replacing them.
Each such character becomes one U+FFFD, so a value keeps its length.

## Dates and times

Derby keeps a TIMESTAMP as a wall-clock time without a zone. For the engine's columns with a time
zone, the tool reads it in the zone the engine ran in, which gives the instant the engine wrote,
except in the hour that repeats when clocks go back: a wall-clock time in that hour matches two
instants, and Derby kept nothing to say which.

TIMESTAMP columns without a time zone, and DATE and TIME columns, are read through a UTC calendar
that is Gregorian for every date, which keeps the wall-clock value exactly. Measured with Derby
10.10.2.0, every other way moves some values. Reading in the JVM's time zone moves a time inside a
daylight saving gap by an hour, and so do Derby's `getString` and an SQL `CAST`. `Calendar.getInstance`
follows the locale: a Thai locale's calendar is Buddhist, so 2026 is read as 1483. A
`GregorianCalendar` is Julian before 1582 unless told otherwise, so 0001-01-01 is read as 0000-12-30.

A time inside a gap only comes from data written in another zone. Derby itself moves such a time
when it stores it in a zone where it doesn't exist.

## Error messages

When a batch of inserts fails, the driver's own message quotes the statement with its values, which
for a message table is a whole message. The tool shows the server's error, which doesn't include
them. The connection also sets `logServerErrorDetail=false`: by default the driver adds the
server's detail, and for a NOT NULL violation that is "Failing row contains (...)", every value in
the row (measured with 42.7.12). The error still names the table and the constraint.

A question or refusal about a value names its row. In the engine's tables that is the primary key,
made of ids and names, or the row's place where a table has none (PERSON_PASSWORD). In a table made
from Derby's catalog it is always the row's place in the order Derby reads the table, because a
plugin's key could be anything, such as a patient identifier.

## Sequences after the copy

A sequence behind an id column restarts at whichever is larger: the value Derby would have handed
out next, or one past the largest copied id. Derby's value can be ahead after deletes or a crash,
and taking it means no id is handed out twice. A Derby sequence numbers no column and restarts at
the value Derby would have handed out next. A Derby identity column that counts down becomes a
serial column that counts up from past the largest id. The engine's script also creates
`CONFIGURATION_SEQUENCE`, which no engine code reads (searched in 4.7.0); it stays at its start
value.

## Versions of what the jar carries

Derby 10.10.2.0 is the release OIE 4.5.2 to 4.7.0 created their databases with, and the PostgreSQL
driver is the one OIE 4.7.0 connects with. log4j's API is there because Donkey's statement loader
logs through it. At start the tool sets `log4j2.loggerContextFactory` to log4j's own simple logger,
which stops log4j printing a warning that it found no logging library.

## Expected build output

The build prints no warnings. The tests need a PostgreSQL server with a small lock table (README,
Building) and fail when none is configured, so a build that passes has run them.

## What the tests don't cover

The unit and conversion tests run on PostgreSQL 14 and 18, on Java 17, 21 and 25, on Linux. The
end-to-end check (`e2e/run.py`) runs the released 4.5.2, 4.6.0 and 4.7.0 engines on PostgreSQL 18.
None of them run on Windows or macOS, on PostgreSQL releases before 14, or on databases with an
encoding other than UTF-8; on a LATIN1 database, characters outside that set stop the copy with
PostgreSQL's own error. The end-to-end check fills a channel, messages with custom metadata, and
users, not every table a busy engine or its plugins fill; the conversion tests cover the other
tables row by row.

Not tested by the build: the engine refusing a half-built database (measured by hand once, on
4.7.0), the tool stopped by Ctrl-C, a database with more than one schema, and the prompts at a
real console (the tests give the answers).

The largest conversion run by hand, a 4.7.0 database given one extra table of 1,500,000 rows,
copied 1,500,634 rows into PostgreSQL 18. No run measured memory use on large message content.
The README's examples give Java 2 GB, and the tool reports when it runs out of memory.
