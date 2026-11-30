package org.pijota.tools;

import org.pijota.util.Executables;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.pijota.testkit.ToolRunner.run;

class GrepToolTest {
    @TempDir
    Path tempDir;

    private static boolean ripgrepAvailable() {
        return Executables.isAvailable("rg");
    }

    @Test
    void realRipgrepSearchFindsMatchingLines() throws Exception {
        assumeTrue(ripgrepAvailable(), "ripgrep not installed");
        Files.writeString(tempDir.resolve("a.txt"), "hello world\nfoo bar\n");
        Files.writeString(tempDir.resolve("b.txt"), "nothing relevant here\n");

        var result = run(new GrepTool(), Map.of("pattern", "hello", "path", tempDir.toString()), tempDir.toString());

        assertFalse(result.isError(), result.content());
        assertTrue(result.content().contains("hello world"), result.content());
        assertFalse(result.content().contains("nothing relevant"), result.content());
    }

    @Test
    void parseMatchParsesRipgrepJsonOutput() {
        var json = "{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"src/Main.java\"},"
                                        + "\"line_number\":42,\"lines\":{\"text\":\"hello world\\n\"}}}";

        var match = GrepTool.parseMatch(json);

        assertNotNull(match);
        assertEquals(42, match.line());
        assertEquals("hello world", match.text());
        assertEquals(Path.of("src/Main.java"), match.path());
    }

    @Test
    void parseMatchReturnsNullForNonMatchTypes() {
        assertNull(GrepTool.parseMatch("{\"type\":\"begin\"}"));
        assertNull(GrepTool.parseMatch("not json"));
        assertNull(GrepTool.parseMatch(""));
    }

    @Test
    void parseMatchReturnsNullWhenPathMissing() {
        var json = "{\"type\":\"match\",\"data\":{\"line_number\":5,\"lines\":{\"text\":\"x\\n\"}}}";
        assertNull(GrepTool.parseMatch(json));
    }

    @Test
    void parseMatchReturnsNullWhenLineInvalid() {
        var json = "{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"a.txt\"},\"line_number\":-1,"
                                        + "\"lines\":{\"text\":\"x\\n\"}}}";
        assertNull(GrepTool.parseMatch(json));
    }

    @Test
    void truncateLineLeavesShortLinesIntact() {
        var t = GrepTool.truncateLine("short");
        assertFalse(t.truncated());
        assertEquals("short", t.text());
    }

    @Test
    void truncateLineTruncatesLongLine() {
        var longLine = "a".repeat(600);
        var t = GrepTool.truncateLine(longLine);
        assertTrue(t.truncated());
        assertTrue(t.text().endsWith("…"));
        assertEquals(500, t.text().length());
    }

    @Test
    void renderResultReturnsContentOnError() {
        var tool = new GrepTool();
        var result = Tool.ToolResult.error("boom");
        var view = tool.renderResult(new Tool.Args(Map.of()), result, "/tmp");
        assertEquals("boom", view.summary());
    }

    @Test
    void renderResultShowsMatchCount() {
        var tool = new GrepTool();
        var result = Tool.ToolResult.success("x", Map.of("matchCount", 7));
        var view = tool.renderResult(new Tool.Args(Map.of()), result, "/tmp");
        assertEquals("7 matches", view.summary());
    }

    @Test
    void renderResultFallsBackToContent() {
        var tool = new GrepTool();
        var result = Tool.ToolResult.success("output", Map.of());
        var view = tool.renderResult(new Tool.Args(Map.of()), result, "/tmp");
        assertEquals("output", view.summary());
    }

