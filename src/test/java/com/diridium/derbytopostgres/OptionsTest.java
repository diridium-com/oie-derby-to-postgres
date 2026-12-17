// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

class OptionsTest {

    private static final String URL = "jdbc:postgresql://dbhost:5432/mirthdb";

    @Test
    void defaultsToThisComputersZoneAndTheLoginInTheUrl() throws Exception {
        Options options = Options.parse(new String[] { "--from", "appdata/mirthdb", "--to", URL });
        assertEquals(Path.of("appdata/mirthdb"), options.from());
        assertEquals(URL, options.to());
        assertNull(options.toUser());
        assertNull(options.toPassword());
        assertNull(options.fromUser());
        assertNull(options.fromPassword());
        assertEquals(ZoneId.systemDefault(), options.timeZone());
        assertNull(options.acceptVersion());
        assertFalse(options.discardEventsWithoutOutcome());
        assertFalse(options.replaceUnstorableCharacters());
        assertFalse(options.dropUnfinishedConversion());
    }

    @Test
    void takesEveryOption() throws Exception {
        Options options = Options.parse(new String[] { "--to", URL, "--from", "derby/db", "--timezone", "UTC",
                "--to-user", "oie", "--to-password", "secret", "--accept-version", "4.7.1",
                "--discard-events-without-outcome", "--replace-unstorable-characters", "--from-user", "admin",
                "--from-password", "derbysecret", "--drop-unfinished-conversion" });
        assertEquals(Path.of("derby/db"), options.from());
        assertEquals(URL, options.to());
        assertEquals("oie", options.toUser());
        assertEquals("secret", options.toPassword());
        assertEquals("admin", options.fromUser());
        assertEquals("derbysecret", options.fromPassword());
        assertEquals(ZoneId.of("UTC"), options.timeZone());
        assertEquals("4.7.1", options.acceptVersion());
        assertTrue(options.discardEventsWithoutOutcome());
        assertTrue(options.replaceUnstorableCharacters());
        assertTrue(options.dropUnfinishedConversion());
    }

    @Test
    void keepsPasswordsOutOfToString() throws Exception {
        Options options = Options.parse(new String[] { "--from", "a", "--to", URL + "?password=urlsecret",
                "--to-password", "secret", "--from-password", "derbysecret" });
        assertTrue(!options.toString().contains("secret"), options.toString());
        assertTrue(options.toString().contains("to=" + URL + "?..."), options.toString());
    }

    /**
     * Printing the options says which passwords were given, without showing them.
     */
    @Test
    void showsWhetherAPasswordWasGiven() throws Exception {
        String none = Options.parse(new String[] { "--from", "a", "--to", URL }).toString();
        assertTrue(none.contains("fromPassword=null") && none.contains("toPassword=null"), none);
        assertTrue(none.contains("to=" + URL + ", "), "a URL without settings is shown whole: " + none);
        String both = Options.parse(new String[] { "--from", "a", "--to", URL, "--to-password", "secret",
                "--from-password", "derbysecret" }).toString();
        assertTrue(both.contains("fromPassword=****") && both.contains("toPassword=****"), both);
    }

    @Test
    void helpReturnsNoOptions() throws Exception {
        assertNull(Options.parse(new String[] { "--help" }));
        assertNull(Options.parse(new String[] { "-h" }));
    }

    @Test
    void refusesMissingOrWrongArguments() {
        assertUsage("required", "--from", "a");
        assertUsage("required", "--to", URL);
        assertUsage("Unexpected argument: stray", "--from", "a", "--to", URL, "stray");
        assertUsage("needs a value", "--from", "a", "--to");
        assertUsage("Unknown option: --form", "--form", "a", "--to", URL);
        assertUsage("Unknown time zone: Mars/Olympus", "--from", "a", "--to", URL, "--timezone", "Mars/Olympus");
        assertUsage("--to takes a PostgreSQL JDBC URL", "--from", "a", "--to", "appdata/mirthdb");
        assertUsage("--to takes a PostgreSQL JDBC URL", "--from", "a", "--to", "jdbc:h2:file:appdata/mirthdb");
        assertUsage("Unexpected argument: stray", "stray", "--from", "a", "--to", URL);
        assertUsage("--from is given twice.", "--from", "a", "--to", URL, "--from", "b");
        assertUsage("--replace-unstorable-characters is given twice.", "--replace-unstorable-characters", "--from", "a",
                "--to", URL, "--replace-unstorable-characters");
        // A NUL is the one character Linux refuses in a path; Windows refuses others, such as < and |.
        assertUsage("--from is not a folder name this system can use", "--from", "a" + (char) 0 + "b", "--to", URL);
    }

    /**
     * Outside the jar there is no version to show; StandaloneJarTest checks the jar's.
     */
    @Test
    void usageNamesTheSupportedReleases() {
        assertTrue(Options.usage().startsWith("oie-derby-to-postgres: copies the Derby database of OIE 4.5.2, 4.6.0 or 4.7.0 "
                + "into"), Options.usage());
    }

    private static void assertUsage(String expected, String... args) {
        Options.UsageException e = assertThrows(Options.UsageException.class, () -> Options.parse(args),
                "expected a usage error for " + String.join(" ", args));
        assertTrue(e.getMessage().contains(expected), e.getMessage());
    }
}
