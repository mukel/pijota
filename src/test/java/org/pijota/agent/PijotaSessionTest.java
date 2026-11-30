package org.pijota.agent;

import org.pijota.config.AppConfig;
import org.pijota.llm.ThinkingLevel;
import org.pijota.messages.Message;
import org.pijota.messages.ToolCall;
import org.pijota.testkit.Await;
import org.pijota.testkit.FauxLlm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.pijota.testkit.FauxLlm.Response.contentWithUsage;

class PijotaSessionTest {

    @TempDir
    Path tempDir;

    private PijotaSession createSession(boolean noSession) throws Exception {
        return createSession(noSession, 0, null);
    }

    private PijotaSession createSession(boolean noSession, int contextWindow,
                                    AppConfig.CompactionConfig compactionConfig) {
        var builder = TestSession.in(tempDir).contextWindow(contextWindow);
        if (noSession)
            builder.noSession();
        if (compactionConfig != null)
            builder.compaction(compactionConfig);
        return builder.build().session();
    }

    @Test
    void sanitizeNameCollapsesControlCharsToSingleLine() {
        // A /name value with a newline/tab/ESC must not corrupt the single-line status bar (or inject ANSI into it).
        assertEquals("my session", PijotaSession.sanitizeName("my\nsession"));
        assertEquals("a b", PijotaSession.sanitizeName("a\t\tb"));
        assertEquals("clean", PijotaSession.sanitizeName("  clean  "));
        assertEquals("x [31m y", PijotaSession.sanitizeName("x\u001b[31m y")); // ESC gone: no ANSI injection
        assertNull(PijotaSession.sanitizeName("   \n\t "));
        assertNull(PijotaSession.sanitizeName(null));
    }

    @Test
    void constructorCreatesSessionFileByDefault() throws Exception {
        var session = createSession(false);

        assertNotNull(session.sessionFile());
        assertTrue(Files.exists(session.sessionFile()));
    }

    @Test
    void constructorSkipsSessionFileWhenNoSession() throws Exception {
        var session = createSession(true);

        assertNull(session.sessionFile());
    }

