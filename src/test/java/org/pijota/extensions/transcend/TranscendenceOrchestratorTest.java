package org.pijota.extensions.transcend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TranscendenceOrchestratorTest {

    @Test
    void generateBranchProducesSlugFromGoal() {
        String branch = TranscendenceOrchestrator.generateBranch("Add dark mode toggle");
        assertTrue(branch.startsWith("feat/add-dark-mode-toggle-"));
        assertTrue(branch.matches("feat/add-dark-mode-toggle-\\d{6}"));
        assertTrue(branch.endsWith(branch.substring(branch.length() - 6)));
    }

    @Test
    void generateBranchRemovesSpecialCharacters() {
        String branch = TranscendenceOrchestrator.generateBranch("Fix bug #42: login!");
        assertTrue(branch.startsWith("feat/fix-bug-42-login-"));
    }

    @Test
    void generateBranchTruncatesLongGoals() {
        String goal = "Implement a comprehensive refactoring of the authentication subsystem";
        String branch = TranscendenceOrchestrator.generateBranch(goal);
        assertEquals("feat/implement-a-comprehensive-refa", branch.substring(0, branch.length() - 7));
        assertFalse(branch.endsWith("-"));
        assertTrue(branch.matches("feat/.+-\\d{6}"));
    }

    @Test
    void generateBranchHandlesBlankGoal() {
        String branch = TranscendenceOrchestrator.generateBranch("   ");
        assertTrue(branch.startsWith("feat/update-"));
        assertEquals("feat/update", branch.substring(0, 11));
    }

    @Test
    void generateBranchCollapsesMultipleHyphens() {
        String branch = TranscendenceOrchestrator.generateBranch("Add   ---   feature");
        assertTrue(branch.startsWith("feat/add-feature-"));
        assertFalse(branch.contains("--"));
        assertFalse(branch.contains("   "));
    }

    @Test
    void generateBranchTimestampIsNumeric() {
        String branch = TranscendenceOrchestrator.generateBranch("test");
        String timestamp = branch.substring(branch.lastIndexOf('-') + 1);
        assertEquals(6, timestamp.length());
        assertTrue(timestamp.matches("\\d{6}"));
    }

    @Test
    void stripWrappingQuotesRemovesDoubleQuotes() {
        assertEquals("hello", TranscendenceOrchestrator.stripWrappingQuotes("\"hello\""));
    }

    @Test
    void stripWrappingQuotesRemovesSingleQuotes() {
        assertEquals("world", TranscendenceOrchestrator.stripWrappingQuotes("'world'"));
    }

    @Test
    void stripWrappingQuotesKeepsUnquotedStrings() {
        assertEquals("plain", TranscendenceOrchestrator.stripWrappingQuotes("plain"));
    }

    @Test
    void stripWrappingQuotesKeepsMismatchedQuotes() {
        assertEquals("\"partial", TranscendenceOrchestrator.stripWrappingQuotes("\"partial"));
        assertEquals("partial'", TranscendenceOrchestrator.stripWrappingQuotes("partial'"));
    }

    @Test
    void stripWrappingQuotesHandlesNull() {
        assertNull(TranscendenceOrchestrator.stripWrappingQuotes(null));
    }

    @Test
    void stripWrappingQuotesHandlesShortStrings() {
        assertEquals("a", TranscendenceOrchestrator.stripWrappingQuotes("a"));
        assertEquals("\"", TranscendenceOrchestrator.stripWrappingQuotes("\""));
    }

    @Test
    void stripWrappingQuotesHandlesEmptyQuoted() {
        assertEquals("", TranscendenceOrchestrator.stripWrappingQuotes("\"\""));
        assertEquals("", TranscendenceOrchestrator.stripWrappingQuotes("''"));
    }

    @Test
    void parseTranscendArgsGoalOnly() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("add dark mode");
        assertEquals("add dark mode", args.goal());
        assertFalse(args.testMode());
        assertFalse(args.rollback());
        assertNull(args.worktreePath());
        assertNull(args.mergeBranch());
    }

    @Test
    void parseTranscendArgsTestFlag() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("--test");
        assertTrue(args.testMode());
        assertNull(args.goal());
    }

    @Test
    void parseTranscendArgsRollbackFlag() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("--rollback");
        assertTrue(args.rollback());
    }

    @Test
    void parseTranscendArgsWorktreeFlag() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("--worktree /path/to/worktree");
        assertEquals("/path/to/worktree", args.worktreePath());
    }

    @Test
    void parseTranscendArgsMergeFlag() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("--merge feature-branch");
        assertEquals("feature-branch", args.mergeBranch());
    }

    @Test
    void parseTranscendArgsCombinedFlags() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("--test --worktree /tmp/wt fix bug");
        assertTrue(args.testMode());
        assertEquals("/tmp/wt", args.worktreePath());
        assertEquals("fix bug", args.goal());
    }

    @Test
    void parseTranscendArgsStripsQuotes() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("\"quoted goal\"");
        assertEquals("quoted goal", args.goal());
    }

    @Test
    void parseTranscendArgsEmpty() {
        var args = TranscendenceOrchestrator.parseTranscendArgs("");
        assertNull(args.goal());
        assertFalse(args.testMode());
        assertFalse(args.rollback());
    }

    @Test
    void handleDoesNotThrowWhenUiIsNull(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var runtime = new org.pijota.extensions.testkit.FakeExtensionRuntime();
        runtime.setCwd(dir);
        var api = new org.pijota.extensions.testkit.FakeExtensionAPI(runtime);
        var orchestrator = new TranscendenceOrchestrator(api);
        assertDoesNotThrow(() -> orchestrator.handle(""));
    }

    /**
     * /transcend runs the same steps as the model's tool, and a step that fails shows the same report: the steps so
     * far, why, and that the running build is untouched.
     */
    @Test
    void aFailedBuildShowsTheStepsWhyAndThatTheRunningBuildStays(
                                    @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.createDirectory(dir.resolve(".git")); // a repository, but no pom.xml to build
        var runtime = new org.pijota.extensions.testkit.FakeExtensionRuntime();
        runtime.setCwd(dir);
        var shown = new java.util.ArrayList<String>();
        runtime.setUi(new org.pijota.extensions.testkit.FakeUiContext() {
            @Override
            public void appendOutput(java.util.List<String> lines) {
                shown.addAll(lines);
            }

            @Override
            public org.pijota.theme.AnsiTheme theme() {
                return org.pijota.theme.AnsiTheme.plain();
            }
        });
        var build = new org.pijota.util.SelfBuild() {
            @Override
            public java.nio.file.Path currentJar() {
                return null;
            }

            @Override
            public void backupJar(java.nio.file.Path jar) {}
        };

        new TranscendenceOrchestrator(new org.pijota.extensions.testkit.FakeExtensionAPI(runtime), build).handle("");

        String out = org.pijota.testkit.AnsiStripper.strip(String.join("\n", shown));
        assertTrue(out.contains("✓ preserved current build"), out);
        assertTrue(out.contains("✕ compile new build"), out);
        assertTrue(out.contains("Still running previous build.") && out.contains("No pom.xml found at"), out);
    }
}