    @Test
    void reportsNoPatternAsError() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "", 0, false));

        var result = run(tool, Map.of("path", tempDir.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("No pattern"));
    }

    @Test
    void missingRipgrepReturnsAnActionableInstallMessage() {
        // backend throws the JVM "binary not on PATH" IOException, as the real ripgrep spawn would
        var tool = new GrepTool(q -> {
            throw new IOException("Cannot run program \"rg\": error=2, No such file or directory");
        });

        var result = run(tool, Map.of("pattern", "x"), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("ripgrep") && result.content().toLowerCase().contains("not found"),
                                        result.content());
        // the confusing raw JVM string is not leaked to the user
        assertFalse(result.content().contains("error=2"), result.content());
    }

    @Test
    void reportsBlankPatternAsError() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "", 0, false));

        var result = run(tool, Map.of("pattern", "   ", "path", tempDir.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("No pattern"));
    }

    @Test
    void reportsPathNotFound() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "", 0, false));
        var missing = tempDir.resolve("does-not-exist");

        var result = run(tool, Map.of("pattern", "x", "path", missing.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("Path not found"));
    }

    @Test
    void reportsRipgrepErrorExitCodeWithStderr() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "bad arg", 2, false));

        var result = run(tool, Map.of("pattern", "x", "path", tempDir.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("bad arg"));
    }

    @Test
    void reportsRipgrepErrorExitCodeWithBlankStderr() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "", 2, false));

        var result = run(tool, Map.of("pattern", "x", "path", tempDir.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("ripgrep exited with code 2"));
    }

    @Test
    void reportsTimedOut() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "", 0, true));

        var result = run(tool, Map.of("pattern", "x", "path", tempDir.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("timed out"));
    }

    @Test
    void reportsEmptyMatchesAsSuccess() throws Exception {
        var tool = new GrepTool(q -> new GrepTool.SearchResult("", "", 0, false));

        var result = run(tool, Map.of("pattern", "needle", "path", tempDir.toString()), tempDir.toString());

        assertFalse(result.isError());
        assertEquals("No matches found", result.content());
    }

    @Test
    void formatsSingleMatch() throws Exception {
        var file = Files.writeString(tempDir.resolve("src.txt"), "needle here");
        var json = String.format("{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"%s\"},"
                                        + "\"line_number\":1,\"lines\":{\"text\":\"needle here\\n\"}}}",
                                        file.toString().replace("\\", "\\\\"));
        var tool = new GrepTool(q -> new GrepTool.SearchResult(json, "", 0, false));

        var result = run(tool, Map.of("pattern", "needle", "path", tempDir.toString()), tempDir.toString());

        assertFalse(result.isError());
        assertTrue(result.content().contains("needle here"));
        assertEquals(1, result.details().get("matchCount"));
    }

    @Test
    void respectsLimit() throws Exception {
        var file = Files.writeString(tempDir.resolve("data.txt"), "one\ntwo\nthree\n");
        var stdout = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            var text = i == 0 ? "one" : i == 1 ? "two" : "three";
            stdout.append(String.format("{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"%s\"},"
                                            + "\"line_number\":%d,\"lines\":{\"text\":\"%s\\n\"}}}%n",
                                            file.toString().replace("\\", "\\\\"), i + 1, text));
        }
        var tool = new GrepTool(q -> new GrepTool.SearchResult(stdout.toString(), "", 0, false));

        var result = run(tool, Map.of("pattern", ".", "path", tempDir.toString(), "limit", 2), tempDir.toString());

        assertFalse(result.isError());
        assertEquals(2, result.details().get("matchCount"));
        assertTrue(result.content().contains("limit reached"));
    }

    @Test
    void respectsContext() throws Exception {
        var file = Files.writeString(tempDir.resolve("ctx.txt"), "before\nneedle\nafter\n");
        String path = file.toString().replace("\\", "\\\\");
        var json = String.join("\n", event("context", path, 1, "before"), event("match", path, 2, "needle"),
                                        event("context", path, 3, "after"));
        var tool = new GrepTool(q -> new GrepTool.SearchResult(json, "", 0, false));

        var result = run(tool, Map.of("pattern", "needle", "path", tempDir.toString(), "context", 1),
                                        tempDir.toString());

        assertFalse(result.isError());
        assertTrue(result.content().contains("before"));
        assertTrue(result.content().contains("needle"));
        assertTrue(result.content().contains("after"));
    }

    @Test
    void truncatesLongMatchLines() throws Exception {
        var longLine = "a".repeat(600);
        var file = Files.writeString(tempDir.resolve("long.txt"), longLine);
        var json = String.format("{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"%s\"},"
                                        + "\"line_number\":1,\"lines\":{\"text\":\"%s\\n\"}}}",
                                        file.toString().replace("\\", "\\\\"), longLine);
        var tool = new GrepTool(q -> new GrepTool.SearchResult(json, "", 0, false));

        var result = run(tool, Map.of("pattern", "a", "path", tempDir.toString()), tempDir.toString());

        assertFalse(result.isError());
        assertTrue(result.content().contains("truncated to 500 chars"));
        assertTrue((Boolean) result.details().get("linesTruncated"));
    }

    @Test
    void truncatesOutputWhenExceedsMaxChars() throws Exception {
        var longLine = "b".repeat(600);
        var file = Files.writeString(tempDir.resolve("huge.txt"), longLine + "\n");
        var stdout = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            stdout.append(String.format("{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"%s\"},"
                                            + "\"line_number\":%d,\"lines\":{\"text\":\"%s\\n\"}}}%n",
                                            file.toString().replace("\\", "\\\\"), i + 1, longLine));
        }
        var tool = new GrepTool(q -> new GrepTool.SearchResult(stdout.toString(), "", 0, false));

        var result = run(tool, Map.of("pattern", "b", "path", tempDir.toString(), "limit", 200), tempDir.toString());

        assertFalse(result.isError());
        assertTrue(result.content().contains("Output truncated"));
        assertTrue((Boolean) result.details().get("truncated"));
    }

    private static String event(String type, String path, int line, String text) {
        return String.format("{\"type\":\"%s\",\"data\":{\"path\":{\"text\":\"%s\"},\"line_number\":%d,"
                                        + "\"lines\":{\"text\":\"%s\\n\"}}}", type, path, line, text);
    }

    /** A glob naming directories is read from the search path, not from wherever pijota was started. */
    @Test
    void aGlobWithDirectoriesIsAnchoredToTheSearchPath() throws Exception {
        assumeTrue(ripgrepAvailable(), "ripgrep not installed");
        Files.createDirectories(tempDir.resolve("repo/migrations"));
        Files.writeString(tempDir.resolve("repo/migrations/001.js"), "createTable('users')\n");
        Files.writeString(tempDir.resolve("repo/app.js"), "createTable('nope')\n");

        var result = run(new GrepTool(), Map.of("pattern", "createTable", "glob", "migrations/*.js", "path",
                                        tempDir.resolve("repo").toString()), tempDir.toString());

        assertEquals("migrations/001.js:1: createTable('users')", result.content());
    }

    @Test
    void theRepositorysOwnGitDirectoryIsNotSearched() throws Exception {
        assumeTrue(ripgrepAvailable(), "ripgrep not installed");
        Files.createDirectories(tempDir.resolve(".git"));
        Files.writeString(tempDir.resolve(".git/config"), "[branch \"needle\"]\n");
        Files.writeString(tempDir.resolve(".env"), "NEEDLE=needle\n");

        var result = run(new GrepTool(), Map.of("pattern", "needle", "path", tempDir.toString()), tempDir.toString());

        assertTrue(result.content().contains(".env"), "dotfiles are still searched: " + result.content());
        assertFalse(result.content().contains(".git/"), result.content());
    }

    /** Context comes from rg itself: no re-reading the file, so a file that is not UTF-8 no longer fails the search. */
    @Test
    void contextWorksOnAFileThatIsNotUtf8() throws Exception {
        assumeTrue(ripgrepAvailable(), "ripgrep not installed");
        Files.write(tempDir.resolve("latin1.txt"),
                                        "caf\u00e9 before\nneedle\nafter\n".getBytes(StandardCharsets.ISO_8859_1));

        var result = run(new GrepTool(), Map.of("pattern", "needle", "path", tempDir.toString(), "context", 1),
                                        tempDir.toString());

        assertFalse(result.isError(), result.content());
        assertTrue(result.content().contains("latin1.txt-1- caf"), result.content());
        assertTrue(result.content().contains("latin1.txt:2: needle"), result.content());
        assertTrue(result.content().contains("latin1.txt-3- after"), result.content());
    }

    /** A hit deep in a minified file is shown with what surrounds it, not cut off before it begins. */
    @Test
    void aLongLineIsCutAroundTheMatch() {
        String line = "x".repeat(5000) + "NEEDLE" + "y".repeat(5000);
        var json = String.format("{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"min.js\"},\"line_number\":1,"
                                        + "\"lines\":{\"text\":\"%s\"},\"submatches\":[{\"start\":5000,\"end\":5006}]}}",
                                        line);

        var match = GrepTool.parseMatch(json);

        assertTrue(match.text().contains("NEEDLE"), match.text().length() + " chars, no needle");
        assertTrue(match.text().length() <= 500);
        assertTrue(match.text().startsWith("…") && match.text().endsWith("…"));
    }

    /** Past the limit rg is stopped; the matches before it are all there, and the answer says there were more. */
    @Test
    void aLargeResultStopsAtTheLimit() throws Exception {
        assumeTrue(ripgrepAvailable(), "ripgrep not installed");
        Files.writeString(tempDir.resolve("many.txt"), "needle\n".repeat(5000));

        var result = run(new GrepTool(), Map.of("pattern", "needle", "path", tempDir.toString(), "limit", 10),
                                        tempDir.toString());

        assertEquals(10, result.details().get("matchCount"));
        assertTrue(result.content().contains("limit reached"), result.content());
    }

    /**
     * Calls run in parallel on one tool instance. Stopping at the limit used to kill the shared "current" process,
     * which could be the other call's rg: that search then came back cut short, as if complete.
     */
    @Test
    void stoppingAtTheLimitStopsOnlyThisCallsSearch() throws Exception {
        assumeTrue(ripgrepAvailable(), "ripgrep not installed");
        Files.writeString(tempDir.resolve("many.txt"), "needle\n".repeat(20_000));
        var tool = new GrepTool();
        for (int round = 0; round < 10; round++) {
            var full = java.util.concurrent.CompletableFuture.supplyAsync(() -> run(tool,
                                            Map.of("pattern", "needle", "path", tempDir.toString(), "limit", 30_000),
                                            tempDir.toString()));
            for (int i = 0; i < 5; i++)
                run(tool, Map.of("pattern", "needle", "path", tempDir.toString(), "limit", 1), tempDir.toString());
            assertEquals(20_000, full.get(30, java.util.concurrent.TimeUnit.SECONDS).details().get("matchCount"),
                                            "round " + round);
        }
    }
}
