// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the built jar the way an admin does, java -jar with nothing else on the class path, from an
 * empty folder. A class or file the jar doesn't carry fails here, not on a user's server. Maven
 * runs this after packaging and passes the jar's path.
 */
class StandaloneJarTest {

    @TempDir
    Path temp;

    @BeforeAll
    static void quietDerby() {
        DerbyToPostgres.quietLibraries();
    }

    @Test
    void convertsWithNothingButTheJar() throws Exception {
        String toolJar = toolJar();
        Path derby = Files.createDirectory(temp.resolve("appdata")).resolve("mirthdb");
        try (DerbyFixture fixture = DerbyFixture.create(derby)) {
            fixture.addChannel(1, "6f1f3c1e-6a43-4c4e-9c35-3f5b5b8f0a01", Map.of("SOURCE", "String"));
            fixture.execute("INSERT INTO D_M1 (ID, SERVER_ID, PROCESSED) VALUES (1, 's', true)");
        }
        // An empty working folder, so that a derby.log the tool lets Derby write would show up.
        Path workingFolder = Files.createDirectory(temp.resolve("working"));

        try (PostgresServer.Database postgres = PostgresServer.newDatabase()) {
            String[] convert = { "--from", derby.toString(), "--to", postgres.url(), "--to-user", PostgresServer.user(),
                    "--to-password", PostgresServer.password(), "--timezone", "UTC" };

            Run help = run(toolJar, workingFolder, "--help");
            assertEquals(0, help.exit, help.output);
            ConversionTestBase.assertContains(help.output, "oie-derby-to-postgres " + System.getProperty("project.version") + ": ");

            Run first = run(toolJar, workingFolder, convert);
            assertEquals(0, first.exit, first.output);
            ConversionTestBase.assertContains(first.output, "The PostgreSQL database is ready.");
            // log4j's API, which Donkey's statement loader uses, warns here when it isn't told its logger.
            ConversionTestBase.assertLacks(first.output, "could not find a logging provider");

            Run again = run(toolJar, workingFolder, convert);
            assertEquals(1, again.exit, again.output);
            ConversionTestBase.assertContains(again.output, "Conversion failed: Schema public of the PostgreSQL database already has");

            Run usage = run(toolJar, workingFolder, "--from", derby.toString());
            assertEquals(2, usage.exit, usage.output);
            ConversionTestBase.assertContains(usage.output, "Both --from and --to are required." + System.lineSeparator()
                    + System.lineSeparator() + "oie-derby-to-postgres " + System.getProperty("project.version") + ": ");
            ConversionTestBase.assertContains(usage.output, "Usage: java -Xmx2g -jar oie-derby-to-postgres.jar");
        }
        assertFalse(Files.exists(workingFolder.resolve("derby.log")), "derby.log was written");
    }

    /**
     * Derby and the PostgreSQL driver both register a JDBC driver in the same service file, and the
     * license files of the bundled libraries share names, so the build merges the one and files the
     * others by library; this checks it did.
     */
    @Test
    void carriesBothDriversAndTheLicenses() throws Exception {
        try (JarFile jar = new JarFile(toolJar())) {
            String drivers = new String(jar.getInputStream(jar.getEntry("META-INF/services/java.sql.Driver")).readAllBytes(),
                    StandardCharsets.UTF_8);
            ConversionTestBase.assertContains(drivers, "org.apache.derby.jdbc.AutoloadedDriver");
            ConversionTestBase.assertContains(drivers, "org.postgresql.Driver");
            for (String entry : List.of("META-INF/LICENSE", "META-INF/THIRD-PARTY-NOTICES.txt",
                    "META-INF/third-party/derby/LICENSE", "META-INF/third-party/derby/NOTICE",
                    "META-INF/third-party/postgresql/LICENSE", "META-INF/third-party/commons-dbutils/LICENSE.txt",
                    "META-INF/third-party/commons-io/LICENSE.txt", "META-INF/third-party/commons-lang3/LICENSE.txt",
                    "META-INF/third-party/log4j-api/LICENSE", "postgres/postgres-database.sql", "postgres.xml", "default.xml")) {
                assertNotNull(jar.getEntry(entry), entry);
            }
            // THIRD-PARTY-NOTICES.txt points here for the libraries the PostgreSQL driver includes.
            assertTrue(jar.stream().anyMatch(e -> e.getName().startsWith("META-INF/licenses/") && e.getName().endsWith("/LICENSE")),
                    "META-INF/licenses/ has the licenses of the libraries the PostgreSQL driver includes");
            assertEquals("true", jar.getManifest().getMainAttributes().getValue("Multi-Release"));
            String license = new String(jar.getInputStream(jar.getEntry("META-INF/LICENSE")).readAllBytes(), StandardCharsets.UTF_8);
            ConversionTestBase.assertContains(license, "Developed with the moral support of Finnegan the dog.");
        }
    }

    private static String toolJar() {
        String toolJar = System.getProperty("standalone.jar");
        assertNotNull(toolJar, "Run through Maven's integration-test phase, which sets standalone.jar.");
        return toolJar;
    }

    private record Run(int exit, String output) {}

    /**
     * Runs the tool with its input closed and its output in a file, so a tool that waits for an
     * answer, or never ends, fails the test after two minutes instead of hanging the build.
     */
    private Run run(String toolJar, Path workingFolder, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-jar", toolJar));
        command.addAll(List.of(args));
        File output = Files.createTempFile(temp, "run", ".txt").toFile();
        Process process = new ProcessBuilder(command).directory(workingFolder.toFile()).redirectErrorStream(true)
                .redirectOutput(output).start();
        process.getOutputStream().close();
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            fail("the tool did not finish in two minutes: " + Files.readString(output.toPath()));
        }
        return new Run(process.exitValue(), Files.readString(output.toPath()));
    }
}
