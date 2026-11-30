package org.pijota.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SessionExporterTest {

    /**
     * Every export opened at "Turn 2". The flush triggered by the first user message has an empty accumulator and
     * writes nothing, but the call site passed {@code ++turnNumber} regardless, so number 1 was spent on nothing.
     */
    @Test
    void turnsAreNumberedFromOne(@TempDir Path dir) throws Exception {
        Path session = dir.resolve("s.jsonl");
        Files.writeString(session, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"content":"first"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","content":"one"}
                                        {"type":"message","role":"user","id":"u2","parentId":"a1","content":"second"}
                                        {"type":"message","role":"assistant","id":"a2","parentId":"u2","content":"two"}
                                        """);

        String md = SessionExporter.toMarkdown(session);

        assertTrue(md.contains("## Turn 1"), md);
        assertTrue(md.contains("## Turn 2"), md);
        assertFalse(md.contains("## Turn 3"), "two turns were numbered up to three: " + md);
    }

    @Test
    void exportMissingFileThrows() {
        assertThrows(IOException.class, () -> {
            SessionExporter.toMarkdown(Path.of("/nonexistent/session.jsonl"));
        });
    }

    @Test
    void exportEmptyJsonlProducesEmptyMarkdown(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc123","timestamp":"2025-01-15T10:30:00Z"}

                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("# Pijota Session"));
        assertTrue(md.contains("*(empty session)*"));
    }

    @Test
    void exportSessionWithUserAssistantTurn(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z","cwd":"/home/user/project"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"hello"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"Hi there!"}
                                        {"type":"message","role":"user","id":"u2","parentId":"a1","timestamp":"2025-01-15T10:32:00Z","content":"help me"}
                                        {"type":"message","role":"assistant","id":"a2","parentId":"u2","timestamp":"2025-01-15T10:32:05Z","content":"Sure, what do you need?"}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("# Pijota Session"));
        assertTrue(md.contains("**Working Directory:** `/home/user/project`"));
        assertTrue(md.contains("**Session:** `abc12345`"));
        assertTrue(md.contains("## Turn "));
        assertTrue(md.contains("### User"));
        assertTrue(md.contains("hello"));
        assertTrue(md.contains("### Assistant"));
        assertTrue(md.contains("Hi there!"));
        assertTrue(md.contains("help me"));
        assertTrue(md.contains("Sure, what do you need?"));
    }

    @Test
    void exportSessionWithToolCalls(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"read file.txt"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"Let me read that","tool_calls":[{"id":"call1","name":"read","arguments":"{\\"file\\":\\"file.txt\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"read","content":"file contents here","is_error":false}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("*Tool calls:*"));
        assertTrue(md.contains("- `read`"));
        assertTrue(md.contains("### Tool: `read`"));
        assertTrue(md.contains("file contents here"));
    }

    @Test
    void exportSessionWithThinking(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"question"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"answer","thinking":"Let me think about this"}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("<details>"));
        assertTrue(md.contains("<summary>Thinking</summary>"));
        assertTrue(md.contains("Let me think about this"));
    }

    @Test
    void exportSessionWithCompaction(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"old msg"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"old response"}
                                        {"type":"compaction","id":"c1","parentId":"a1","summary":"summarized context","compactedCount":2}
                                        {"type":"message","role":"user","id":"u2","parentId":"c1","timestamp":"2025-01-15T10:32:00Z","content":"new msg"}
                                        {"type":"message","role":"assistant","id":"a2","parentId":"u2","timestamp":"2025-01-15T10:32:05Z","content":"new response"}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("## Compaction"));
        assertTrue(md.contains("summarized context"));
        assertTrue(md.contains("## Turn "));
        assertTrue(md.contains("new msg"));
        assertTrue(md.contains("new response"));
    }

    @Test
    void exportSessionWithErrorToolResult(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"run command"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"bash","arguments":"{\\"command\\":\\"bad\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"bash","content":"command not found","is_error":true}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("error"));
    }

    @Test
    void exportSessionWithBashToolDetails(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"run ls"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"bash","arguments":"{\\"command\\":\\"ls\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"bash","content":"output here","is_error":false,"details":{"exitCode":1}}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("**Exit code:** 1"));
    }

    @Test
    void exportSessionWithGlobToolDetails(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"search"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"glob","arguments":"{\\"pattern\\":\\"*.java\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"glob","content":"result","is_error":false,"details":{"resultCount":5}}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("5 result(s)"));
    }

    @Test
    void exportSessionWithGrepToolDetails(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"grep for test"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"grep","arguments":"{\\"pattern\\":\\"test\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"grep","content":"matches","is_error":false,"details":{"matchCount":3,"pattern":"test"}}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("3 match(es)"));
        assertTrue(md.contains("test"));
    }

    @Test
    void exportSessionWithWriteToolDetails(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"write file"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"write","arguments":"{\\"filePath\\":\\"/tmp/out.txt\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"write","content":"ok","is_error":false,"details":{"filePath":"/tmp/out.txt"}}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("**File:** `/tmp/out.txt`"));
    }

    @Test
    void exportSessionWithLargeToolOutputTruncates(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        var largeContent = "x".repeat(15_000);
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"run"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"bash","arguments":"{}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"bash","content":"%s","is_error":false}
                                        """
                                        .formatted(largeContent));

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("(output truncated"));
    }

    @Test
    void exportSessionWithModelChangeSkipped(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"model_change","id":"mc1","parentId":null,"provider":"openai","model":"gpt-4"}
                                        {"type":"message","role":"user","id":"u1","parentId":"mc1","timestamp":"2025-01-15T10:31:00Z","content":"hello"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"hi"}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("hello"));
        assertTrue(md.contains("hi"));
    }

    @Test
    void exportSessionWithReadToolDetails(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"read file"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"","tool_calls":[{"id":"call1","name":"read","arguments":"{\\"filePath\\":\\"/tmp/file.txt\\"}"}]}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"a1","timestamp":"2025-01-15T10:31:06Z","tool_name":"read","content":"file contents","is_error":false,"details":{"totalLines":42,"offset":10,"limit":20}}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);
        assertTrue(md.contains("42 line(s)"));
        assertTrue(md.contains("offset 10"));
        assertTrue(md.contains("limit 20"));
    }

    /**
     * An export is the one artefact of a session meant to leave the machine: attached to an issue, pasted into a
     * review, mailed to a colleague. The JSONL behind it sits under a 0700 home; the markdown does not. A key pasted
     * into a prompt is in the transcript, so it has to be caught on the way out.
     */
    @Test
    void aCredentialPastedIntoAPromptDoesNotLeaveInTheExport(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"s1","timestamp":"2025-01-15T10:30:00Z","cwd":"/w"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"use sk-abcdef1234567890 for now"}
                                        {"type":"message","role":"assistant","id":"a1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","content":"authorization: bearer tok_9876543210"}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);

        assertFalse(md.contains("sk-abcdef1234567890"), "the key survived the export:\n" + md);
        assertFalse(md.contains("tok_9876543210"), "the bearer token survived the export:\n" + md);
        assertTrue(md.contains("sk-***"), "and it is visibly redacted rather than silently dropped:\n" + md);
        // The transcript is still a transcript: only the credential shape goes.
        assertTrue(md.contains("use") && md.contains("for now"), "surrounding prose must survive:\n" + md);
    }

    /** HTML goes through the same door, so it cannot become the unredacted way out. */
    @Test
    void theHtmlExportIsRedactedToo(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"s1","timestamp":"2025-01-15T10:30:00Z","cwd":"/w"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"key sk-zzzzzzzzzzzzzzzz here"}
                                        """);

        assertFalse(SessionExporter.toHtml(sessionFile).contains("sk-zzzzzzzzzzzzzzzz"));
    }

    /** A command's colour codes are junk in a document, and its other escapes would run when the export is cat'ed. */
    @Test
    void toolOutputEscapesDoNotReachTheExport(@TempDir Path tmp) throws Exception {
        var sessionFile = tmp.resolve("session.jsonl");
        Files.writeString(sessionFile, """
                                        {"type":"session","id":"abc12345","timestamp":"2025-01-15T10:30:00Z"}
                                        {"type":"message","role":"user","id":"u1","parentId":null,"timestamp":"2025-01-15T10:31:00Z","content":"run it"}
                                        {"type":"message","role":"tool_result","id":"t1","parentId":"u1","timestamp":"2025-01-15T10:31:05Z","tool_call_id":"c1","tool_name":"bash","content":"\\u001b[31mFAILED\\u001b[0m\\u001b[2J"}
                                        """);

        var md = SessionExporter.toMarkdown(sessionFile);

        assertTrue(md.contains("FAILED"), md);
        assertFalse(md.contains("\u001b"), "no raw escape survives: " + md);
        assertFalse(md.contains("[31m"), "colour is dropped, not spelled out");
        assertTrue(md.contains("^[[2J"), "a non-colour escape is shown, not obeyed");
    }
}
