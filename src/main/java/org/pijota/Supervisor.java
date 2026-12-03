package org.pijota;

import org.pijota.util.Platform;
import org.pijota.util.ProcessRunner;
import org.pijota.util.SelfRespawn;
import org.pijota.util.Util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class Supervisor {
    private static final Logger logger = LoggerFactory.getLogger(Supervisor.class);

    private Supervisor() {}

    /** The worker this supervisor is currently waiting on, so the shutdown hook can take it with us. */
    private static volatile Process worker;

    static int run(String[] originalArgs) throws IOException, InterruptedException {
        // Measured: without this, killing the supervisor left the worker running and reparented to systemd, still
        // serving HTTP. That is where week-old `--worker web` processes come from. This covers the signals a JVM can
        // see; SIGKILL cannot be caught here at all, which is why the worker also watches for us going away.
        Runtime.getRuntime().addShutdownHook(new Thread(Supervisor::stopWorker, "pijota-supervisor-shutdown"));
        SelfRespawn.clearRestartRequest();
        SelfRespawn.markStartupHealthy(); // clear any stale boot sentinel from a prior run
        var cwd = Path.of(System.getProperty("user.dir")).toFile();
        List<String> command = initialWorkerCommand(originalArgs);
        boolean respawned = false; // is the current command a respawn (vs the initial launch)?
        boolean rolledBack = false; // auto-rollback is one-shot, to avoid a crash loop
        String tty = ttySettings();

        while (true) {
            if (respawned)
                SelfRespawn.markBooting(); // arm the boot-health check; the worker clears it once it starts cleanly
            var child = new ProcessBuilder(command).inheritIO().directory(cwd).start();
            worker = child;
            int exitCode = child.waitFor();

            var restart = SelfRespawn.readRestartRequest();
            if (restart.isPresent()) {
                command = restart.get();
                SelfRespawn.clearRestartRequest();
                respawned = true;
                continue;
            }

            if (exitCode != 0)
                restoreTerminal(tty);

            // No restart requested. If a freshly-respawned build crashed without ever signalling a healthy startup,
            // auto-roll-back to the previous build. A self-modification that compiles + tests but dies on boot must
            // never brick the agent. The session arg is carried over, so the conversation is preserved.
            if (respawned && exitCode != 0 && !rolledBack && SelfRespawn.isBooting()) {
                var rollback = SelfRespawn.autoRollbackCommand(command);
                if (rollback.isPresent()) {
                    logger.warn("New build failed to start (exit {}); rolled back to the previous build; session preserved",
                                                    exitCode);
                    command = rollback.get();
                    rolledBack = true; // respawned is already true here; the rollback relaunch is armed next loop
                    SelfRespawn.markStartupHealthy(); // reset the sentinel before relaunching the good build
                    continue;
                }
            }
            SelfRespawn.markStartupHealthy(); // clear the sentinel on a clean/normal exit
            return exitCode;
        }
    }

    /**
     * Takes the worker with us, and its own children with it.
     *
     * <p>
     * killTree, not a hand-rolled destroy: the worker spawns sub-agent JVMs and tunnel processes, and killing only the
     * worker leaves those reparented and running -- which is the bug this whole hook exists to stop, one generation
     * down.
     */
    static void stopWorker() {
        ProcessRunner.killTree(worker);
    }

    /** The terminal's settings as {@code stty -g} prints them, or null off a terminal and on Windows. */
    private static String ttySettings() {
        if (Platform.isWindows() || !Util.stdoutIsTerminal())
            return null;
        try {
            var stty = new ProcessBuilder("stty", "-g").redirectInput(new File("/dev/tty"))
                                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String settings = new String(stty.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            return stty.waitFor() == 0 && !settings.isEmpty() ? settings : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Puts the terminal back after a worker that could not: killed outright, out of memory, crashed in native code. Its
     * own shutdown hook restores the terminal on every exit a JVM sees; these it never sees, and the shell was left raw
     * and in the Kitty keyboard protocol, where Ctrl+C and other shortcuts arrive as escape sequences it does not act
     * on. Harmless after a worker that did restore it: the modes are reset, a Kitty pop with nothing pushed is ignored,
     * and the settings are the ones the worker started from.
     */
    static void restoreTerminal(String ttySettings) {
        if (ttySettings == null)
            return;
        // Kitty keyboard pop (KittyKeyboard.DISABLE), end sync, bracketed paste off, autowrap on, cursor, colours; then
        // the frame from its caret row down, where a dead TUI leaves the cursor, so the shell's prompt does not land
        // inside the rule and footer.
        System.out.print("\033[<u\033[?2026l\033[?2004l\033[?7h\033[?25h\033[0m\r\033[J");
        System.out.flush();
        try {
            new ProcessBuilder("stty", ttySettings).redirectInput(new File("/dev/tty")).start().waitFor();
        } catch (Exception ignored) {}
    }

    /** Package-private so the -D propagation can be asserted; it has no other reason to be visible. */
    static List<String> initialWorkerCommand(String[] originalArgs) {
        var command = new ArrayList<String>();
        command.add(SelfRespawn.resolveJava());
        command.addAll(SelfRespawn.jvmOptions());

        // -jar throws the classpath away and takes only what the jar's own manifest declares, which is everything
        // for the shaded build and nothing for any other. A one entry classpath IS that shaded jar, so -jar is right.
        // Anything longer means the dependencies were resolved onto the classpath -- jbang, mvn exec, an IDE, a plain
        // java -cp -- and handing the child -jar starts it with pijota's own classes and nothing else, where it dies
        // in Main's static initializer looking for a logger. That is what a release from Maven Central looks like:
        // a thin jar beside its dependencies, which is exactly the arrangement this used to break on.
        String classpath = System.getProperty("java.class.path", "");
        Path jar = SelfRespawn.findCurrentJar();
        if (jar != null && !classpath.contains(File.pathSeparator)) {
            command.add("-jar");
            command.add(jar.toAbsolutePath().toString());
        } else {
            command.add("-cp");
            command.add(classpath);
            command.add(Main.class.getName());
        }

        command.add("--worker");
        command.addAll(Arrays.asList(originalArgs));
        return command;
    }
}
