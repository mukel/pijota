package org.pijota.tui;

import org.pijota.extensions.ExtensionResult;
import org.pijota.testkit.Await;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class ShellCommandRunnerTest {

    @Test
    void runWithBlankCommandDoesNothing() {
        var host = new FakeHost();
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("", true);

        assertTrue(host.echoedCommands.isEmpty());
        assertEquals(0, host.busyCount);
    }

    @Test
    void runWithWhitespaceCommandDoesNothing() {
        var host = new FakeHost();
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("   ", true);

        assertTrue(host.echoedCommands.isEmpty());
    }

    @Test
    void runFiresUserBashWithCorrectNoContextFlag() {
        var host = new FakeHost();
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("true", false);
        Await.until(() -> host.finished);
        assertEquals("true", host.firedCommand);
        assertTrue(host.firedNoContext);

        host.finished = false;
        host.firedCommand = null;
        runner.run("true", true);
        Await.until(() -> host.finished);
        assertEquals("true", host.firedCommand);
        assertFalse(host.firedNoContext);
    }

    /**
     * The command is not echoed as its own line any more: it used to be stated once as "▸ !git push" and then again one
     * row below as the result header. The block header states it, and while it runs the live tail above the prompt
     * names it -- feedback that keeps counting rather than a line that just sits there.
     */
    @Test
    void aRunningCommandIsNamedInTheLiveTailAndNotEchoedTwice() {
        var host = new FakeHost();
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("echo hi", true);

        Await.until(() -> host.finished);
        assertTrue(host.echoedCommands.isEmpty(), "no separate echo line: " + host.echoedCommands);
        assertEquals("echo hi", host.sawRunningCommand, "the tail is told what is running before the process starts");
        assertNull(host.runningCommand, "and told when it is over, so the tail does not outlive the command");
        assertTrue(String.join("\n", host.allLines).contains("! echo hi"), host.allLines.toString());
    }

    @Test
    void runEntersBusyState() {
        var host = new FakeHost();
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("true", true);
        Await.until(() -> host.finished);

        assertEquals(1, host.busyCount);
    }

    @Test
    void blockedUserBashDoesNotRunProcessOrEnterBusy() {
        var host = new FakeHost();
        host.decision = () -> ExtensionResult.UserBashResult.block("Blocked by user");
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("echo should-not-run", true);
        Await.until(() -> !host.errors.isEmpty());

        assertEquals(List.of("Blocked by user"), host.errors);
        assertEquals(0, host.busyCount);
        assertTrue(host.allLines.isEmpty(), "no shell block should be appended: " + host.allLines);
    }

    @Test
    void replacedUserBashRunsReplacementCommand() {
        var host = new FakeHost();
        host.decision = () -> ExtensionResult.UserBashResult.replace("echo safe");
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("echo dangerous", true);
        Await.until(() -> host.finished);

        assertTrue(String.join("\n", host.allLines).contains("! echo safe"), host.allLines.toString());
        assertFalse(String.join("\n", host.allLines).contains("dangerous"), host.allLines.toString());
    }

    @Test
    void blockingUserBashHookDoesNotBlockCallerThread() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var host = new FakeHost();
        host.decision = () -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ExtensionResult.UserBashResult.block("declined");
        };
        var runner = new ShellCommandRunner(host, "/bin/sh");

        runner.run("echo hi", true);
        assertTrue(entered.await(2, TimeUnit.SECONDS), "run() must return immediately while hook waits");
        release.countDown();
        Await.until(() -> !host.errors.isEmpty());
        assertEquals(0, host.busyCount);
    }

    private static class FakeHost implements ShellCommandRunner.Host {
        final List<String> echoedCommands = new ArrayList<>();
        final List<String> allLines = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
        volatile int busyCount;
        volatile String runningCommand;
        volatile String sawRunningCommand;
        volatile String firedCommand;
        volatile boolean firedNoContext;
        volatile boolean finished;
        Supplier<ExtensionResult.UserBashResult> decision = ExtensionResult.UserBashResult::allow;

        @Override
        public List<String> promptEcho(String text) {
            echoedCommands.add(text);
            return List.of(text);
        }

        @Override
        public void appendPlain(List<String> lines) {
            allLines.addAll(lines);
        }

        @Override
        public void appendError(String message) {
            errors.add(message);
        }

        @Override
        public String styled(String slot, String text) {
            return text;
        }

        @Override
        public List<String> shellBlock(String marker, String command, String stdout, int exitCode, long elapsedMs) {
            // The real host renders through ToolResultLines.shellBlock; ShellCommandRunnerTest covers the runner,
            // ToolResultLinesTest covers the grammar.
            return List.of(marker + " " + command);
        }

        @Override
        public long beginBusy(String phase) {
            busyCount++;
            return 0;
        }

        @Override
        public void setRunningShellCommand(String command) {
            runningCommand = command;
            if (command != null)
                sawRunningCommand = command;
            else
                finished = true;
        }

        @Override
        public void endBusy(long generation) {}

        @Override
        public void redrawPrompt() {}

        @Override
        public ExtensionResult.UserBashResult fireUserBash(String command, boolean noContext) {
            firedCommand = command;
            firedNoContext = noContext;
            return decision.get();
        }
    }
}
