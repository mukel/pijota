package org.pijota.extensions.title;

import org.pijota.agent.TestSession;
import org.pijota.extensions.testkit.FakeExtensionAPI;
import org.pijota.extensions.testkit.FakeExtensionRuntime;
import org.pijota.messages.Message;
import org.pijota.testkit.FauxLlm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AutoTitleExtensionTest {

    @Test
    void cleanTitleStripsMarkdownQuotesTrailingPunctuationAndBoundsLength() {
        assertEquals("Fix OAuth Refresh Race", AutoTitleExtension.cleanTitle("# \"Fix OAuth Refresh Race.\""));
        assertEquals("Refactor Tool Registry",
                                        AutoTitleExtension.cleanTitle("- `Refactor Tool Registry`:\nExtra line"));
        assertNull(AutoTitleExtension.cleanTitle("   \n  "));
        assertEquals(80, AutoTitleExtension.cleanTitle("x".repeat(120)).length());
    }

    @Test
    void generatesAndPersistsTitleAfterFirstAssistantReply(@TempDir Path dir) throws Exception {
        var ts = TestSession.in(dir).build();
        ts.llm().enqueue(FauxLlm.Response.content("Initial answer"));
        ts.llm().enqueue(FauxLlm.Response.content("Debug Maven Sandbox"));

        var runtime = new FakeExtensionRuntime();
        runtime.setLlm(ts.llm());
        var api = new FakeExtensionAPI(runtime);
        var ext = new AutoTitleExtension(ts.session());
        ext.init(api);
        ext.onReady(runtime);

        ts.session().prompt("Why does Maven fail in sandbox?").get(5, TimeUnit.SECONDS);
        String generated = ext.maybeGenerateTitle(runtime).get(5, TimeUnit.SECONDS);

        assertEquals("Debug Maven Sandbox", generated);
        assertEquals("Debug Maven Sandbox", ts.session().cachedSessionName());
        assertEquals("Debug Maven Sandbox", ts.session().sessionName());

        // Second turn must not regenerate or overwrite the existing title.
        assertNull(ext.maybeGenerateTitle(runtime).get(5, TimeUnit.SECONDS));
    }

    @Test
    void doesNotOverwriteManualSessionNameSetBeforeOrDuringGeneration(@TempDir Path dir) throws Exception {
        var ts = TestSession.in(dir).build();
        ts.session().agentLoop().restoreMessages(java.util.List.of(new Message.User("hi"),
                                        new Message.Assistant("hello", java.util.List.of(), null)));
        ts.session().setSessionName("Manual Title");

        var runtime = new FakeExtensionRuntime();
        runtime.setLlm(ts.llm());
        var ext = new AutoTitleExtension(ts.session());
        assertNull(ext.maybeGenerateTitle(runtime).get(5, TimeUnit.SECONDS));
        assertEquals("Manual Title", ts.session().cachedSessionName());
        assertTrue(ts.llm().requests().isEmpty(), "already-named session must not call LLM");
    }

    @Test
    void skipsAbortedTurnWithoutAssistantReplyAndRetriesAfterReply(@TempDir Path dir) throws Exception {
        var ts = TestSession.in(dir).build();
        ts.session().agentLoop().restoreMessages(java.util.List.of(new Message.User("first attempt")));

        var runtime = new FakeExtensionRuntime();
        runtime.setLlm(ts.llm());
        var ext = new AutoTitleExtension(ts.session());

        assertNull(ext.maybeGenerateTitle(runtime).get(5, TimeUnit.SECONDS));
        assertTrue(ts.llm().requests().isEmpty(), "must wait until an assistant reply exists");

        ts.llm().enqueue(FauxLlm.Response.content("Retry Title"));
        ts.session().agentLoop().restoreMessages(java.util.List.of(new Message.User("first attempt"),
                                        new Message.Assistant("done", java.util.List.of(), null)));
        assertEquals("Retry Title", ext.maybeGenerateTitle(runtime).get(5, TimeUnit.SECONDS));
    }
}
