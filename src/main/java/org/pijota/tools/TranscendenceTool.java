package org.pijota.tools;

import org.pijota.llm.ToolSchema;
import org.pijota.util.SelfBuild;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Builds, tests and respawns pijota from its own edited source. The self-modification path, JVM only. */
public class TranscendenceTool implements Tool {
    private final SelfBuild build;

    public TranscendenceTool() {
        this(new SelfBuild());
    }

    TranscendenceTool(SelfBuild build) {
        this.build = build;
    }

    @Override
    public String name() {
        return "transcendence";
    }

    @Override
    public String description() {
        return "Self-modification tool. Edit pijota's own source code, then use this tool to build, test, or respawn. "
                                        + "Actions: 'build' (mvn package), 'test' (mvn test), "
                                        + "'respawn' (build + restart with new jar), 'rollback' (restore backup jar + restart). "
                                        + "Use 'worktree' param to operate on a git worktree path. "
                                        + "Always build and test before respawning. After build/test pass, respawn is mandatory; do not stop "
                                        + "because a manual verification command was inconclusive or used the wrong executable. If respawn fails, use rollback to revert.";
    }

    @Override
    public Map<String, Object> schema() {
        return ToolSchema.object().str("action", "Action: 'build', 'test', 'respawn', or 'rollback'", true).str(
                                        "worktree",
                                        "Optional path to git worktree. If set, operates on that worktree instead of current directory.")
                                        .str("mergeBranch", "Optional branch to merge into the original checkout after successful respawn. Use with action='respawn'.")
                                        .build();
    }

    @Override
    public ExecutionMode executionMode() {
        return ExecutionMode.SEQUENTIAL;
    }

    @Override
    public CompletableFuture<ToolResult> execute(String toolCallId, Args args, String sessionCwd) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String action = args.getString("action");
                if (action == null || action.isBlank())
                    return ToolResult.error("Missing required field: action");

                String worktree = args.getString("worktree");
                String mergeBranch = args.getString("mergeBranch");
                Path projectRoot = resolveProjectRoot(worktree, sessionCwd);

                return switch (action.strip().toLowerCase(Locale.ROOT)) {
                    case "build" -> doBuild(projectRoot);
                    case "test" -> doTest(projectRoot);
                    case "respawn" -> doRespawn(projectRoot, mergeBranch);
                    case "rollback" -> doRollback(projectRoot);
                    default ->
                        ToolResult.error("Unknown action: " + action + ". Valid: build, test, respawn, rollback");
                };
            } catch (Exception e) {
                return ToolResult.error("✕ Transcend failed\n\n" + e.getMessage());
            }
        });
    }

    static Path resolveProjectRoot(String worktree, String sessionCwd) {
        if (worktree != null && !worktree.isBlank()) {
            return Path.of(worktree).toAbsolutePath().normalize();
        }
        // Prefer the agent's threaded cwd over the global process cwd; user.dir only as a last resort.
        String dir = sessionCwd != null && !sessionCwd.isBlank() ? sessionCwd : System.getProperty("user.dir");
        return Path.of(dir);
    }

    /**
     * Preserves the running build (best effort: a model rebuilding from a classes directory has no jar to keep, and the
     * build is still worth doing) and compiles the new one. The steps so far, the compile last.
     */
    private List<SelfBuild.Step> preserveAndCompile(Path root) {
        return List.of(build.preserve(), build.compile(root));
    }

    ToolResult doBuild(Path root) {
        var steps = preserveAndCompile(root);
        var compiled = steps.getLast();
        if (!compiled.ok())
            return failure(steps);
        return ToolResult.success(checklist(steps), details(compiled, null));
    }

    ToolResult doTest(Path root) {
        var tested = build.test(root);
        if (!tested.ok())
            return failure(List.of(tested));
        return ToolResult.success(checklist(List.of(tested))
                                        + "\n\nNext: transcendence action=\"respawn\" with the same worktree.",
                                        details(tested, null));
    }

    ToolResult doRespawn(Path root, String mergeBranch) {
        var steps = preserveAndCompile(root);
        var compiled = steps.getLast();
        if (!compiled.ok())
            return failure(steps);
        if (!build.requestRespawn(compiled.jar(), mergeBranch, root))
            return ToolResult.success(checklist(steps) + "\n  … restart already pending",
                                            Map.of("jar", compiled.jar().getFileName().toString(), "warning",
                                                                            "respawn already pending"));
        return ToolResult.success(checklist(steps)
                                        + "\n  ✓ restart queued\n\n✓ Pijota will restart into the new build after this turn.",
                                        details(compiled, mergeBranch));
    }

    ToolResult doRollback(Path root) {
        if (!build.canRollback())
            return ToolResult.error("No backup jar found. Nothing to rollback to." + "\nRecovery: " + SelfBuild.PACKAGE
                                            + " && retry transcend");
        Path jar = build.findJarIn(root);
        if (jar == null)
            jar = build.currentJar();
        if (jar == null)
            return ToolResult.error("Cannot determine target jar for rollback. "
                                            + "Restore manually: cp target/pijota-backup.jar target/<jar>");
        try {
            build.rollback(jar);
        } catch (IOException e) {
            return ToolResult.error("Rollback failed: " + e.getMessage() + "\nRecovery: cp target/pijota-backup.jar "
                                            + jar);
        }
        build.requestRespawn(jar, null, null);
        return ToolResult.success("→ Transcend\n  ✓ restored previous build\n  ✓ restart queued");
    }

    private static String checklist(List<SelfBuild.Step> steps) {
        var sb = new StringBuilder("→ Transcend");
        for (var step : steps)
            sb.append("\n  ").append(step.line());
        return sb.toString();
    }

    private static ToolResult failure(List<SelfBuild.Step> steps) {
        return ToolResult.error("→ Transcend\n" + String.join("\n", SelfBuild.report(steps)));
    }

    private static Map<String, Object> details(SelfBuild.Step step, String mergeBranch) {
        var details = new LinkedHashMap<String, Object>();
        if (step.jar() != null)
            details.put("jar", step.jar().getFileName().toString());
        if (step.log() != null)
            details.put("log", step.log().toString());
        if (mergeBranch != null && !mergeBranch.isBlank())
            details.put("mergeBranch", mergeBranch.strip());
        return details;
    }
}
