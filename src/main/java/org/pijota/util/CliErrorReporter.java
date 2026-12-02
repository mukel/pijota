package org.pijota.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small, terminal-facing error reporter. Keeps user-facing messages concise while routing full diagnostics to the
 * configured SLF4J backend (file/JSON). Used for startup and fatal errors where the TUI is not yet available.
 */
public final class CliErrorReporter {

    private static final Logger logger = LoggerFactory.getLogger(CliErrorReporter.class);

    private CliErrorReporter() {}

    /** Logs the full error and prints a concise message to stderr. Returns a non-zero exit code. */
    public static int fatal(String message, Throwable cause) {
        logger.error(message, cause);
        System.err.println("Error: " + message);
        if (cause != null) {
            // route through ErrorUtil: unwraps Completion/ExecutionException wrappers and scrubs secrets (API keys,
            // bearer tokens) so a fatal never leaks credentials to the terminal; same contract as every other path.
            String detail = ErrorUtil.message(cause);
            if (!detail.isBlank())
                System.err.println("Cause: " + detail);
        }
        return 1;
    }

    /**
     * A failure the user can act on: its own message and what to do about it, with no "Pijota failed / Cause:" headline
     * to read as a crash. The log still gets the stack, for when it is one after all.
     */
    public static int fatal(Throwable cause, String hint) {
        String message = ErrorUtil.message(cause);
        logger.error(message, cause);
        System.err.println("Error: " + message);
        if (hint != null && !hint.isBlank())
            System.err.println(hint);
        return 1;
    }

    /** Logs and prints a concise fatal message. Returns a non-zero exit code. */
    public static int fatal(String message) {
        logger.error(message);
        System.err.println("Error: " + message);
        return 1;
    }

    /** Logs and prints a concise, non-fatal warning to stderr (the file log alone is invisible to a CLI user). */
    public static void warn(String message) {
        logger.warn(message);
        System.err.println("Warning: " + message);
    }
}
