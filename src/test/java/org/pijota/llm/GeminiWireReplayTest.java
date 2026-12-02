package org.pijota.llm;

import org.pijota.messages.Message;
import org.pijota.messages.ToolCall;
import org.pijota.testkit.TestTools;
import org.pijota.testkit.WireFixture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Replays recorded Gemini responses. This family streams whole candidate objects rather than deltas, reports usage in
 * its own shape (cache hits inside the prompt count, thinking outside the output count), and signs its reasoning: a
 * function call replayed without its {@code thoughtSignature} is rejected by Gemini 3.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GeminiWireReplayTest {

    private WireFixture wire;

    @BeforeEach
    void startFixture() throws Exception {
        wire = WireFixture.start();
    }

    @AfterEach
    void stopFixture() {
        if (wire != null)
            wire.close();
    }

    private LlmService service() {
        return new LlmService("google", "gemini-4-carbon", p -> "test-key", wire.baseUrl(), List.of(), null);
    }

    private static Message.User user(String text) {
        return new Message.User(UUID.randomUUID(), Instant.now(), text, List.of());
    }

    @Test
    void assemblesTheAnswerAndReportsUsageAsBilled() throws Exception {
        wire.replaySse(WireFixture.sse("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hello \"}],\"role\":\"model\"}}]}",
                                        "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"world\"}],\"role\":\"model\"},"
                                                                        + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":10,"
                                                                        + "\"candidatesTokenCount\":3,\"totalTokenCount\":15,"
                                                                        + "\"cachedContentTokenCount\":4,\"thoughtsTokenCount\":2}}"));

        StreamResult result = service().streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}).get(20,
                                        TimeUnit.SECONDS);

        assertEquals("Hello world", result.content());
        assertTrue(wire.lastRequest().path().contains(":streamGenerateContent"), wire.lastRequest().path());
        assertEquals(6, result.usage().inputTokens(), "the cache hit is not billed as fresh input");
        assertEquals(4, result.usage().cacheReadTokens());
        assertEquals(5, result.usage().outputTokens(), "thinking is billed as output");
    }

    /**
     * A level other than off asks for that much thinking, and to see it; off leaves the model at its default. Gemini 3
     * and later take it as a level, capped at high (xhigh exists on only some of them); older ones as a token budget.
     */
    @Test
    void theThinkingLevelIsRequested() throws Exception {
        wire.replaySse(WireFixture.sse("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}],\"role\":\"model\"},"
                                        + "\"finishReason\":\"STOP\"}]}"));
        var llm = service();

        llm.streamMessages(List.of(user("hi")), List.of(), (a, b) -> {}).get(20, TimeUnit.SECONDS);
        assertFalse(wire.lastRequest().body().contains("thinkingConfig"), "off sends no thinking config");

        for (var level : new ThinkingLevel[] {ThinkingLevel.MEDIUM, ThinkingLevel.MAX}) {
            llm.setThinkingLevel(level);
            llm.streamMessages(List.of(user("hi")), List.of(), (a, b) -> {}).get(20, TimeUnit.SECONDS);
            String sent = wire.lastRequest().body().replaceAll("\\s+", "");
            assertTrue(sent.contains("\"thinkingLevel\":\"" + (level == ThinkingLevel.MAX ? "high" : "medium") + "\""),
                                            sent);
            assertFalse(sent.contains("thinkingBudget"), "a level, not a budget: " + sent);
            assertTrue(sent.contains("\"includeThoughts\":true"), sent);
        }

        var older = new LlmService("google", "gemini-2.5-pro", p -> "test-key", wire.baseUrl(), List.of(), null);
        older.setThinkingLevel(ThinkingLevel.MEDIUM);
        older.streamMessages(List.of(user("hi")), List.of(), (a, b) -> {}).get(20, TimeUnit.SECONDS);
        assertTrue(wire.lastRequest().body().replaceAll("\\s+", "").contains("\"thinkingBudget\":8192"),
                                        "before levels, a budget");
    }

    /**
     * Gemini 3 signs the reasoning behind a function call and rejects the call replayed without that signature: the
     * request after the first tool call of every Gemini 3 turn depended on it surviving the round trip.
     */
    @Test
    void theThoughtSignatureOfAFunctionCallRoundTrips() throws Exception {
        wire.replaySse(WireFixture.sse("{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"ls\","
                                        + "\"args\":{\"value\":\".\"}},\"thoughtSignature\":\"sig-g\"}],\"role\":\"model\"},"
                                        + "\"finishReason\":\"STOP\"}]}"));
        var llm = service();
        var tools = List.of(TestTools.echoing("ls"));

        StreamResult first = llm.streamMessages(List.of(user("list")), tools, (a, b) -> {}).get(20, TimeUnit.SECONDS);
        assertEquals("ls", first.toolCalls().getFirst().name());
        assertEquals("sig-g", first.thinkingSignature());

        var call = first.toolCalls().getFirst();
        var replied = new Message.Assistant("", List.of(new ToolCall(call.id(), call.name(), call.arguments())), null)
                                        .withThinking(null, first.thinkingSignature())
                                        .withSource("google", "gemini-4-carbon");
        llm.streamMessages(List.of(user("list"), replied, new Message.ToolResult(call.id(), "ls", "a.txt", false)),
                                        tools, (a, b) -> {}).get(20, TimeUnit.SECONDS);

        String sent = wire.lastRequest().body().replaceAll("\\s+", "");
        assertTrue(sent.contains("\"thoughtSignature\":\"sig-g\""), "the call goes back signed: " + sent);
    }

    /** Gemini ends every answer with a finishReason; a stream without one is an answer cut off, not a short one. */
    @Test
    void aStreamThatEndsWithoutAFinishReasonIsARetryableError() {
        wire.replaySse(WireFixture.sse("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Half an ans\"}],\"role\":\"model\"}}]}"));

        var thrown = assertThrows(java.util.concurrent.ExecutionException.class,
                                        () -> service().streamMessages(List.of(user("hi")), List.of(), (a, b) -> {})
                                                                        .get(20, TimeUnit.SECONDS));

        assertTrue(org.pijota.util.ErrorUtil.isRetryable(thrown), thrown.toString());
    }
}
