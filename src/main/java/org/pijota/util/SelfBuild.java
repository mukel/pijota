package org.pijota.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Rebuilding pijota from its own source, the steps both faces of transcendence run: the model's tool and the
 * {@code /transcend} command. Each step says how it went, and the faces only present it. The steps used to be written
 * out four times (the tool's build and respawn, the command, a goal's final build), each with its own wording of the
 * same failures.
 *
 * <p>
 * The methods under "the outside world" (the running jar, Maven, the restart) are overridable, so tests can stand in
 * for it.
 */
public class SelfBuild {
    /** How to do by hand what {@link #compile} and {@link #test} do. */
    public static final String PACKAGE = "mvn package -Pfat -q", TEST = "mvn test";

    /**
     * One step: its checklist line ({@code ✓ compiled new build  pijota.jar}), and when it failed, why, its log and the
     * way to recover by hand.
     */
    public record Step(String line, String error, Path log, String recovery, Path jar) {
        public boolean ok() {
            return error == null;
        }
    }

    private static Step done(String what, Path log, Path jar) {
        return new Step("✓ " + what, null, log, null, jar);
    }

    /** A failed step of a frontend's own, such as the restart, for {@link #report}. */
    public static Step failed(String what, String error, Path log, String recovery) {
        return new Step("✕ " + what, error, log, recovery, null);
    }

    /** Backs up the running build, so a bad one can be rolled back. */
    public Step preserve() {
        try {
            backupJar(currentJar());
            return done("preserved current build", null, null);
        } catch (Exception e) {
            return failed("preserve current build", "Cannot preserve current build: " + e.getMessage(), null, PACKAGE);
        }
    }

    /** Builds the jar in {@code root}; the step carries it. */
    public Step compile(Path root) {
        var run = run("compile new build", "Build", root, PACKAGE, "build", true);
        if (!run.ok())
            return run;
        Path jar = findJarIn(root);
        if (jar == null || !Files.exists(jar))
            return failed("compile new build",
                                            "Build finished, but no jar was found in " + root.resolve("target") + ".",
                                            run.log(), PACKAGE);
        return done("compiled new build  " + jar.getFileName(), run.log(), jar);
    }

    /** Runs the tests in {@code root}. */
    public Step test(Path root) {
        var run = run("run tests", "Tests", root, TEST, "test", false);
        return run.ok() ? done("tests passed", run.log(), null) : run;
    }

    private Step run(String what, String noun, Path root, String recovery, String label, boolean packageJar) {
        if (!Files.exists(root.resolve("pom.xml")))
            return failed(what, "No pom.xml found at " + root + ".", null, "cd " + root + " && " + recovery);
        ProcessRunner.Result result;
        try {
            result = packageJar ? buildJar(root) : runTests(root);
        } catch (IOException e) {
            return ProcessRunner.isCommandNotFound(e)
                                            ? failed(what, "Maven (mvn) not found on PATH. Install Maven "
                                                                            + "(https://maven.apache.org) or add it to PATH.",
                                                                            null, null)
                                            : failed(what, noun + " error: " + e.getMessage(), null, recovery);
        }
        Path log = writeLog(label, result.stdout());
        if (result.timedOut() || result.exitCode() != 0)
            return failed(what, noun + (result.timedOut() ? " timed out." : " exited " + result.exitCode() + "."), log,
                                            recovery);
        return done(what, log, null);
    }

    /**
     * The report of a run that stopped: its steps so far, then why, where the log is, and the way back. The last step
     * is the one that failed.
     */
    public static List<String> report(List<Step> steps) {
        var lines = new ArrayList<String>();
        for (var step : steps)
            lines.add("  " + step.line());
        Step failed = steps.get(steps.size() - 1);
        lines.add("");
        lines.add("Still running previous build.");
        lines.add(failed.error());
        if (failed.log() != null)
            lines.add("log: " + failed.log());
        if (failed.recovery() != null)
            lines.add("recovery: " + failed.recovery());
        return lines;
    }

    /** The output of a long step, kept where the report can point to it; null when there was none to keep. */
    static Path writeLog(String label, String output) {
        if (output == null || output.isBlank())
            return null;
        try {
            Path dir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "pijota"));
            Path file = Files.createTempFile(dir, "transcend-" + label + "-", ".log");
            Files.writeString(file, output, StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            return null;
        }
    }

    // -- the outside world --

    public Path currentJar() {
        return SelfRespawn.findCurrentJar();
    }

    public void backupJar(Path jar) throws IOException {
        SelfRespawn.backupJar(jar);
    }

    public ProcessRunner.Result buildJar(Path root) throws IOException {
        return SelfRespawn.buildJar(root);
    }

    public ProcessRunner.Result runTests(Path root) throws IOException {
        return ProcessRunner.command("mvn", "test").workDir(root).redirectErrorStream(true).run();
    }

    public Path findJarIn(Path root) {
        return SelfRespawn.findJarIn(root);
    }

    public boolean requestRespawn(Path jar, String mergeBranch, Path mergeWorktree) {
        return SelfRespawn.requestRespawn(jar, mergeBranch, mergeWorktree);
    }

    public boolean canRollback() {
        return SelfRespawn.canRollback();
    }

    public void rollback(Path jar) throws IOException {
        SelfRespawn.rollback(jar);
    }
}
