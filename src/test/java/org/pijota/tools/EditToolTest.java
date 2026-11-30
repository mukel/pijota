package org.pijota.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.pijota.testkit.ToolRunner.run;

class EditToolTest {
    @TempDir
    Path tempDir;

    /**
     * The patch handed to the model is a unified diff, and a unified diff has a spelling. The empty string after a
     * file's final newline was counted as a line, so a three line file produced {@code @@ -1,4 +1,4 @@} and a blank
     * context row after the change -- a hunk git would not have written, describing one more line than the file has,
     * given to a model that is expected to produce the same format back.
     */
    @Test
    void thePatchGivenToTheModelCountsLinesAsGitDoes() throws Exception {
        var path = tempDir.resolve("f.txt");
        Files.writeString(path, "one\ntwo\nthree\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "two", "newText", "TWO"))), tempDir);

        String patch = (String) result.details().get("patch");
        assertTrue(patch.contains("@@ -1,3 +1,3 @@"),
                                        () -> "three lines, not four, and no trailing blank row:\n" + patch);
        assertFalse(patch.endsWith("\n \n"), () -> "a blank context row trails the hunk:\n" + patch);
    }

    @Test
    void appliesExactSingleEdit() throws Exception {
        var path = tempDir.resolve("f.txt");
        Files.writeString(path, "hello world\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "hello", "newText", "hi"))), tempDir);

        assertFalse(result.isError());
        assertEquals("hi world\n", Files.readString(path));
    }

    @Test
    void appliesMultipleEdits() throws Exception {
        var path = tempDir.resolve("multi.txt");
        Files.writeString(path, "alpha beta gamma");

        var edits = List.of(Map.of("oldText", "alpha", "newText", "A"), Map.of("oldText", "gamma", "newText", "C"));
        var result = run(new EditTool(), Map.of("path", path.toString(), "edits", edits), tempDir);

        assertFalse(result.isError());
        assertEquals("A beta C", Files.readString(path));
    }

    @Test
    void rejectsAmbiguousOldText() throws Exception {
        var path = tempDir.resolve("dup.txt");
        Files.writeString(path, "abc abc abc");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "abc ", "newText", "xyz "))), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("unique") || result.content().contains("matches"),
                                        "should reject text that appears multiple times: " + result.content());
    }

    @Test
    void rejectsOverlappingEdits() throws Exception {
        var path = tempDir.resolve("overlap.txt");
        Files.writeString(path, "abcdef");

        var edits = List.of(Map.of("oldText", "abc", "newText", "x"), Map.of("oldText", "cde", "newText", "y"));
        var result = run(new EditTool(), Map.of("path", path.toString(), "edits", edits), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("overlap"));
    }

    @Test
    void rejectsEmptyOldText() throws Exception {
        var path = tempDir.resolve("e.txt");
        Files.writeString(path, "text");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "", "newText", "replacement"))), tempDir);

        assertTrue(result.isError());
    }

    @Test
    void rejectsMissingPath() {
        var result = run(new EditTool(), Map.of("edits", List.of(Map.of("oldText", "a", "newText", "b"))), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("No path"));
    }

    @Test
    void rejectsUnwritableFile() throws Exception {
        var path = tempDir.resolve("ro.txt");
        Files.writeString(path, "hello");
        var file = path.toFile();
        file.setWritable(false);
        try {
            var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                            List.of(Map.of("oldText", "hello", "newText", "hi"))), tempDir);

            assertTrue(result.isError());
            assertTrue(result.content().contains("Cannot read/write"));
        } finally {
            file.setWritable(true);
        }
    }

    @Test
    void preservesLineEndings() throws Exception {
        var path = tempDir.resolve("crlf.txt");
        Files.writeString(path, "old\r\nsecond\r\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "old", "newText", "new"))), tempDir);

        assertFalse(result.isError());
        assertEquals("new\r\nsecond\r\n", Files.readString(path));
    }

    @Test
    void matchesPastTheBomAndKeepsIt() throws Exception {
        var path = tempDir.resolve("bom.txt");
        Files.writeString(path, "﻿hello world");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "hello", "newText", "hi"))), tempDir);

        assertFalse(result.isError());
        assertEquals("﻿hi world", Files.readString(path), "matched without the BOM, written back with it");
    }

    @Test
    void legacySingleEditOutsideEditsArray() throws Exception {
        var path = tempDir.resolve("legacy.txt");
        Files.writeString(path, "foo bar");

        var args = new HashMap<String, Object>();
        args.put("path", path.toString());
        args.put("oldText", "foo");
        args.put("newText", "baz");
        var result = run(new EditTool(), args, tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("baz bar", Files.readString(path));
    }

    @Test
    void editsAsJsonString() throws Exception {
        var path = tempDir.resolve("json.txt");
        Files.writeString(path, "hello");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        "[{\"oldText\":\"hello\",\"newText\":\"hi\"}]"), tempDir);

        assertFalse(result.isError());
        assertEquals("hi", Files.readString(path));
    }

    @Test
    void fuzzyTrailingWhitespaceMatch() throws Exception {
        var path = tempDir.resolve("ws.txt");
        Files.writeString(path, "hello \nworld");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "hello ", "newText", "hi"))), tempDir);

        assertFalse(result.isError());
        assertEquals("hi\nworld", Files.readString(path));
    }

    @Test
    void fuzzyMatchesAcrossIndentationDifference() throws Exception {
        // file is tab-indented; the model reproduces the line with spaces, not a literal substring, so only the
        // whitespace-insensitive fuzzy path can match it
        var path = tempDir.resolve("indent.py");
        Files.writeString(path, "if x:\n\tdo_thing()\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "    do_thing()", "newText", "\tdo_other()"))),
                                        tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("if x:\n\tdo_other()\n", Files.readString(path));
    }

    @Test
    void fuzzyMatchesMultiLineBlockAtDifferentIndent() throws Exception {
        var path = tempDir.resolve("block.py");
        Files.writeString(path, "def g():\n    a = 1\n    b = 2\n    return a + b\n");

        // dedented two-line block from the model
        var edits = List.of(Map.of("oldText", "a = 1\nb = 2", "newText", "    a = 10\n    b = 20"));
        var result = run(new EditTool(), Map.of("path", path.toString(), "edits", edits), tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("def g():\n    a = 10\n    b = 20\n    return a + b\n", Files.readString(path));
    }

    @Test
    void fuzzyEditDoesNotRewriteTheRestOfTheFile() throws Exception {
        // a line elsewhere has trailing whitespace + a smart quote; a fuzzy edit must leave it byte-for-byte intact
        var path = tempDir.resolve("local.txt");
        Files.writeString(path, "keep me   \ntarget line\n‘untouched’\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "  target line  ", "newText", "changed"))), tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("keep me   \nchanged\n‘untouched’\n", Files.readString(path));
    }

    @Test
    void ambiguousFuzzyMatchIsRejected() throws Exception {
        var path = tempDir.resolve("dup.txt");
        Files.writeString(path, "  foo\n    foo\nbar\n"); // two lines canonicalize to "foo"

        // trailing space => not a literal substring (forces the fuzzy path), which then finds two candidates
        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "foo ", "newText", "baz"))), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("not found"), result.content());
    }

    @Test
    void unicodeNormalizationFuzzyMatch() throws Exception {
        var path = tempDir.resolve("uni.txt");
        Files.writeString(path, "‘ello world");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "‘ello", "newText", "Hello"))), tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("Hello world", Files.readString(path));
    }

    @Test
    void reportsNoChangesWhenReplacementIdentical() throws Exception {
        var path = tempDir.resolve("same.txt");
        Files.writeString(path, "hello");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "hello", "newText", "hello"))), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("No changes"));
    }

    @Test
    void renderResultReturnsContentOnError() {
        var tool = new EditTool();
        var result = Tool.ToolResult.error("err");
        var view = tool.renderResult(new Tool.Args(Map.of()), result, "/tmp");
        assertEquals("err", view.summary());
    }

    @Test
    void renderResultShowsDiffPreview() {
        var tool = new EditTool();
        var result = Tool.ToolResult.success("ok", Map.of("diff", "-1 old\n+1 new"));
        var view = tool.renderResult(new Tool.Args(Map.of()), result, "/tmp");
        assertEquals("ok", view.summary());
        assertTrue(view.body().contains("-1 old"));
        assertTrue(view.body().contains("+1 new"));
    }

    @Test
    void renderResultTruncatesLongDiff() {
        var tool = new EditTool();
        var diff = IntStream.range(0, 25).mapToObj(i -> (i % 2 == 0 ? "-" : "+") + i + " line")
                                        .collect(Collectors.joining("\n"));
        var result = Tool.ToolResult.success("ok", Map.of("diff", diff));
        var view = tool.renderResult(new Tool.Args(Map.of()), result, "/tmp");
        assertEquals("ok", view.summary());
        assertTrue(view.body().contains("… 5 more changed lines"));
    }

    /** C# and PowerShell files commonly start with a BOM; an edit must not silently remove it. */
    @Test
    void keepsTheByteOrderMark() throws Exception {
        var path = tempDir.resolve("Program.cs");
        Files.writeString(path, "\uFEFFclass A {}\r\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "class A", "newText", "class B"))), tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("\uFEFFclass B {}\r\n", Files.readString(path));
    }

    /** Rewriting a Latin-1 file as UTF-8 would corrupt every accented byte; refuse, and say why. */
    @Test
    void refusesAFileThatIsNotUtf8() throws Exception {
        var path = tempDir.resolve("legacy.txt");
        byte[] latin1 = "caf\u00e9 au lait\n".getBytes(StandardCharsets.ISO_8859_1);
        Files.write(path, latin1);

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "lait", "newText", "milk"))), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("not UTF-8"), result.content());
        assertArrayEquals(latin1, Files.readAllBytes(path), "and the file is left as it was");
    }

    /**
     * The model quotes a block without its indentation and writes the replacement the same way. Matched regardless of
     * indent, it used to be written back dedented: in Python, out of the function it belonged to.
     */
    @Test
    void aDedentedReplacementLandsAtTheFilesIndent() throws Exception {
        var path = tempDir.resolve("block.py");
        Files.writeString(path, "def g():\n    a = 1\n    if a:\n        b = 2\n    return a\n");

        var edits = List.of(Map.of("oldText", "a = 1\nif a:\n    b = 2", "newText", "a = 10\nif a:\n    b = 20"));
        var result = run(new EditTool(), Map.of("path", path.toString(), "edits", edits), tempDir);

        assertFalse(result.isError(), result.content());
        assertEquals("def g():\n    a = 10\n    if a:\n        b = 20\n    return a\n", Files.readString(path));
    }

    /** The usual reason oldText is missing: the edit already applied. Saying so saves a re-read and a retry. */
    @Test
    void aMissSaysWhenTheEditIsAlreadyApplied() throws Exception {
        var path = tempDir.resolve("done.txt");
        Files.writeString(path, "int retries = computeRetryBudget(config);\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "int retries = 3;", "newText",
                                                                        "int retries = computeRetryBudget(config);"))),
                                        tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("may already be applied"), result.content());
    }

    /** Otherwise the closest lines, numbered, so the next attempt can copy them instead of re-reading the file. */
    @Test
    void aMissShowsTheClosestLines() throws Exception {
        var path = tempDir.resolve("code.py");
        Files.writeString(path, "import os\n\ndef load(path):\n    data = read(path)\n    return parse(data)\n\nprint(1)\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits", List.of(Map.of("oldText",
                                        "def load(path):\n    data = read_file(path)\n    return parse(data)",
                                        "newText", "x"))), tempDir);

        assertTrue(result.isError());
        assertTrue(result.content().contains("The closest lines in the file:\n3: def load(path):\n"
                                        + "4:     data = read(path)\n5:     return parse(data)"), result.content());
        assertFalse(result.content().contains("print(1)"), "only the span that matched is shown");
    }

    @Test
    void aMissWithNothingCloseAddsNoHint() throws Exception {
        var path = tempDir.resolve("other.txt");
        Files.writeString(path, "alpha\nbeta\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits",
                                        List.of(Map.of("oldText", "something else entirely", "newText", "x"))),
                                        tempDir);

        assertTrue(result.isError());
        assertFalse(result.content().contains("closest lines"), result.content());
    }

    /** One line in common is coincidence, not a location: at least half of oldText has to line up. */
    @Test
    void oneCoincidentalLineIsNotAHint() throws Exception {
        var path = tempDir.resolve("coincidence.py");
        Files.writeString(path, "def other():\n    return result\n");

        var result = run(new EditTool(), Map.of("path", path.toString(), "edits", List.of(Map.of("oldText",
                                        "def mine():\n    total = sum(xs)\n    log(total)\n    return result",
                                        "newText", "x"))), tempDir);

        assertFalse(result.content().contains("closest lines"), result.content());
    }
}
