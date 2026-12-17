// SPDX-License-Identifier: MPL-2.0
// SPDX-FileCopyrightText: Open Integration Engine

package com.diridium.derbytopostgres;

import java.io.BufferedReader;
import java.io.Console;
import java.io.OutputStream;
import java.io.PrintStream;

/**
 * Copies the embedded Derby database of an OIE installation, from a release
 * {@link Refusals#SUPPORTED_VERSIONS} names, into an empty PostgreSQL database. The README has the
 * steps around it.
 */
public final class DerbyToPostgres {

    /**
     * Where Derby's own log goes: nowhere. Derby reads the field named by derby.stream.error.field
     * once, when it boots; errors still reach the user as exceptions.
     */
    public static final OutputStream DERBY_LOG = OutputStream.nullOutputStream();

    /**
     * Added to a failure caused by running out of memory. The tool holds a batch of rows at a time,
     * and a large value takes a few times its size while it is sent.
     */
    static final String MORE_MEMORY = System.lineSeparator() + "The tool ran out of memory. Run it again with more, "
            + "for example: java -Xmx4g -jar oie-derby-to-postgres.jar ...";

    private DerbyToPostgres() {}

    public static void main(String[] args) {
        // Before anything touches DriverManager: loading the drivers boots Derby, which would
        // otherwise write derby.log into the current folder.
        quietLibraries();

        Options options;
        try {
            options = Options.parse(args);
        } catch (Options.UsageException e) {
            System.err.println(e.getMessage());
            System.err.println();
            System.err.println(Options.usage());
            System.exit(2);
            return;
        }
        if (options == null) {
            System.out.println(Options.usage());
            return;
        }

        // Asks on the console when there is a terminal behind it; null when the tool runs without one,
        // such as from a script or in a container started without a terminal.
        Console console = System.console();
        BufferedReader answers = console == null || !isTerminal(console) ? null : new BufferedReader(console.reader());
        try {
            new Conversion(options, System.out, answers).run();
        } catch (ConversionException | OutOfMemoryError | RuntimeException e) {
            System.exit(failed(e, System.err));
        }
    }

    /**
     * Says why the conversion failed, and returns the exit code. An unexpected failure gets its
     * stack trace, which is what a bug report needs; running out of memory gets advice instead.
     */
    static int failed(Throwable failure, PrintStream err) {
        err.println();
        if (failure instanceof ConversionException) {
            err.println("Conversion failed: " + failure.getMessage());
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException || (cause instanceof Error && !(cause instanceof OutOfMemoryError))) {
                cause.printStackTrace(err);
            }
        } else if (failure instanceof OutOfMemoryError) {
            err.println("Conversion failed: " + failure + MORE_MEMORY);
        } else {
            err.println("Conversion failed with an unexpected error:");
            failure.printStackTrace(err);
        }
        return 1;
    }

    /**
     * Java 22 to 24 return a console from System.console() even when the output goes to a file, and
     * the question would then go into the file while the tool waits for an answer. Those versions
     * have Console.isTerminal(), which says whether there is a terminal; on 17 to 21 a console
     * always is one.
     */
    static boolean isTerminal(Console console) {
        try {
            return (Boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (NoSuchMethodException e) {
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /**
     * Keeps Derby from writing derby.log, and log4j, which Donkey's statement loader logs through,
     * from announcing that it has no logging library: the jar carries only log4j's API, whose own
     * simple logger still prints errors.
     */
    static void quietLibraries() {
        System.setProperty("derby.stream.error.field", DerbyToPostgres.class.getName() + ".DERBY_LOG");
        System.setProperty("log4j2.loggerContextFactory", "org.apache.logging.log4j.simple.SimpleLoggerContextFactory");
    }
}
