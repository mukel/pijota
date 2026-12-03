package org.pijota.extensions.transcend;

import org.pijota.extensions.ExtensionAPI;
import org.pijota.extensions.ExtensionRuntime;
import org.pijota.util.Cli;
import org.pijota.util.ErrorUtil;
import org.pijota.util.ProcessRunner;
import org.pijota.util.SelfBuild;
import org.pijota.util.SelfRespawn;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionException;

final class TranscendenceOrchestrator {
    private final ExtensionAPI api;
    private final ExtensionRuntime runtime;
    private final SelfBuild build;

    public TranscendenceOrchestrator(ExtensionAPI api) {
        this(api, new SelfBuild());
    }

    TranscendenceOrchestrator(ExtensionAPI api, SelfBuild build) {
        this.api = api;
        this.runtime = api.runtime();
        this.build = build;
    }

    // Transcend progress is operation output (build/test/respawn status), not model output, so it goes to the terminal
    // scrollback via the TUI's cursor-bookkept append, never added to the conversation/session message log.
    private String styled(String slot, String text) {
        var ui = runtime.ui();
        return ui != null ? ui.theme().styled(slot, text) : text;
    }

    private void appendPlain(List<String> lines) {
        var ui = runtime.ui();
        if (ui != null)
            ui.appendOutput(lines);
    }

    private boolean busy() {
        return !runtime.isIdle();
    }

    private void beginBusy(String phase) {
        runtime.setStatus("transcend", phase + "\u2026");
    }

    private void endBusy() {
        runtime.clearStatus("transcend");
    }

    private void submitAgent(Runnable task) {
        Thread t = new Thread(task, "transcend");
        t.setDaemon(true);
        t.start();
    }

