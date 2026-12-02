package org.pijota.util;

import org.pijota.cli.ArgParser;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SelfRespawnTest {

    /** Deleted after every test; the session files and the fake jar used to outlive the run. */
    @TempDir
    Path tempDir;

    private final Path recoveryFile = Path.of("target", ".transcend-session");
    private final Path restartFile = Path.of("target", ".transcend-restart");
    private final Path backupJar = Path.of("target", "pijota-backup.jar");
    private String originalClasspath;

    @BeforeEach
    void setUp() throws IOException, ReflectiveOperationException {
        originalClasspath = System.getProperty("java.class.path");
        Files.deleteIfExists(recoveryFile);
        Files.deleteIfExists(restartFile);
        Files.deleteIfExists(backupJar);
        resetRespawnState();
    }

    @SuppressWarnings("unchecked")
    private void resetRespawnState() throws ReflectiveOperationException {
        AtomicBoolean pending = (AtomicBoolean) getStaticField("pending");
        pending.set(false);
        AtomicBoolean respawnInProgress = (AtomicBoolean) getStaticField("respawnInProgress");
        respawnInProgress.set(false);
        ((AtomicReference<Path>) getStaticField("pendingJar")).set(null);
        ((AtomicReference<String>) getStaticField("pendingMergeBranch")).set(null);
        ((AtomicReference<Path>) getStaticField("pendingMergeWorktree")).set(null);
    }

    private Object getStaticField(String name) throws ReflectiveOperationException {
        Field field = SelfRespawn.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(recoveryFile);
        Files.deleteIfExists(restartFile);
        Files.deleteIfExists(bootingFile);
        if (originalClasspath != null) {
            System.setProperty("java.class.path", originalClasspath);
        }
    }

    private final Path bootingFile = Path.of("target", ".transcend-booting");

    @Test
    void bootHealthHandshakeRoundTrips() throws IOException {
        Files.deleteIfExists(bootingFile);
        assertFalse(SelfRespawn.isBooting());
        SelfRespawn.markBooting();
        assertTrue(SelfRespawn.isBooting(), "supervisor armed the boot check");
        SelfRespawn.markStartupHealthy();
        assertFalse(SelfRespawn.isBooting(), "worker signalled a healthy startup");
    }

    @Test
    void stripTranscendFlagsDropsMergeAndWorktreeWithValues() {
        var stripped = SelfRespawn.stripTranscendFlags(List.of("java", "-jar", "x.jar", "--worker", "--session-path",
                                        "/s", "--transcend-merge-branch=feat/x", "--transcend-worktree=/wt"));
        assertEquals(List.of("java", "-jar", "x.jar", "--worker", "--session-path", "/s"), stripped);
    }

    @Test
    void autoRollbackRestoresBackupOverFailedJarAndPreservesSession() throws IOException {
        Path good = createTempJar("good-build");
        assertTrue(SelfRespawn.backupJar(good)); // backup = the previous known-good build
        Path failedJar = Path.of("target", "pijota-failed.jar");
        Files.writeString(failedJar, "broken-build");
        try {
            var cmd = SelfRespawn.autoRollbackCommand(List.of("java", "-jar", failedJar.toString(), "--worker",
                                            "--session-path", "/s", "--transcend-merge-branch=feat/x",
                                            "--transcend-worktree=/wt"));
            assertTrue(cmd.isPresent());
            // the failed jar was overwritten with the good backup, and the session arg survived
            assertTrue(Files.readString(failedJar).contains("good-build"));
            assertEquals(List.of("java", "-jar", failedJar.toString(), "--worker", "--session-path", "/s"), cmd.get());
        } finally {
            Files.deleteIfExists(failedJar);
        }
    }

    @Test
    void autoRollbackEmptyWithoutBackup() {
        // no backup jar present (setUp deleted it) → cannot roll back
        assertTrue(SelfRespawn.autoRollbackCommand(List.of("java", "-jar", "x.jar")).isEmpty());
    }

    @Test
    void backupJarCreatesBackup() throws IOException {
        Path jar = createTempJar("test");
        assertTrue(SelfRespawn.backupJar(jar));
        assertTrue(SelfRespawn.canRollback());
        assertTrue(SelfRespawn.backupStatus().endsWith("KB") || SelfRespawn.backupStatus().matches("\\d+"));
    }

    @Test
    void rollbackRestoresBackup() throws IOException {
        Path jar = createTempJar("v1");
        assertTrue(SelfRespawn.backupJar(jar));
        Files.writeString(jar, "v2");
        assertEquals("v2", Files.readString(jar));
        SelfRespawn.rollback(jar);
        assertTrue(Files.readString(jar).contains("v1"));
    }

    @Test
    void rollbackRejectsMissingBackup() {
        Path target = Path.of("target", "pijota-test.jar");
        var ex = assertThrows(IOException.class, () -> SelfRespawn.rollback(target));
        assertTrue(ex.getMessage().contains("No backup"));
    }

    @Test
    void backupJarRejectsMissingFile() throws IOException {
        assertFalse(SelfRespawn.backupJar(Path.of("/does/not/exist.jar")));
    }

    @Test
    void backupStatusReportsEmptyBackup() throws IOException {
        Files.createDirectories(backupJar.getParent());
        Files.writeString(backupJar, "");
        assertEquals("empty", SelfRespawn.backupStatus());
    }

    @Test
    void findJarInReturnsLatestJar() throws IOException {
        Path dir = Files.createTempDirectory("sr-test");
        Path targetDir = dir.resolve("target");
        Files.createDirectories(targetDir);
        Path jar1 = targetDir.resolve("pijota-1.jar");
        Path jar2 = targetDir.resolve("pijota-2.jar");
        Files.writeString(jar1, "v1");
        Files.writeString(jar2, "v2");
        Files.setLastModifiedTime(jar1, FileTime.fromMillis(1000));
        Files.setLastModifiedTime(jar2, FileTime.fromMillis(2000));

        assertEquals(jar2, SelfRespawn.findJarIn(dir));

        Files.walk(dir).sorted((a, b) -> -a.compareTo(b)).forEach(p -> {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {}
        });
    }

    @Test
    void findJarInReturnsNullForMissingTarget() throws IOException {
        Path dir = Files.createTempDirectory("sr-test");
        assertNull(SelfRespawn.findJarIn(dir));
        Files.deleteIfExists(dir);
    }

    @Test
    void findJarInReturnsNullForNullProjectDir() {
        assertNull(SelfRespawn.findJarIn(null));
    }

    @Test
    void findCurrentJarFromClasspath() throws IOException {
        Path dir = Files.createTempDirectory("sr-cp");
        Path targetDir = dir.resolve("target");
        Files.createDirectories(targetDir);
        Path jar = targetDir.resolve("pijota-current.jar");
        Files.writeString(jar, "payload");
        System.setProperty("java.class.path", jar.toString());
        assertEquals(jar, SelfRespawn.findCurrentJar());
        Files.walk(dir).sorted((a, b) -> -a.compareTo(b)).forEach(p -> {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {}
        });
    }

    @Test
    void readRecoverySessionRoundTrip() throws IOException {
        Path session = Files.createFile(tempDir.resolve("session.json"));
        Files.createDirectories(recoveryFile.getParent());
        Files.writeString(recoveryFile, session.toString());
        assertTrue(SelfRespawn.canRecover());
        assertEquals(session, SelfRespawn.readRecoverySession());
        SelfRespawn.clearRecoveryFile();
        assertFalse(Files.exists(recoveryFile));
        assertNull(SelfRespawn.readRecoverySession());
    }

    @Test
    void readRecoverySessionIgnoresMissingFile() {
        assertNull(SelfRespawn.readRecoverySession());
    }

    @Test
    void readRecoverySessionReturnsNullForMissingSessionPath() throws IOException {
        Files.createDirectories(recoveryFile.getParent());
        Files.writeString(recoveryFile, "/does/not/exist.json");
        assertNull(SelfRespawn.readRecoverySession());
    }

    @Test
    void canRecoverRejectsEmptyFile() throws IOException {
        Files.createDirectories(recoveryFile.getParent());
        Files.writeString(recoveryFile, "");
        assertFalse(SelfRespawn.canRecover());
    }

    @Test
    void readRestartRequestRoundTrip() throws IOException {
        Properties props = new Properties();
        List<String> command = List.of("java", "-jar", "target/pijota.jar", "--worker");
        props.setProperty("argc", Integer.toString(command.size()));
        for (int i = 0; i < command.size(); i++) {
            props.setProperty("arg." + i, command.get(i));
        }
        Files.createDirectories(restartFile.getParent());
        try (var out = Files.newOutputStream(restartFile)) {
            props.store(out, "test");
        }

        Optional<List<String>> read = SelfRespawn.readRestartRequest();
        assertTrue(read.isPresent());
        assertEquals(command, read.get());

        SelfRespawn.clearRestartRequest();
        assertFalse(Files.exists(restartFile));
        assertTrue(SelfRespawn.readRestartRequest().isEmpty());
    }

    @Test
    void readRestartRequestReturnsEmptyForInvalidFile() throws IOException {
        Files.createDirectories(restartFile.getParent());
        Files.writeString(restartFile, "not a properties file");
        assertTrue(SelfRespawn.readRestartRequest().isEmpty());
    }

    @Test
    void readRestartRequestReturnsEmptyForZeroArgs() throws IOException {
        Properties props = new Properties();
        props.setProperty("argc", "0");
        Files.createDirectories(restartFile.getParent());
        try (var out = Files.newOutputStream(restartFile)) {
            props.store(out, "test");
        }
        assertTrue(SelfRespawn.readRestartRequest().isEmpty());
    }

    @Test
    void requestRespawnRejectsNullJar() {
        assertFalse(SelfRespawn.requestRespawn(null));
    }

    @Test
    void requestRespawnRejectsMissingJar() {
        assertFalse(SelfRespawn.requestRespawn(Path.of("/does/not/exist.jar")));
    }

    @Test
    void requestRespawnAcceptsValidJar() throws IOException {
        Path jar = createTempJar("payload");
        Path session = Files.createFile(tempDir.resolve("session.json"));
        SelfRespawn.setSessionFile(session);
        assertTrue(SelfRespawn.requestRespawn(jar));
        assertTrue(SelfRespawn.isPending());
        assertTrue(Files.exists(recoveryFile));
        assertEquals(session.toString(), Files.readString(recoveryFile).strip());
    }

    @Test
    void requestRespawnSkipsDuplicate() throws IOException {
        Path jar = createTempJar("payload");
        SelfRespawn.setSessionFile(Files.createFile(tempDir.resolve("session.json")));
        assertTrue(SelfRespawn.requestRespawn(jar));
        assertFalse(SelfRespawn.requestRespawn(jar));
    }

    @Test
    void respawnWithMissingJarRecordsError() {
        SelfRespawn.respawn(Path.of("/does/not/exist.jar"), null, false);
        assertNotNull(SelfRespawn.lastRespawnError());
        assertTrue(SelfRespawn.lastRespawnError().contains("jar not found"));
    }

    @Test
    void maybeRespawnDoesNothingWhenNotPending() {
        SelfRespawn.maybeRespawn();
        assertNull(SelfRespawn.lastRespawnError());
    }

    @Test
    void isPendingAndRespawnInProgressDefaults() {
        assertFalse(SelfRespawn.isPending());
        assertFalse(SelfRespawn.isRespawnInProgress());
    }

    @Test
    void preservedArgsFiltersSkippedFlags() {
        SelfRespawn.storeArgs(new String[] {"--model", "gpt-4", "--session", "s.json", "--continue", "--verbose"});
        List<String> preserved = SelfRespawn.preservedArgs();
        assertTrue(preserved.contains("--model"));
        assertTrue(preserved.contains("gpt-4"));
        assertTrue(preserved.contains("--verbose"));
        assertFalse(preserved.contains("--session"));
        assertFalse(preserved.contains("s.json"));
        assertFalse(preserved.contains("--continue"));
    }

    /**
     * A word after a switch was the prompt, not the switch's value, so it is not carried into the respawn, where it
     * would be run as a prompt. The parser decides, so the two never disagree.
     */
    @Test
    void preservedArgsLeavesTheWordAfterASwitchBehind() {
        SelfRespawn.storeArgs(new String[] {"--todo", "fix", "the", "bug", "--model", "gpt-4", "--browse=firefox"});
        assertEquals(List.of("--todo", "--model", "gpt-4", "--browse=firefox"), SelfRespawn.preservedArgs());
    }

    @Test
    void preservedArgsHandlesFlagsWithoutValues() {
        SelfRespawn.storeArgs(new String[] {"--verbose"});
        assertEquals(List.of("--verbose"), SelfRespawn.preservedArgs());
    }

    @Test
    void preservedArgsSkipsValueOfSkippedFlag() {
        SelfRespawn.storeArgs(new String[] {"--model", "gpt-4", "--session", "s.json", "--continue"});
        List<String> preserved = SelfRespawn.preservedArgs();
        assertTrue(preserved.contains("--model"));
        assertTrue(preserved.contains("gpt-4"));
        assertFalse(preserved.contains("s.json"));
        assertFalse(preserved.contains("--session"));
    }

    @Test
    void resolveJavaReturnsNonBlank() {
        String java = SelfRespawn.resolveJava();
        assertNotNull(java);
        assertFalse(java.isBlank());
    }

    @Test
    void buildCommandViaReflection() throws Exception {
        Path jar = createTempJar("x");
        Path session = Files.createFile(tempDir.resolve("session.json"));
        Method method = SelfRespawn.class.getDeclaredMethod("buildCommand", Path.class, Path.class, boolean.class,
                                        String.class, Path.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> cmd = (List<String>) method.invoke(null, jar, session, true, "feature/x", session.getParent());
        assertTrue(cmd.contains(SelfRespawn.resolveJava()));
        assertTrue(cmd.contains("-jar"));
        assertTrue(cmd.contains(jar.toAbsolutePath().toString()));
        assertTrue(cmd.contains("--worker"));
        assertTrue(cmd.contains("--session-path"));
        assertTrue(cmd.contains(session.toAbsolutePath().toString()));
        assertTrue(cmd.contains("--transcend-merge-branch=feature/x"));

        // What the respawned pijota parses: the branch is the flag's value, not a prompt.
        var parsed = ArgParser.parse(cmd.subList(cmd.indexOf("--worker"), cmd.size()).toArray(String[]::new));
        assertEquals("feature/x", parsed.extensionFlags().get("transcend-merge-branch"));
        assertEquals(List.of(), parsed.promptArgs());
    }

    @Test
    void buildCommandResumeWithoutSessionAddsContinue() throws Exception {
        Path jar = createTempJar("x");
        Method method = SelfRespawn.class.getDeclaredMethod("buildCommand", Path.class, Path.class, boolean.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> cmd = (List<String>) method.invoke(null, jar, null, true);
        assertTrue(cmd.contains("--continue"));
    }

    private Path createTempJar(String content) throws IOException {
        Path jar = Files.createFile(tempDir.resolve("pijota-test.jar"));
        Files.writeString(jar, content);
        return jar;
    }

    @Test
    void findGitRootFindsParentGitDir() throws IOException {
        Path tmp = Files.createTempDirectory("pijota-gitroot");
        try {
            Path gitDir = tmp.resolve(".git");
            Files.createDirectory(gitDir);
            Path subDir = Files.createDirectories(tmp.resolve("src/main/java"));

            String root = SelfRespawn.findGitRoot(subDir.toString());
            assertEquals(tmp.toAbsolutePath().normalize().toString(), root);
        } finally {
            deleteRecursive(tmp);
        }
    }

    @Test
    void findGitRootReturnsStartDirWhenNoGitFound() throws IOException {
        Path tmp = Files.createTempDirectory("pijota-nogit");
        try {
            String result = SelfRespawn.findGitRoot(tmp.toString());
            assertEquals(tmp.toAbsolutePath().normalize().toString(), result);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    void findGitRootReturnsDotGitDir() throws IOException {
        Path tmp = Files.createTempDirectory("pijota-repo");
        try {
            Files.createDirectory(tmp.resolve(".git"));
            String root = SelfRespawn.findGitRoot(tmp.toString());
            assertEquals(tmp.toAbsolutePath().normalize().toString(), root);
        } finally {
            Files.deleteIfExists(tmp.resolve(".git"));
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Child commands are rebuilt from scratch, and every {@code -D} used to be dropped on the way. The launcher
     * honoured {@code -Dpijota.home}, the worker that did the actual work read {@code ~/.pijota}, and a trust decision
     * made in a redirected home landed in the real one. Surefire runs with system properties set, so this asserts
     * against the JVM actually running the test rather than a fixture.
     */
    @Test
    void jvmOptionsCarriesSystemPropertiesAndNothingElse() {
        var options = SelfRespawn.jvmOptions();

        // The marker comes from surefire's argLine, so this asserts against a -D the JVM really was started with.
        // Without one the list is empty and every assertion below holds no matter what the code does.
        assertTrue(options.contains("-Dpijota.test.propagationMarker=observed"),
                                        "the test JVM's own -D must be captured: " + options);
        assertTrue(options.stream().allMatch(o -> o.startsWith("-D")),
                                        "heap sizing and JVMCI flags belong to the launcher's JVM: " + options);

        String key = "pijota.test.respawn.propagation";
        System.setProperty(key, "x");
        try {
            assertTrue(SelfRespawn.jvmOptions().stream().noneMatch(o -> o.contains(key)),
                                            "only what was passed on the command line, not everything set since");
        } finally {
            System.clearProperty(key);
        }
    }

    private static void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path))
            return;
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        }
    }
}