    @Test
    void promptRunsAgentAndSavesMessages() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("hello"));

        var messages = session.prompt("hi").get(2, TimeUnit.SECONDS);

        assertTrue(messages.stream().anyMatch(m -> m instanceof Message.User u && u.content().equals("hi")),
                                        "should contain user message");
        assertTrue(messages.stream().anyMatch(m -> m instanceof Message.Assistant a && a.content().equals("hello")),
                                        "should contain assistant response");
        assertEquals("hello", session.lastAssistantContent());
        assertEquals(1, session.userMessages().size());

        var lines = Files.readAllLines(session.sessionFile());
        assertTrue(lines.stream().anyMatch(l -> l.contains("\"role\":\"user\"")));
        assertTrue(lines.stream().anyMatch(l -> l.contains("\"role\":\"assistant\"")));
    }

    @Test
    void followUpMessageRunsAdditionalTurn() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("first")).enqueue(contentWithUsage("second"));

        session.followUp("follow this");
        var messages = session.prompt("hi").get(3, TimeUnit.SECONDS);

        assertTrue(messages.size() >= 5);
        assertEquals("follow this", ((Message.User) messages.get(3)).content());
    }

    @Test
    void abortStopsActivePrompt() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.blockUntilAborted();

        var future = session.prompt("start");
        Await.until(session::isBusy);
        session.abort();

        assertDoesNotThrow(() -> future.get(1, TimeUnit.SECONDS));
    }

    @Test
    void isBusyReflectsAgentLoopState() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.blockUntilAborted();

        var future = session.prompt("start");
        assertTrue(session.isBusy());
        session.abort();
        future.get(1, TimeUnit.SECONDS);
        assertFalse(session.isBusy());
    }

    @Test
    void sessionNameRoundTrip() throws Exception {
        var session = createSession(false);

        session.setSessionName("My Session");

        assertEquals("My Session", session.sessionName());
    }

    @Test
    void setThinkingLevelPersistsChange() throws Exception {
        var session = createSession(false);

        session.setThinkingLevel(ThinkingLevel.HIGH);

        assertEquals(ThinkingLevel.HIGH, session.latestThinkingLevel());
    }

    @Test
    void switchModelPersistsModelAndCacheMetadata() throws Exception {
        var session = createSession(false);

        session.switchModel("openai", "gpt-4o", "key", 128000);

        var selection = session.latestModelSelection();
        assertNotNull(selection);
        assertEquals("openai", selection.provider());
        assertEquals("gpt-4o", selection.model());

        var cache = session.cacheMetadata();
        assertNotNull(cache);
        assertEquals("openai", cache.provider());
    }

    @Test
    void estimatedContextTokensIsPositiveAfterPrompt() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("ok"));

        session.prompt("hi").get(2, TimeUnit.SECONDS);

        assertTrue(session.estimatedContextTokens() > 0);
    }

    @Test
    void compactReturnsResult() throws Exception {
        var session = createSession(false, 1000, new AppConfig.CompactionConfig(true, 100, 1));
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("a1"));
        session.prompt("small").get(2, TimeUnit.SECONDS);
        // Add enough messages so compact can drop some while keeping recent ones
        session.agentLoop().sendUserMessage("old1");
        session.agentLoop().sendUserMessage("old2");
        session.agentLoop().sendUserMessage("recent big " + "x".repeat(100_000));

        assertTrue(session.compact("compact"));
    }

    @Test
    void saveAndLoadMessages() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("ok"));
        session.prompt("hi").get(2, TimeUnit.SECONDS);

        var saveFile = tempDir.resolve("saved.jsonl");
        session.saveMessages(saveFile);
        var loadedCount = session.load(saveFile);

        assertTrue(loadedCount >= 2);
    }

    @Test
    void newSessionCreatesAndSwitchesToNewFile() throws Exception {
        var session = createSession(false);
        var original = session.sessionFile();

        var newFile = session.newSession();

        assertNotNull(newFile);
        assertNotEquals(original, newFile);
        assertEquals(newFile, session.sessionFile());
    }

    @Test
    void continueLastSessionLoadsLatestOtherThanCurrent() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("ok"));
        session.prompt("hi").get(2, TimeUnit.SECONDS); // give it real content so it persists past newSession
        var firstFile = session.sessionFile();
        session.newSession();

        var reloaded = session.continueLastSession();

        assertTrue(reloaded > 0);
        assertEquals(firstFile, session.sessionFile());
    }

    @Test
    void forkFromCreatesNewBranchSession() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("ok"));
        session.prompt("hi").get(2, TimeUnit.SECONDS);
        var original = session.sessionFile();
        var entryId = session.leafId();
        assertNotNull(entryId);

        var forked = session.forkFrom(entryId);

        assertNotNull(forked);
        assertNotEquals(original, forked);
        assertEquals(forked, session.sessionFile());
    }

    @Test
    void cloneCurrentBranchCreatesNewSession() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("ok"));
        session.prompt("hi").get(2, TimeUnit.SECONDS);
        var original = session.sessionFile();

        var cloned = session.cloneCurrentBranch();

        assertNotNull(cloned);
        assertNotEquals(original, cloned);
        assertEquals(cloned, session.sessionFile());
    }

    @Test
    void deleteSessionRemovesNonActiveFile() throws Exception {
        var sessionManager = new SessionManager(tempDir);
        var session = createSession(false);
        var other = sessionManager.createSession(tempDir.toString());
        var id = other.getFileName().toString().replace(".jsonl", "");

        session.deleteSession(id);

        assertFalse(Files.exists(other));
    }

    @Test
    void undoLastUserTurnRemovesLastUserAndFollowingMessages() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        llm.enqueue(contentWithUsage("a1")).enqueue(contentWithUsage("a2"));
        session.prompt("first").get(2, TimeUnit.SECONDS);
        session.prompt("second").get(2, TimeUnit.SECONDS);

        var undone = session.undoLastUserTurn();

        assertTrue(undone.isPresent());
        assertEquals("second", undone.get());
    }

    @Test
    void consumeSessionWarningIsEmptyByDefault() {
        assertDoesNotThrow(() -> {
            var session = createSession(true);
            assertTrue(session.consumeSessionWarning().isEmpty());
        });
    }

    @Test
    void closeClosesAgentLoop() {
        assertDoesNotThrow(() -> {
            var session = createSession(true);
            session.close();
            assertTrue(session.agentLoop().isClosed());
        });
    }

    /**
     * Stopping a turn releases whatever its tools were blocked on.
     *
     * <p>
     * A dialog is only ever opened by a tool, so the turn is busy the whole time one waits. This lived in the TUI's Esc
     * handler, which meant the web Stop button, Telegram's /stop and an extension's abort() each left the request
     * behind: the asker was gone, nothing could answer it, and the loop stayed parked forever. It belongs to abort, so
     * that a frontend cannot forget it and a new abort site inherits it.
     */
    @Test
    void abortingATurnReleasesWhateverItWasAskingTheUser() {
        var released = new java.util.concurrent.atomic.AtomicInteger();
        var extensions = new org.pijota.extensions.ExtensionRegistry();
        extensions.setTui(new org.pijota.extensions.UiContext() {
            @Override
            public void setStatus(String message) {}

            @Override
            public void cancelPending() {
                released.incrementAndGet();
            }
        });

        TestSession.in(tempDir).extensions(extensions).noSession().build().session().abort();

        assertEquals(1, released.get(), "abort must release the frontend's pending dialog");
    }

    /** No frontend attached (headless, a sub-agent) is not a reason for abort to throw. */
    @Test
    void abortingWithNoFrontendAttachedIsFine() {
        assertDoesNotThrow(() -> TestSession.in(tempDir).noSession().build().session().abort());
    }

    /**
     * A follow-up typed while a turn runs reaches the model and is answered, and used to leave no trace on disk: a
     * reloaded session showed the reply with no question above it. Every way a user message enters history now
     * persists, not only the typed prompt the caller happened to save by hand.
     */
    @Test
    void aFollowUpQueuedDuringATurnSurvivesAReload() throws Exception {
        var ts = TestSession.in(tempDir).build();
        ts.llm().enqueue(contentWithUsage("first"));
        ts.llm().enqueue(contentWithUsage("second"));
        // Queued from inside the turn, which is the only time the queue is drained -- and the case a user hits by
        // typing while the model is still answering.
        var queued = new java.util.concurrent.atomic.AtomicBoolean();
        ts.session().addEventListener(event -> {
            if (event instanceof AgentEvent.AssistantMessage && queued.compareAndSet(false, true))
                ts.session().followUp("the follow-up");
        });

        ts.session().prompt("original question").get(10, TimeUnit.SECONDS);

        var onDisk = new SessionManager(tempDir).loadMessages(ts.session().sessionFile()).stream()
                                        .filter(m -> m instanceof Message.User).map(m -> ((Message.User) m).content())
                                        .toList();
        assertTrue(onDisk.contains("the follow-up"),
                                        "the queued message must be on disk, not only in memory: " + onDisk);
        assertTrue(onDisk.contains("original question"), "and the typed one still is: " + onDisk);
    }

    /**
     * Resume restores the model and thinking level from the current branch. A /tree jump back to a point recorded under
     * an earlier model resumed with that model, not the one in use when the jump was made.
     */
    @Test
    void aTreeJumpRecordsTheLiveModelOnTheBranchItLandsOn() throws Exception {
        var session = createSession(false);
        var llm = (FauxLlm) session.agentLoop().llm();
        session.switchModel("faux", "model-a", null, 100_000);
        llm.enqueue(contentWithUsage("one")).enqueue(contentWithUsage("two"));
        var first = session.prompt("first").get(2, TimeUnit.SECONDS);
        session.switchModel("faux", "model-b", null, 100_000);
        session.setThinkingLevel(ThinkingLevel.HIGH);
        session.prompt("second").get(2, TimeUnit.SECONDS);

        var firstUser = first.stream().filter(m -> m instanceof Message.User).findFirst().orElseThrow();
        session.branchTo(firstUser.id().toString());

        assertEquals("model-b", session.latestModelSelection().model(), "the model in use, not the branch's old one");
        assertEquals(ThinkingLevel.HIGH, session.latestThinkingLevel());
    }

    /** An interrupt before the model said or called anything hands the prompt back, and takes it out of the history. */
    @Test
    void anUnansweredPromptIsTakenBackAfterAnInterrupt() throws Exception {
        var session = createSession(true);
        session.agentLoop().restoreMessages(List.of(new Message.User("fix teh bug"),
                                        new Message.Assistant("", List.of(), "thinking about it")));

        assertEquals(Optional.of("fix teh bug"), session.takeBackUnansweredPrompt());
        assertTrue(session.messages().stream().noneMatch(m -> m instanceof Message.User), "and it left the history");
    }

    /** Once the model has answered, with text or a tool call, the prompt stays: the interrupt stopped real work. */
    @Test
    void anAnsweredPromptStays() throws Exception {
        var session = createSession(true);
        session.agentLoop().restoreMessages(List.of(new Message.User("fix the bug"),
                                        new Message.Assistant("", List.of(new ToolCall("t1", "read", "{}")), null)));
        assertTrue(session.takeBackUnansweredPrompt().isEmpty());

        session.agentLoop().clearMessages();
        session.agentLoop().restoreMessages(List.of(new Message.User("explain"),
                                        new Message.Assistant("It is", List.of(), null)));
        assertTrue(session.takeBackUnansweredPrompt().isEmpty());
    }

    /**
     * Stopping does not send what was typed while the turn ran. Left in the queue it ran after the next prompt's
     * answer, out of order; abort hands it back for the frontend to say so.
     */
    @Test
    void abortHandsBackWhatWasQueuedAndNeverSendsIt() throws Exception {
        var ts = TestSession.in(tempDir).build();
        var session = ts.session();
        ts.llm().blockUntilAborted();
        var running = session.prompt("first");
        org.pijota.testkit.Await.until(session::isBusy);
        session.followUp("typed while busy");

        assertEquals(Optional.of("typed while busy"), session.abort());
        running.get(2, TimeUnit.SECONDS);
        assertTrue(session.queuedFollowUps().isEmpty());

        ts.llm().enqueue(contentWithUsage("answer"));
        session.prompt("next").get(2, TimeUnit.SECONDS);
        assertTrue(ts.llm().requests().stream().flatMap(r -> r.messages().stream()).noneMatch(
                                        m -> m instanceof Message.User u && u.content().contains("typed while busy")),
                                        "the dropped message never reaches the model");
    }

    /** A prompt comes back as typed: the reminder plan mode appended is pijota's text, not the user's. */
    @Test
    void anUndonePromptComesBackWithoutAppendedReminders() throws Exception {
        var session = createSession(true);
        session.agentLoop().restoreMessages(List.of(new Message.User(
                                        "refactor it\n<system-reminder>plan mode: do not edit</system-reminder>")));

        assertEquals(Optional.of("refactor it"), session.undoLastUserTurn());
    }
}
