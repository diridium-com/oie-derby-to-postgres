// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;

/**
 * The command line: where the Derby database is and its login (null: none, as OIE sets up Derby),
 * the PostgreSQL database to fill and how to log in to it (null user and password: from the URL),
 * the time zone Derby's dates were written in, whether events without an outcome are left out and
 * characters PostgreSQL can't store replaced without asking, a Derby version to convert besides
 * the ones the tool knows (null for none), and whether to drop what a conversion that didn't
 * finish left in PostgreSQL.
 */
record Options(Path from, String fromUser, String fromPassword, String to, String toUser, String toPassword, ZoneId timeZone,
        boolean discardEventsWithoutOutcome, boolean replaceUnstorableCharacters, String acceptVersion,
        boolean dropUnfinishedConversion) {

    static final String DISCARD_EVENTS_WITHOUT_OUTCOME = "--discard-events-without-outcome";
    static final String REPLACE_UNSTORABLE_CHARACTERS = "--replace-unstorable-characters";
    static final String FROM_USER = "--from-user";
    static final String FROM_PASSWORD = "--from-password";
    static final String DROP_UNFINISHED_CONVERSION = "--drop-unfinished-conversion";
    static final String URL_PREFIX = "jdbc:postgresql:";

    /**
     * The help text. The version is missing only when the classes run outside the jar.
     */
    static String usage() {
        String version = Options.class.getPackage().getImplementationVersion();
        return String.join(System.lineSeparator(),
                "oie-derby-to-postgres" + (version == null ? "" : " " + version) + ": copies the Derby database of OIE "
                        + Refusals.supportedVersionsText() + " into an empty PostgreSQL database.",
                "",
                "Usage: java -Xmx2g -jar oie-derby-to-postgres.jar --from <Derby database> --to <PostgreSQL URL> [options]",
                "",
                "  --from <path>                     the Derby database folder, normally appdata/mirthdb",
                "  --to <URL>                        the empty PostgreSQL database, as database.url will name it,",
                "                                    for example jdbc:postgresql://dbhost:5432/mirthdb",
                "  --to-user <name>                  the user the engine will log in as, database.username",
                "  --to-password <password>          that user's password, database.password",
                "  --timezone <zone>                 the time zone the engine ran in, for example America/Chicago",
                "                                    (default: this computer's time zone)",
                "  " + DISCARD_EVENTS_WITHOUT_OUTCOME + "  leave out events that have no outcome, which PostgreSQL",
                "                                    refuses, without asking",
                "  " + REPLACE_UNSTORABLE_CHARACTERS + "   replace characters PostgreSQL can't store (U+0000, and half",
                "                                    of a surrogate pair alone) with U+FFFD, without asking",
                "  --accept-version <version>        also convert a database from this release, "
                        + Refusals.SUPPORTED_VERSIONS.get(0) + " or later,",
                "                                    such as a maintenance release whose tables have the same columns",
                "  " + FROM_USER + " <name>                the Derby login, only if the Derby database requires one",
                "  " + FROM_PASSWORD + " <password>        its password",
                "  " + DROP_UNFINISHED_CONVERSION + "      if a conversion stopped before it could clean up, drop",
                "                                    every table and sequence in the schema, then convert",
                "  -h, --help                        show this text",
                "",
                "Exit codes: 0 converted, 1 conversion failed, 2 wrong arguments.",
                "Stop the engine and back up appdata/ and conf/ before converting. The README has the steps:",
                "https://github.com/diridium-com/oie-derby-to-postgres");
    }

    /**
     * Leaves the passwords out, so that printing the options can't show them. The URL can hold one
     * too, so only its start is shown.
     */
    @Override
    public String toString() {
        return "Options[from=" + from + ", fromUser=" + fromUser + ", fromPassword=" + (fromPassword == null ? null : "****")
                + ", to=" + (to.contains("?") ? to.substring(0, to.indexOf('?')) + "?..." : to) + ", toUser=" + toUser
                + ", toPassword=" + (toPassword == null ? null : "****") + ", timeZone=" + timeZone
                + ", discardEventsWithoutOutcome=" + discardEventsWithoutOutcome + ", replaceUnstorableCharacters="
                + replaceUnstorableCharacters + ", acceptVersion=" + acceptVersion + ", dropUnfinishedConversion="
                + dropUnfinishedConversion + "]";
    }

    static final class UsageException extends Exception {

        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /**
     * Returns null when the user asked for help.
     */
    static Options parse(String[] args) throws UsageException {
        Path from = null;
        String fromUser = null;
        String fromPassword = null;
        String to = null;
        String toUser = null;
        String toPassword = null;
        ZoneId timeZone = ZoneId.systemDefault();
        boolean discardEventsWithoutOutcome = false;
        boolean replaceUnstorableCharacters = false;
        String acceptVersion = null;
        boolean dropUnfinishedConversion = false;

        Set<String> given = new HashSet<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--help") || arg.equals("-h")) {
                return null;
            }
            if (!arg.startsWith("-")) {
                throw new UsageException("Unexpected argument: " + arg);
            }
            if (!given.add(arg)) {
                throw new UsageException(arg + " is given twice.");
            }
            if (arg.equals(DISCARD_EVENTS_WITHOUT_OUTCOME)) {
                discardEventsWithoutOutcome = true;
                continue;
            }
            if (arg.equals(REPLACE_UNSTORABLE_CHARACTERS)) {
                replaceUnstorableCharacters = true;
                continue;
            }
            if (arg.equals(DROP_UNFINISHED_CONVERSION)) {
                dropUnfinishedConversion = true;
                continue;
            }
            if (i + 1 >= args.length) {
                throw new UsageException(arg + " needs a value.");
            }
            String value = args[++i];
            switch (arg) {
                case "--from" -> from = path(value);
                case FROM_USER -> fromUser = value;
                case FROM_PASSWORD -> fromPassword = value;
                case "--to" -> to = value;
                case "--to-user" -> toUser = value;
                case "--to-password" -> toPassword = value;
                case "--timezone" -> timeZone = zone(value);
                case "--accept-version" -> acceptVersion = value;
                default -> throw new UsageException("Unknown option: " + arg);
            }
        }

        if (from == null || to == null) {
            throw new UsageException("Both --from and --to are required.");
        }
        if (!to.startsWith(URL_PREFIX)) {
            throw new UsageException("--to takes a PostgreSQL JDBC URL, such as jdbc:postgresql://dbhost:5432/mirthdb.");
        }
        return new Options(from, fromUser, fromPassword, to, toUser, toPassword, timeZone, discardEventsWithoutOutcome,
                replaceUnstorableCharacters, acceptVersion, dropUnfinishedConversion);
    }

    private static Path path(String value) throws UsageException {
        try {
            return Path.of(value);
        } catch (InvalidPathException e) {
            throw new UsageException("--from is not a folder name this system can use: " + e.getMessage());
        }
    }

    private static ZoneId zone(String value) throws UsageException {
        try {
            return ZoneId.of(value);
        } catch (DateTimeException e) {
            throw new UsageException("Unknown time zone: " + value + " (use a name such as America/Chicago or UTC).");
        }
    }
}
