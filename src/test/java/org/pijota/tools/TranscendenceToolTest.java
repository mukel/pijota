package org.pijota.tools;

import org.pijota.util.ProcessRunner;
import org.pijota.util.SelfBuild;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.pijota.testkit.ToolRunner.run;

class TranscendenceToolTest {

    @TempDir
    Path tempDir;

    // ─── test fixture: a TranscendenceTool whose external deps are stubbed ───

    /** Maven, the jars and the restart, stood in for. */
    private static class StubBuild extends SelfBuild {
        ProcessRunner.Result buildResult = new ProcessRunner.Result(0, "BUILD SUCCESS", "", false, false);
        ProcessRunner.Result testResult = new ProcessRunner.Result(0, "Tests run: 1", "", false, false);
        boolean jarFound = true;
        boolean respawnResult = true;
        boolean canRollbackResult = false;
        boolean backupFails = false;
        boolean rollbackFails = false;
        boolean mvnNotFound = false;
        boolean buildThrows = false;
        Path currentJar = Path.of("target", "pijota-current.jar");

        @Override
        public Path currentJar() {
            return currentJar;
        }

        @Override
        public void backupJar(Path jar) throws IOException {
            if (backupFails)
                throw new IOException("backup failed");
        }

        @Override
        public ProcessRunner.Result buildJar(Path projectRoot) throws IOException {
            if (buildThrows)
                throw new IOException("build exploded");
            if (mvnNotFound)
                throw new IOException("Cannot run program \"mvn\": error=2, No such file or directory");
            return buildResult;
        }

        @Override
        public Path findJarIn(Path projectDir) {
            return jarFound ? projectDir.resolve("target").resolve("pijota-test.jar") : null;
        }

        @Override
        public ProcessRunner.Result runTests(Path projectRoot) throws IOException {
            if (mvnNotFound)
                throw new IOException("Cannot run program \"mvn\": error=2, No such file or directory");
            return testResult;
        }

        @Override
        public boolean requestRespawn(Path jar, String mergeBranch, Path mergeWorktree) {
            return respawnResult;
        }

        @Override
        public boolean canRollback() {
            return canRollbackResult;
        }

        @Override
        public void rollback(Path jar) throws IOException {
            if (rollbackFails)
                throw new IOException("rollback I/O error");
        }
    }

    /** The tool over {@link StubBuild}; {@code stub} is the knob. */
    private static class TestTranscendenceTool extends TranscendenceTool {
        final StubBuild stub;

        TestTranscendenceTool() {
            this(new StubBuild());
        }

        private TestTranscendenceTool(StubBuild stub) {
            super(stub);
            this.stub = stub;
        }
    }

    private Path projectWithPom() throws IOException {
        var dir = Files.createTempDirectory(tempDir, "project");
        Files.writeString(dir.resolve("pom.xml"), "<project></project>");
        var target = Files.createDirectories(dir.resolve("target"));
        Files.writeString(target.resolve("pijota-test.jar"), "dummy");
        return dir;
    }

    // ─── metadata ───

    @Test
    void nameIsTranscendence() {
        assertEquals("transcendence", new TranscendenceTool().name());
    }

    @Test
    void executionModeIsSequential() {
        assertEquals(Tool.ExecutionMode.SEQUENTIAL, new TranscendenceTool().executionMode());
    }

    @Test
    void descriptionDescribesSelfModification() {
        var tool = new TranscendenceTool();
        assertNotNull(tool.description());
        assertTrue(tool.description().toLowerCase().contains("transcend")
                                        || tool.description().toLowerCase().contains("self"),
                                        "description should mention transcendence: " + tool.description());
    }

    @Test
    void schemaHasActionRequired() {
        assertTrue(new TranscendenceTool().schema().get("required") instanceof List);
    }

    @Test
    void defaultEnabledIsTrue() {
        assertTrue(new TranscendenceTool().defaultEnabled());
    }

    // ─── resolveProjectRoot ───

    @Test
    void resolveProjectRootUsesWorktreeWhenProvided() {
        var path = TranscendenceTool.resolveProjectRoot("/custom/worktree", "/ignored/session/cwd");
        assertEquals(Path.of("/custom/worktree").toAbsolutePath().normalize(), path);
    }

