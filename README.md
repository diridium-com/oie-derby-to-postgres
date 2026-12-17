# oie-derby-to-postgres

Copies the embedded Derby database of an Open Integration Engine (OIE) 4.5.2, 4.6.0 or 4.7.0
installation into an empty PostgreSQL database: channels, messages and attachments, users, events,
alerts, code templates, settings, and the tables plugins keep there.

It is one jar and needs Java 17 or later. Download
`oie-derby-to-postgres.jar` from the [latest release](https://github.com/diridium-com/oie-derby-to-postgres/releases/latest).

## Moving an installation to PostgreSQL

You need an empty PostgreSQL database and the user the engine will log in as, with the right to
create tables in it. Create them yourself, or ask your database administrator, for example:

```
CREATE USER mirth WITH PASSWORD 'secret';
CREATE DATABASE mirthdb OWNER mirth ENCODING 'UTF8';
```

1. Stop the engine.
2. Back up `appdata/` and `conf/` in the installation directory.
3. In the installation directory, run:

   ```
   java -Xmx2g -jar oie-derby-to-postgres.jar --from appdata/mirthdb --to jdbc:postgresql://dbhost:5432/mirthdb --to-user mirth --to-password secret
   ```

   `--from` is the Derby folder: `appdata/mirthdb`, or the folder `database.url` in
   `conf/mirth.properties` names. Run the tool as the PostgreSQL user the engine will log in as;
   the tables it creates belong to that user.
4. In `conf/mirth.properties`, set:

   ```
   database = postgres
   database.url = jdbc:postgresql://dbhost:5432/mirthdb
   database.username = mirth
   database.password = secret
   ```

5. Start the engine, and check channels, messages and users.

Delete the Derby folder once the engine runs on PostgreSQL.

The PostgreSQL database records the engine version the Derby database had. The engine of that
version starts on it without a migration, and a later version upgrades it on its first start.

To upgrade and move to PostgreSQL in one go:

1. Stop the engine, and back up `appdata/` and `conf/`.
2. Upgrade as usual, but don't start the engine.
3. Convert, as in step 3 above.
4. Set the four lines in `conf/mirth.properties`.
5. Start the engine.

### If the tool stops

After an error or a refusal, the tool removes any tables it created, so it leaves nothing of its own
in the PostgreSQL database. The tool changes no rows in the Derby database, though Derby writes
to its folder when it opens a database, as it does when the engine starts.

Until the tool finishes, the engine's `CONFIGURATION` table is renamed. If the tool is stopped
before it can clean up, by Ctrl-C, a crash or a lost connection to PostgreSQL, an engine started on
that database logs "Failed to migrate database schema" and doesn't start. (The engine looks for
`CONFIGURATION` in every schema of the database, so this protects the database only when no other
schema has that table.) A second run of the tool names the conversion that did not finish and
stops. With `--drop-unfinished-conversion` it drops every table and sequence in the schema, then
converts.

### Docker

For the official image, which keeps its data in `/opt/engine/appdata`: stop the container, back up
the appdata volume, and run the tool from the same image with the volume mounted:

```
docker run --rm -v <appdata volume>:/opt/engine/appdata -v /path/to/oie-derby-to-postgres.jar:/opt/oie-derby-to-postgres.jar:ro --entrypoint java <image> -Xmx2g -jar /opt/oie-derby-to-postgres.jar --from appdata/mirthdb --to jdbc:postgresql://dbhost:5432/mirthdb --to-user mirth --to-password secret
```

Add `--network <network>` if PostgreSQL runs in a container on its own network. The tool reads
Derby's dates in the time zone of the container it runs in. If the engine's container was started
with a `TZ` variable, or its vmoptions set `-Duser.timezone`, add `--timezone` with that zone. Then
start the container with `DATABASE=postgres`, `DATABASE_URL`, `DATABASE_USERNAME` and
`DATABASE_PASSWORD` set to the values above.

### Trying it first

Copy the Derby folder while the engine is stopped, and convert the copy into a scratch database.

## What is copied

The tool copies every table in the engine's Derby schema. The engine's own tables are created the way OIE 4.7.0
creates them on PostgreSQL, from its own script and the statements it uses for each channel's
message tables; 4.5.2 and 4.6.0 create the same tables. Other tables, such as those plugins
create, are made from Derby's description of them, with their primary keys, unique constraints,
indexes, foreign keys and defaults. Derby sequences (`CREATE SEQUENCE`) are copied too, each set
to the value Derby would have handed out next. A sequence behind an id column is set to whichever is
larger: the next value Derby would have handed out, or one more than the largest id copied.

Derby keeps a name written without quotes in capitals; the tool writes it in lower case, as
PostgreSQL stores such names.

Not copied: Derby views, triggers, functions and procedures, synonyms, CHECK constraints, grants,
and anything outside the engine's schema.

For these the tool stops, or asks first, and leaves nothing of its own in PostgreSQL if it stops:

- Events without an outcome, the SUCCESS or FAILURE the engine records with each event. Derby's
  EVENT table allows them and the engine's PostgreSQL table refuses them. The tool shows the first
  five of them and asks whether to leave them out.
  `--discard-events-without-outcome` answers yes beforehand.
- Text PostgreSQL can't store: the character U+0000, and half of a surrogate pair without its other
  half. The engine on PostgreSQL can't store these either. The tool names the first one and asks
  whether to replace them with U+FFFD, the Unicode replacement character.
  `--replace-unstorable-characters` answers yes beforehand.
- A database from a release other than 4.5.2, 4.6.0 or 4.7.0. For an older release, upgrade to
  4.7.0 on Derby first. Another release from 4.5.2 on whose tables have the same columns goes
  through with `--accept-version <version>`; the tool still stops if one of the engine's tables is
  missing, or has a column more or less. It compares columns only. If the release you name changed
  an index or a constraint on one of the engine's or a channel's tables, the converted database has
  4.7.0's version of it. That release's engine won't add the change either: the database records
  that release as its version, so no upgrade step runs.
- A Derby sequence (`CREATE SEQUENCE`) that has handed out its last value.
- A PostgreSQL database that already has tables, a Derby database the engine still has open, or a
  column type or name PostgreSQL can't take.

Other differences:

- Derby stored dates without a time zone, in the zone of the server that wrote them. The tool reads
  them in this computer's zone. If the engine ran in another zone, or set `-Duser.timezone` in its
  vmoptions, give that zone: `--timezone America/Chicago`.
- Derby keeps fractions of a second to the nanosecond and PostgreSQL to the microsecond. The engine
  writes milliseconds, so only values written some other way lose digits.
- A Derby unique index on a plugin table takes one NULL. PostgreSQL 15 and later keep that rule
  (`NULLS NOT DISTINCT`); on 14 and earlier the index takes any number of NULLs.

## Options

```
--from <path>                     the Derby database folder, normally appdata/mirthdb
--to <URL>                        the empty PostgreSQL database, as database.url will name it
--to-user <name>                  the user the engine will log in as, database.username
--to-password <password>          that user's password, database.password
--timezone <zone>                 the time zone the engine ran in (default: this computer's)
--discard-events-without-outcome  leave out events without an outcome without asking
--replace-unstorable-characters   replace U+0000 and lone surrogate halves with U+FFFD without asking
--accept-version <version>        also convert a database from this release, 4.5.2 or later
--from-user <name>                the Derby login, only if the Derby database requires one
--from-password <password>        its password
--drop-unfinished-conversion      drop a stopped conversion's tables and sequences, then convert
-h, --help                        show the options
```

The PostgreSQL user and password can also go in the URL. Either way the password is on the tool's
command line while it runs, which other users of the computer can usually see, and it goes into
your shell's history.

The examples give Java 2 GB of memory (`-Xmx2g`); give it more if the tool reports that it ran out
of memory.

Exit codes: 0 converted, 1 the conversion failed, 2 wrong arguments.

## Building

```
./scripts/install-engine-jars.sh
mvn -B -ntp clean verify
```

The jar carries the engine's PostgreSQL scripts and a few of its classes. The script downloads the
OIE release that `mc.version` in `pom.xml` names, checks it against `oie.dist.sha256` beside it, and
installs four of the release's jars (mirth-server, mirth-dbconf, mirth-client-core and
donkey-server) into your local Maven repository, where the build takes them from.

The tests need a PostgreSQL server where the user can create databases. Some tests check that the
tool commits as it goes, converting and cleaning up more than one transaction could lock, so the
server runs with a small lock table:

```
docker run -d --name oie-derby-to-postgres-tests -e POSTGRES_PASSWORD=test -p 127.0.0.1:5432:5432 postgres:18 -c max_locks_per_transaction=10 -c max_connections=6 -c max_wal_senders=0
export OIE_TEST_POSTGRES_SERVER=jdbc:postgresql://127.0.0.1:5432/
export OIE_TEST_POSTGRES_USER=postgres
export OIE_TEST_POSTGRES_PASSWORD=test
```

Without those variables the tests fail. Some tests fill the server's lock table, so give the tests
a server of their own while they run. The build writes `target/oie-derby-to-postgres.jar`.

`e2e/run.py` runs the jar end to end: a released engine from its tarball, filled on Derby through
its API, converted, then started on PostgreSQL and checked. CI runs it for each release in
`e2e/engines.txt`; the script's first lines show how to run it by hand.

[docs/design-notes.md](docs/design-notes.md) explains choices that may look odd.
[RELEASING.md](RELEASING.md) describes how a release is made.

## License

[MPL-2.0](LICENSE). The jar includes Apache Derby, the PostgreSQL JDBC driver, Apache Commons and
the Log4j API, and some of Open Integration Engine's classes and scripts; their licenses are in
the jar under `META-INF/`.

Source files with the line `SPDX-FileCopyrightText: Open Integration Engine` contain code from the
Derby to H2 converter written for Open Integration Engine (OpenIntegrationEngine/engine#718) and
keep its notice. Files without that line were written for this tool.