    // Drive the agent on a prompt and block until the turn completes. The extension surface has no future-returning
    // send (only sendUserMessage + isIdle), so this polls; replacing it with an await-turn primitive on the runtime is
    // tracked separately.
    private void promptSession(String prompt) {
        api.sendUserMessage(prompt);
        try {
            for (int i = 0; i < 200 && runtime.isIdle(); i++)
                Thread.sleep(25); // wait for the turn to start
            while (!runtime.isIdle())
                Thread.sleep(100); // wait for it to finish
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Path sessionFile() {
        return runtime.sessionFile();
    }

    private void setStatusOverride(String status) {
        runtime.setStatus("transcend", status);
    }

    private String projectDir() {
        return runtime.projectDir().toString();
    }

    private boolean isGitRepo() {
        return runtime.isGitRepo();
    }

    void handle(String args) {
        if (!isGitRepo()) {
            appendPlain(List.of(styled("toolError", "not a git repository at " + projectDir()), styled("statusText",
                                            "recovery: run from a git repo root, or set project_dir in settings.json"),
                                            styled("statusText", "  e.g. settings include {\"project_dir\": \"/path/to/pijota\"}")));
            return;
        }
        var parsed = parseTranscendArgs(args);
        if (busy()) {
            appendPlain(List.of(styled("toolError",
                                            "/transcend is unavailable while a turn is running (Esc Esc to interrupt)")));
            return;
        }

        if (parsed.goal() != null) {
            submitGoal(parsed.goal(), parsed.worktreePath());
            return;
        }

        if (parsed.rollback()) {
            rollback();
            return;
        }

        if (parsed.mergeBranch() != null && !parsed.mergeBranch().isEmpty()) {
            merge(parsed.mergeBranch());
            return;
        }

        String effectiveWorktree = parsed.worktreePath() != null ? parsed.worktreePath() : projectDir();
        build(effectiveWorktree, parsed.testMode(), true);
    }

    record TranscendArgs(boolean testMode, boolean rollback, String worktreePath, String mergeBranch, String goal) {
    }

    static TranscendArgs parseTranscendArgs(String args) {
        boolean testMode = false;
        boolean rollback = false;
        String worktreePath = null;
        String mergeBranch = null;
        var goalParts = new ArrayList<String>();

        var tokens = args.split("\\s+");
        int i = 0;
        while (i < tokens.length) {
            if (tokens[i].isEmpty()) {
                i++;
                continue;
            }
            switch (tokens[i]) {
                case "--test" -> testMode = true;
                case "--rollback" -> rollback = true;
                case "--worktree" -> {
                    if (i + 1 < tokens.length)
                        worktreePath = tokens[++i];
                }
                case "--merge" -> {
                    if (i + 1 < tokens.length)
                        mergeBranch = tokens[++i];
                }
                default -> goalParts.add(tokens[i]);
            }
            i++;
        }

        String goal = goalParts.isEmpty() ? null : stripWrappingQuotes(String.join(" ", goalParts));
        return new TranscendArgs(testMode, rollback, worktreePath, mergeBranch, goal);
    }

    private void build(String projectRoot, boolean testMode, boolean showHeader) {
        Path root = Path.of(projectRoot);
        beginBusy("transcending");
        boolean keepBusy = false;
        try {
            if (showHeader)
                appendHeader();
            var steps = new ArrayList<SelfBuild.Step>();
            if (!show(steps, build.preserve(), ""))
                return;
            appendPlain(List.of(styled("statusText", "  … compiling new build (mvn package, this can take a minute)")));
            long start = System.currentTimeMillis();
            var compiled = build.compile(root);
            if (!show(steps, compiled, String.format(Locale.ROOT, "  (%.1fs)",
                                            (System.currentTimeMillis() - start) / 1000.0)))
                return;
            Path jar = compiled.jar();

            if (testMode) {
                appendPlain(List.of(styled("statusText", "  … launching test instance")));
                // The test instance is a full interactive child that takes the terminal. Hand it over (resume()
                // restores raw mode and repaints the prompt afterwards).
                runtime.ui().suspend();
                try {
                    int ec = SelfRespawn.runInteractive(jar, sessionFile(), true);
                    runtime.ui().resume();
                    appendPlain(List.of(styled("statusText", "  ") + stepIcon("✓")
                                                    + styled("statusText", " test instance exited  code " + ec), "",
                                                    styled("toolLabel", "✓ Pijota test build is ready"),
                                                    styled("statusText", "  rollback: /transcend --rollback")));
                } catch (Exception e) {
                    runtime.ui().resume();
                    show(steps, SelfBuild.failed("launch test instance", "Test instance error: " + e.getMessage(),
                                                    compiled.log(), null), "");
                }
                return;
            }

            appendPlain(List.of(styled("statusText", "  → restarting")));
            SelfRespawn.respawn(jar, sessionFile(), true);
            String err = SelfRespawn.lastRespawnError();
            if (err != null)
                show(steps, SelfBuild.failed("restart into new build", err, compiled.log(),
                                                "java -jar " + jar.getFileName()), "");
            else
                keepBusy = true;
        } finally {
            if (!keepBusy)
                endBusy();
        }
    }

    /**
     * Adds a step to the run and shows it: its checklist line when it went well, the whole report (the steps so far,
     * why it stopped, the log, the way back) when it did not. Says whether the run goes on.
     */
    private boolean show(List<SelfBuild.Step> steps, SelfBuild.Step step, String suffix) {
        steps.add(step);
        if (step.ok()) {
            appendPlain(List.of(styled("statusText", "  ") + stepIcon("✓")
                                            + styled("statusText", step.line().substring(2))
                                            + styled("commandMeta", suffix)));
            return true;
        }
        var lines = new ArrayList<String>();
        for (String line : SelfBuild.report(steps))
            lines.add(styled(line.startsWith("  ✕") || line.equals("Still running previous build.")
                                            || line.equals(step.error()) ? "toolError" : "statusText", line));
        appendPlain(lines);
        return false;
    }

    private String stepIcon(String icon) {
        String slot = icon.equals("✓") ? "diffAdd" : "toolError";
        return styled(slot, icon + " ");
    }

    private void appendHeader() {
        appendPlain(List.of(styled("toolLabel", "→ Transcend")));
    }

    private void submitGoal(String goal, String worktreePath) {
        String resolvedWorktree = worktreePath;
        String branchName = null;

        if (resolvedWorktree == null) {
            branchName = generateBranch(goal);
            resolvedWorktree = "../pijota-" + branchName.replace('/', '-');
        }

        appendPlain(List.of("/transcend " + goal));
        beginBusy("transcending");

        String finalWorktree = resolvedWorktree;
        String finalBranch = branchName;
        submitAgent(() -> {
            try {
                if (finalBranch != null) {
                    try {
                        ProcessRunner.Result wtResult = ProcessRunner
                                                        .command("git", "worktree", "add", "-b", finalBranch,
                                                                                        finalWorktree)
                                                        .redirectErrorStream(true).run();
                        if (wtResult.exitCode() != 0) {
                            appendPlain(List.of(styled("toolError", "worktree creation failed:"),
                                                            styled("toolError", wtResult.stdout().strip()),
                                                            styled("statusText", "recovery: rm -rf " + finalWorktree
                                                                                            + " && /transcend "
                                                                                            + goal)));
                            endBusy();
                            return;
                        }
                    } catch (IOException e) {
                        appendPlain(List.of(styled("toolError", "worktree creation error: " + e.getMessage()),
                                                        styled("statusText", "recovery: rm -rf " + finalWorktree
                                                                                        + " && /transcend " + goal)));
                        endBusy();
                        return;
                    }
                }

                var fullPrompt = "TRANSCENDENCE GOAL: " + goal + "\n\n"
                                                + "Implement this goal by modifying pijota's source code. "
                                                + "A git worktree has been prepared at " + finalWorktree
                                                + (finalBranch != null ? " on branch " + finalBranch : "")
                                                + ". Use worktree=\"" + finalWorktree
                                                + "\" for ALL transcendence actions " + "(build, test, respawn).\n\n"
                                                + "Workflow:\n" + "1. Edit source files under " + finalWorktree
                                                + "/src/main/java/org/pijota/\n"
                                                + "2. transcendence action=\"build\" worktree=\"" + finalWorktree
                                                + "\"\n" + "3. transcendence action=\"test\" worktree=\""
                                                + finalWorktree + "\"\n"
                                                + "4. Verify only with the worktree jar, never with a bare `"
                                                + Cli.name() + "` command. " + "Use `java -jar " + finalWorktree
                                                + "/target/<built-jar> ...` for smoke checks. "
                                                + "If the feature is TUI-only and cannot be automated, inspect the command dispatch code and continue.\n"
                                                + "5. Respawn is mandatory after build/test pass. Do not end the turn before calling: "
                                                + "transcendence action=\"respawn\" worktree=\"" + finalWorktree + "\""
                                                + (finalBranch != null ? " mergeBranch=\"" + finalBranch + "\"" : "")
                                                + "\n"
                                                + "6. Do not ask the user to merge; the replacement process will merge automatically.\n"
                                                + "7. Ignore inconclusive verification from the wrong executable; fix real failures only.\n\n"
                                                + "Work autonomously - do not ask for permission at each step.";
                promptSession(fullPrompt);
                finalizeGoal(finalWorktree, finalBranch);
            } catch (CompletionException e) {
                setStatusOverride("Error: " + ErrorUtil.message(e.getCause()));
            } finally {
                if (!SelfRespawn.isRespawnInProgress()) {
                    endBusy();
                }
            }
        });
    }

    private void finalizeGoal(String worktree, String branch) {
        if (SelfRespawn.isPending() || SelfRespawn.isRespawnInProgress())
            return;
        Path root = Path.of(worktree);
        appendPlain(List.of(styled("toolLabel", "→ Transcend"), styled("statusText", "  … finalizing worktree build")));
        var steps = new ArrayList<SelfBuild.Step>();
        var compiled = build.compile(root);
        if (!show(steps, compiled, "") || !show(steps, build.test(root), ""))
            return;
        build.preserve(); // best effort: the goal's own build is what is about to run
        if (!build.requestRespawn(compiled.jar(), branch, root)) {
            appendPlain(List.of(styled("statusWarn", "  … restart already pending")));
            return;
        }
        appendPlain(List.of(styled("statusText", "  → restarting")));
        SelfRespawn.maybeRespawn();
    }

    private void rollback() {
        if (!build.canRollback()) {
            appendPlain(List.of(styled("toolError", "no backup jar - nothing to rollback to"),
                                            styled("statusText", "recovery: mvn package -Pfat -q && /transcend")));
            return;
        }

        Path jar = build.currentJar();
        if (jar == null)
            jar = build.findJarIn(Path.of(projectDir()));
        if (jar == null) {
            appendPlain(List.of(styled("toolError", "cannot determine target jar for rollback"), styled("statusText",
                                            "recovery: cp target/pijota-backup.jar target/pijota-$(date +%s).jar")));
            return;
        }

        try {
            build.rollback(jar);
        } catch (Exception e) {
            appendPlain(List.of(styled("toolError", "rollback failed: " + e.getMessage()),
                                            styled("statusText", "recovery: cp target/pijota-backup.jar " + jar)));
            return;
        }

        appendPlain(List.of(styled("toolLabel", "→ Transcend"), styled("statusText", "  ✓ restored previous build"),
                                        styled("statusText", "  → restarting")));
        SelfRespawn.respawn(jar, sessionFile(), true);
        String err = SelfRespawn.lastRespawnError();
        if (err != null)
            show(new ArrayList<>(List.of(new SelfBuild.Step("✓ restored previous build", null, null, null, jar))),
                                            SelfBuild.failed("restart", err, null, SelfBuild.PACKAGE), "");
    }

    private void merge(String branch) {
        appendPlain(List.of(styled("toolLabel", "→ Transcend"), styled("statusText", "  … merging " + branch)));

        ProcessRunner.Result mergeResult;
        try {
            mergeResult = SelfRespawn.mergeBranch(branch);
        } catch (Exception e) {
            appendPlain(List.of(styled("toolError", "merge error: " + e.getMessage()), styled("statusText",
                                            "recovery: git merge --abort && /transcend --merge " + branch)));
            return;
        }

        if (mergeResult.exitCode() != 0) {
            String output = mergeResult.stdout().isBlank() ? "[no output]" : mergeResult.stdout().strip();
            appendPlain(List.of(styled("toolError", "  ✕ merge failed  exit " + mergeResult.exitCode()),
                                            styled("toolError", output)));
            return;
        }

        appendPlain(List.of(styled("statusText", "  ✓ merge complete")));
        build(projectDir(), false, false);
    }

    static String generateBranch(String goal) {
        String slug = goal.toLowerCase().replaceAll("[^a-z0-9\\s-]", "").replaceAll("\\s+", "-")
                                        .replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
        if (slug.length() > 30)
            slug = slug.substring(0, 30).replaceAll("-$", "");
        if (slug.isBlank())
            slug = "update";
        String ts = String.format(Locale.ROOT, "%tH%<tM%<tS", System.currentTimeMillis());
        return "feat/" + slug + "-" + ts;
    }

    static String stripWrappingQuotes(String value) {
        if (value == null || value.length() < 2)
            return value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