    @Test
    void resolveProjectRootUsesSessionCwdWhenNoWorktree() {
        assertEquals(Path.of("/some/session/dir"), TranscendenceTool.resolveProjectRoot(null, "/some/session/dir"));
    }

    @Test
    void resolveProjectRootFallsBackWhenNull() {
        assertNotNull(TranscendenceTool.resolveProjectRoot(null, null));
        assertTrue(TranscendenceTool.resolveProjectRoot(null, null).isAbsolute());
    }

    @Test
    void resolveProjectRootFallsBackWhenBlank() {
        assertNotNull(TranscendenceTool.resolveProjectRoot("  ", "  "));
        assertTrue(TranscendenceTool.resolveProjectRoot("  ", "  ").isAbsolute());
    }

    // ─── the failure report ───

    @Test
    void theReportListsTheStepsThenWhyTheLogAndTheWayBack() {
        var report = String.join("\n", SelfBuild.report(List.of(new SelfBuild.Step("✓ step1", null, null, null, null),
                                        SelfBuild.failed("step2", "error message", Path.of("/tmp/log"),
                                                                        "mvn package -Pfat -q"))));
        assertTrue(report.contains("✓ step1") && report.contains("✕ step2"), report);
        assertTrue(report.contains("Still running previous build"), report);
        assertTrue(report.contains("error message") && report.contains("log: /tmp/log"), report);
        assertTrue(report.contains("recovery: mvn package -Pfat -q"), report);
    }

    @Test
    void theReportLeavesOutALogOrRecoveryItDoesNotHave() {
        var report = String.join("\n", SelfBuild.report(List.of(SelfBuild.failed("step", "msg", null, null))));
        assertFalse(report.contains("log:") || report.contains("recovery:") || report.contains("null"), report);
    }

    // ─── execute() action dispatch ───

    @Test
    void executeWithUnknownActionReturnsError() {
        var result = run(new TranscendenceTool(), Map.of("action", "invalid"), "/cwd");
        assertTrue(result.isError());
        assertTrue(result.content().contains("Unknown action"));
    }

    @Test
    void executeWithUppercaseUnknownActionReturnsError() {
        var result = run(new TranscendenceTool(), Map.of("action", "FOO"), "/cwd");
        assertTrue(result.isError());
        assertTrue(result.content().contains("Unknown action"));
    }

    @Test
    void executeWithMissingActionReturnsError() {
        var result = run(new TranscendenceTool(), Map.of(), "/cwd");
        assertTrue(result.isError());
        assertTrue(result.content().contains("Missing required field"));
    }

    @Test
    void executeWithBlankActionReturnsError() {
        var result = run(new TranscendenceTool(), Map.of("action", "  "), "/cwd");
        assertTrue(result.isError());
    }

    @Test
    void executeActionIsCaseInsensitive() {
        var tool = new TestTranscendenceTool();
        tool.stub.jarFound = false;
        var result = run(tool, Map.of("action", "BUILD", "worktree", "/tmp/no-pom"), "/cwd");
        assertTrue(result.isError());
        assertTrue(result.content().contains("No pom.xml"));
    }

    @Test
    void executeExceptionReturnsError() {
        var tool = new TranscendenceTool(new SelfBuild() {
            @Override
            public Path currentJar() {
                throw new RuntimeException("unexpected");
            }
        });
        var result = run(tool, Map.of("action", "build", "worktree", "/tmp/nonexistent-pom"), "/cwd");
        assertTrue(result.isError());
    }

    // ─── doBuild ───

    @Test
    void buildWithoutPomXmlReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doBuild(tempDir);
        assertTrue(result.isError());
        assertTrue(result.content().contains("No pom.xml"));
    }

    @Test
    void buildSuccessReturnsSuccessWithJarName() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doBuild(projectWithPom());
        assertFalse(result.isError());
        assertTrue(result.content().contains("compiled new build"));
        assertTrue(result.content().contains("pijota-test.jar"));
    }

    @Test
    void buildFailureReturnsErrorWithExitCode() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.buildResult = new ProcessRunner.Result(1, "BUILD FAILURE", "", false, false);
        var result = tool.doBuild(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("Build exited 1"));
    }

    @Test
    void buildTimeoutReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.buildResult = new ProcessRunner.Result(0, "", "", true, false);
        var result = tool.doBuild(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("timed out"));
    }

    @Test
    void buildSucceedsButNoJarReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.jarFound = false;
        var result = tool.doBuild(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("no jar was found"));
    }

    @Test
    void buildMvnNotFoundReturnsSpecificError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.mvnNotFound = true;
        var result = tool.doBuild(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("Maven (mvn) not found"));
    }

    @Test
    void buildIOExceptionReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.buildThrows = true;
        var result = tool.doBuild(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("Build error"));
        assertTrue(result.content().contains("build exploded"));
    }

    @Test
    void buildBackupFailureIsNonFatal() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.backupFails = true;
        var result = tool.doBuild(projectWithPom());
        assertFalse(result.isError());
        assertTrue(result.content().contains("compiled new build"));
    }

    @Test
    void buildSuccessDetailsIncludeLog() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.buildResult = new ProcessRunner.Result(0, "BUILD SUCCESS output", "", false, false);
        var result = tool.doBuild(projectWithPom());
        assertFalse(result.isError());
        assertNotNull(result.details().get("log"));
    }

    // ─── doTest ───

    @Test
    void testWithoutPomXmlReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doTest(tempDir);
        assertTrue(result.isError());
        assertTrue(result.content().contains("No pom.xml"));
    }

    @Test
    void testSuccessReturnsPassedMessage() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doTest(projectWithPom());
        assertFalse(result.isError());
        assertTrue(result.content().contains("tests passed"));
        assertTrue(result.content().contains("respawn"));
    }

    @Test
    void testFailureReturnsErrorWithExitCode() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.testResult = new ProcessRunner.Result(1, "Tests failed", "", false, false);
        var result = tool.doTest(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("Tests exited 1"));
    }

    @Test
    void testTimeoutReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.testResult = new ProcessRunner.Result(0, "", "", true, false);
        var result = tool.doTest(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("timed out"));
    }

    @Test
    void testMvnNotFoundReturnsSpecificError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.mvnNotFound = true;
        var result = tool.doTest(projectWithPom());
        assertTrue(result.isError());
        assertTrue(result.content().contains("Maven (mvn) not found"));
    }

    // ─── doRespawn ───

    @Test
    void respawnWithoutPomXmlReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doRespawn(tempDir, null);
        assertTrue(result.isError());
        assertTrue(result.content().contains("No pom.xml"));
    }

    @Test
    void respawnSuccessReturnsRestartQueued() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doRespawn(projectWithPom(), null);
        assertFalse(result.isError());
        assertTrue(result.content().contains("restart queued"));
        assertTrue(result.content().contains("pijota-test.jar"));
        assertEquals("pijota-test.jar", result.details().get("jar"));
    }

    @Test
    void respawnBuildFailureReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.buildResult = new ProcessRunner.Result(1, "BUILD FAILURE", "", false, false);
        var result = tool.doRespawn(projectWithPom(), null);
        assertTrue(result.isError());
        assertTrue(result.content().contains("Build exited 1"));
    }

    @Test
    void respawnBuildTimeoutReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.buildResult = new ProcessRunner.Result(0, "", "", true, false);
        var result = tool.doRespawn(projectWithPom(), null);
        assertTrue(result.isError());
        assertTrue(result.content().contains("timed out"));
    }

    @Test
    void respawnBuildSucceedsButNoJarReturnsError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.jarFound = false;
        var result = tool.doRespawn(projectWithPom(), null);
        assertTrue(result.isError());
        assertTrue(result.content().contains("no jar was found"));
    }

    @Test
    void respawnMvnNotFoundReturnsSpecificError() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.mvnNotFound = true;
        var result = tool.doRespawn(projectWithPom(), null);
        assertTrue(result.isError());
        assertTrue(result.content().contains("Maven (mvn) not found"));
    }

    @Test
    void respawnAlreadyPendingReturnsWarning() throws Exception {
        var tool = new TestTranscendenceTool();
        tool.stub.respawnResult = false;
        var result = tool.doRespawn(projectWithPom(), null);
        assertFalse(result.isError());
        assertTrue(result.content().contains("restart already pending"));
        assertEquals("respawn already pending", result.details().get("warning"));
    }

    @Test
    void respawnWithMergeBranchIncludesItInDetails() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doRespawn(projectWithPom(), "feature-branch");
        assertFalse(result.isError());
        assertEquals("feature-branch", result.details().get("mergeBranch"));
    }

    @Test
    void respawnWithBlankMergeBranchOmitsIt() throws Exception {
        var tool = new TestTranscendenceTool();
        var result = tool.doRespawn(projectWithPom(), "  ");
        assertFalse(result.isError());
        assertNull(result.details().get("mergeBranch"));
    }

    // ─── doRollback ───

    @Test
    void rollbackWithoutBackupReturnsError() {
        var tool = new TestTranscendenceTool();
        tool.stub.canRollbackResult = false;
        var result = tool.doRollback(Path.of("/tmp/project"));
        assertTrue(result.isError());
        assertTrue(result.content().contains("No backup jar found"));
    }

    @Test
    void rollbackSuccessReturnsRestoredMessage() {
        var tool = new TestTranscendenceTool();
        tool.stub.canRollbackResult = true;
        var result = tool.doRollback(Path.of("/tmp/project"));
        assertFalse(result.isError());
        assertTrue(result.content().contains("restored previous build"));
        assertTrue(result.content().contains("restart queued"));
    }

    @Test
    void rollbackFailureReturnsErrorWithRecovery() {
        var tool = new TestTranscendenceTool();
        tool.stub.canRollbackResult = true;
        tool.stub.rollbackFails = true;
        var result = tool.doRollback(Path.of("/tmp/project"));
        assertTrue(result.isError());
        assertTrue(result.content().contains("Rollback failed"));
        assertTrue(result.content().contains("rollback I/O error"));
    }

    @Test
    void rollbackNoJarFoundAndNoCurrentJarReturnsError() {
        var tool = new TestTranscendenceTool();
        tool.stub.currentJar = null;
        tool.stub.canRollbackResult = true;
        tool.stub.jarFound = false;
        var result = tool.doRollback(Path.of("/tmp/project"));
        assertTrue(result.isError());
        assertTrue(result.content().contains("Cannot determine target jar"));
    }

    @Test
    void rollbackFallsBackToCurrentJarWhenNoJarInProject() {
        var tool = new TestTranscendenceTool();
        tool.stub.canRollbackResult = true;
        tool.stub.jarFound = false;
        tool.stub.currentJar = Path.of("target", "pijota-fallback.jar");
        var result = tool.doRollback(Path.of("/tmp/project"));
        assertFalse(result.isError());
        assertTrue(result.content().contains("restored previous build"));
    }

    // ─── execute() integration with worktree ───

    @Test
    void executeBuildWithPomViaWorktree() throws Exception {
        var project = projectWithPom();
        var tool = new TestTranscendenceTool();
        var result = run(tool, Map.of("action", "build", "worktree", project.toString()), "/cwd");
        assertFalse(result.isError());
        assertTrue(result.content().contains("compiled new build"));
    }

    @Test
    void executeTestWithPomViaWorktree() throws Exception {
        var project = projectWithPom();
        var tool = new TestTranscendenceTool();
        var result = run(tool, Map.of("action", "test", "worktree", project.toString()), "/cwd");
        assertFalse(result.isError());
        assertTrue(result.content().contains("tests passed"));
    }

    @Test
    void executeRespawnWithPomViaWorktree() throws Exception {
        var project = projectWithPom();
        var tool = new TestTranscendenceTool();
        var result = run(tool, Map.of("action", "respawn", "worktree", project.toString()), "/cwd");
        assertFalse(result.isError());
        assertTrue(result.content().contains("restart queued"));
    }

    @Test
    void executeRollbackWithBackup() {
        var tool = new TestTranscendenceTool();
        tool.stub.canRollbackResult = true;
        var result = run(tool, Map.of("action", "rollback"), "/cwd");
        assertFalse(result.isError());
        assertTrue(result.content().contains("restored"));
    }
}
