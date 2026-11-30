package org.pijota.llm;

import org.pijota.messages.Message;
import org.pijota.testkit.WireFixture;
import org.pijota.tools.Tool;
import org.pijota.util.Util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Replays recorded Anthropic-style responses. This family shares no wire shape with the OpenAI-compatible one: events
 * are named rather than anonymous, content arrives as indexed blocks rather than a delta string, tool arguments stream
 * as {@code input_json_delta} fragments, thinking is a first-class block, and usage is split across the opening and
 * closing events. Every one of those is a separate place to lose data.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class AnthropicWireReplayTest {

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
        return new LlmService("anthropic", "claude-sonnet-4-20250514", p -> "test-key", wire.baseUrl(), List.of(),
                                        null);
    }

    private static Message.User user(String text) {
        return new Message.User(UUID.randomUUID(), Instant.now(), text, List.of());
    }

    private StreamResult run() throws Exception {
        return service().streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}).get(20, TimeUnit.SECONDS);
    }

    /** A text turn: message_start carries input usage, deltas carry the text, message_delta carries output usage. */
    @Test
    void assemblesTextBlocksAndUsageSplitAcrossEvents() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"role\":\"assistant\","
                                                                        + "\"content\":[],\"model\":\"claude-sonnet-4-20250514\","
                                                                        + "\"usage\":{\"input_tokens\":11,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello \"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"world\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                                                                        + "\"usage\":{\"output_tokens\":3}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        StreamResult result = run();

        assertEquals("Hello world", result.content());
        assertNotNull(result.usage(), "input usage arrives on message_start, output on message_delta");
        assertEquals(11, result.usage().inputTokens());
        assertEquals(3, result.usage().outputTokens());
    }

    /** Tool arguments stream as input_json_delta fragments and must reassemble into the complete JSON. */
    @Test
    void reassemblesToolInputStreamedAsJsonFragments() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":20,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":"
                                                                        + "{\"type\":\"tool_use\",\"id\":\"toolu_01\",\"name\":\"read\",\"input\":{}}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\":\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"a.py\\\"}\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                                                                        + "\"usage\":{\"output_tokens\":9}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        StreamResult result = run();

        assertTrue(result.hasToolCalls(), "a tool_use block must become a tool call");
        var call = result.toolCalls().get(0);
        assertEquals("read", call.name());
        assertEquals("toolu_01", call.id());
        assertEquals("{\"path\":\"a.py\"}", call.arguments().replaceAll("\\s+", ""),
                                        "input_json_delta fragments must reassemble");
    }

    /** Text and a tool call in one response arrive as two indexed blocks; neither may swallow the other. */
    @Test
    void keepsTextAndAToolCallFromTheSameResponseSeparate() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"text_delta\",\"text\":\"Reading it.\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":"
                                                                        + "{\"type\":\"tool_use\",\"id\":\"toolu_02\",\"name\":\"ls\",\"input\":{}}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":"
                                                                        + "{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                                                                        + "\"usage\":{\"output_tokens\":12}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        StreamResult result = run();

        assertEquals("Reading it.", result.content(), "the text block must survive alongside the tool call");
        assertEquals(1, result.toolCalls().size());
        assertEquals("ls", result.toolCalls().get(0).name());
    }

    /**
     * Thinking is its own block type and must land in thinking(), not be concatenated into the answer. Both halves are
     * checked: the request has to actually enable extended thinking, and the response's thinking blocks have to be kept
     * apart from the text ones. With thinking off, no thinking is requested and none comes back.
     */
    @Test
    void keepsThinkingOutOfTheAnswer() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":7,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":"
                                                                        + "{\"type\":\"thinking\",\"thinking\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"thinking_delta\",\"thinking\":\"Let me consider.\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":"
                                                                        + "{\"type\":\"text_delta\",\"text\":\"The answer.\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                                                                        + "\"usage\":{\"output_tokens\":20}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        var llm = service();
        llm.setThinkingLevel(ThinkingLevel.MEDIUM);
        StreamResult result = llm.streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}).get(20,
                                        TimeUnit.SECONDS);

        String sent = wire.lastRequest().body().replaceAll("\\s+", "");
        assertTrue(sent.contains("\"thinking\""), "extended thinking must be requested: " + wire.lastRequest().body());
        assertTrue(sent.contains("\"budget_tokens\":8192"), "the level's budget must be sent: " + sent);

        assertEquals("The answer.", result.content(), "reasoning must not leak into the answer text");
        assertNotNull(result.thinking());
        assertTrue(result.thinking().contains("Let me consider."), "thinking was dropped: " + result.thinking());
    }

    /**
     * Anthropic signs each thinking block and rejects one sent back without its signature, and a tool-calling turn must
     * send its thinking back. The signature arrived and was thrown away, so with thinking on, the request after the
     * first tool call was a 400. It has to survive the whole way: stream, history, and the next request.
     */
    @Test
    void theThinkingSignatureRoundTripsIntoTheNextRequest() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":7,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":"
                                                                        + "{\"type\":\"thinking\",\"thinking\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"thinking_delta\",\"thinking\":\"Let me consider.\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"signature_delta\",\"signature\":\"sig-abc\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":"
                                                                        + "{\"type\":\"text_delta\",\"text\":\"The answer.\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                                                                        + "\"usage\":{\"output_tokens\":20}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));
        var llm = service();
        llm.setThinkingLevel(ThinkingLevel.MEDIUM);

        StreamResult first = llm.streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}).get(20,
                                        TimeUnit.SECONDS);
        assertEquals("sig-abc", first.thinkingSignature());

        var replied = new Message.Assistant("The answer.", List.of(), null)
                                        .withThinking(first.thinking(), first.thinkingSignature())
                                        .withSource("anthropic", "claude-sonnet-4-20250514");
        llm.streamMessages(List.of(user("hello"), replied, user("and then?")), List.of(), (a, b) -> {}).get(20,
                                        TimeUnit.SECONDS);

        String sent = wire.lastRequest().body().replaceAll("\\s+", "");
        assertTrue(sent.contains("\"signature\":\"sig-abc\""), "the thinking goes back signed: " + sent);
    }

    /** With thinking off, nothing is requested -- the default must not silently pay for reasoning tokens. */
    @Test
    void thinkingIsNotRequestedWhenItIsOff() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        run();

        assertFalse(wire.lastRequest().body().replaceAll("\\s+", "").contains("\"budget_tokens\""),
                                        "a thinking budget must not be sent when thinking is off");
    }

    /**
     * Cache writes and reads are reported on their own fields here, and the whole point of cacheSystemMessages is that
     * they show up: a cache read costs about a tenth of fresh input.
     */
    @Test
    void recordsCacheCreationAndReadTokens() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":12,\"output_tokens\":0,"
                                                                        + "\"cache_creation_input_tokens\":2000,\"cache_read_input_tokens\":800}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                                                                        + "\"usage\":{\"output_tokens\":2}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        StreamResult result = run();

        assertEquals(800, result.usage().cacheReadTokens(), "cache reads must be tracked");
        assertEquals(2000, result.usage().cacheWriteTokens(), "cache writes must be tracked");
    }

    /** The request half: this family authenticates with x-api-key and a version header, not a bearer token. */
    @Test
    void sendsTheAnthropicAuthAndVersionHeaders() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        run();

        var request = wire.lastRequest();
        assertEquals("test-key", request.header("X-api-key"), "this family does not use Authorization: Bearer");
        assertEquals("2023-06-01", request.header("Anthropic-version"), "the version header is required by the API");
        assertTrue(request.body().contains("claude-sonnet-4-20250514"), request.body());
    }

    /**
     * cacheSystemMessages/cacheTools are on so the large static prefix is not re-billed every turn. That only works if
     * the request actually carries cache_control markers, which nothing else checks.
     */
    @Test
    void marksThePromptPrefixForCaching() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));
        Tool tool = Tool.named("read").description("Read a file").stringParam("path", "File to read", true)
                                        .run((args, cwd) -> Tool.ToolResult.success("ok")).toTool();

        service().streamMessages(List.of(new Message.System(UUID.randomUUID(), Instant.now(), "You are pijota."),
                                        user("hello")), List.of(tool), (a, b) -> {}).get(20, TimeUnit.SECONDS);

        String body = wire.lastRequest().body().replaceAll("\\s+", "");
        assertTrue(body.contains("cache_control"), "the cached prefix must be marked, or every turn re-bills it: "
                                        + wire.lastRequest().body());
    }

    /** A provider error must surface as a failure, not as an empty successful turn. */
    @Test
    void anErrorBodyFailsTheTurnRatherThanReturningEmpty() throws Exception {
        wire.replayError(401, "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\","
                                        + "\"message\":\"invalid x-api-key\"}}");

        var failure = assertThrows(Exception.class, this::run, "a 401 must not look like a successful empty turn");
        String text = String.valueOf(failure.getCause() != null
                                        ? failure.getCause().getMessage()
                                        : failure.getMessage());
        assertFalse(text.isBlank(), "the failure must carry something a user can act on");
    }

    /**
     * The same fragmented tool input, watched as it arrives. Text and thinking already streamed to the screen; these
     * deltas were delivered by the provider and dropped, so a write big enough to take minutes showed nothing moving
     * and read as a hang. Replayed from the recorded wire rather than a hand-made callback, so it fails if langchain4j
     * stops delivering them.
     */
    @Test
    void streamingToolArgumentsAreReportedAsTheyArrive() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":20,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":"
                                                                        + "{\"type\":\"tool_use\",\"id\":\"toolu_01\",\"name\":\"write\",\"input\":{}}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\":\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                                                                        + "{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"a.py\\\"}\"}}",
                                        "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                                                                        + "\"usage\":{\"output_tokens\":9}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        var reports = new ArrayList<String>();
        service().streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}, ThinkingLevel.OFF,
                                        (tool, chars) -> reports.add(tool + ":" + chars)).get(20, TimeUnit.SECONDS);

        assertFalse(reports.isEmpty(), "the deltas arrived but nothing was reported");
        assertTrue(reports.stream().allMatch(r -> r.startsWith("write:")), reports.toString());
        // Monotonic: the point of the cue is that the number keeps moving while the model is still producing.
        var counts = reports.stream().map(r -> Integer.parseInt(r.substring(r.indexOf(':') + 1))).toList();
        for (int i = 1; i < counts.size(); i++)
            assertTrue(counts.get(i) > counts.get(i - 1), "progress must grow: " + counts);
    }

    /**
     * The conversation is cached up to its newest turn, so the next request re-reads it at the cache price. Only the
     * system prompt and the tools were marked, and every turn re-billed the whole history at the full input price.
     */
    @Test
    void theNewestTurnIsACacheBreakpoint() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));
        var earlier = new Message.Assistant("an answer", List.of(), null).withSource("anthropic",
                                        "claude-sonnet-4-20250514");

        service().streamMessages(List.of(user("first"), earlier, user("second")), List.of(), (a, b) -> {}).get(20,
                                        TimeUnit.SECONDS);

        String sent = wire.lastRequest().body().replaceAll("\\s+", "");
        assertTrue(sent.contains("{\"type\":\"text\",\"cache_control\":{\"type\":\"ephemeral\"},\"text\":\"second\"}"),
                                        "the newest turn is marked: " + sent);
        assertEquals(1, sent.split("cache_control", -1).length - 1, "and only it: Anthropic allows four breakpoints");
    }

    /**
     * Issue #1, "messages.1.content.0.thinking.signature: Field required", intermittently. Thinking is signed only when
     * its block completes, so an Esc mid-thought left unsigned thinking in the history (as does a session saved before
     * signatures were kept), and Anthropic rejected every request after it. Unsigned thinking cannot be sent back.
     */
    @Test
    void unsignedThinkingIsNotSentBack() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));
        var interrupted = new Message.Assistant("", List.of(), "Let me think about th").withSource("anthropic",
                                        "claude-sonnet-4-20250514");
        var llm = service();
        llm.setThinkingLevel(ThinkingLevel.MEDIUM);

        llm.streamMessages(List.of(user("first"), interrupted, user("never mind, do this")), List.of(), (a, b) -> {})
                                        .get(20, TimeUnit.SECONDS);

        String sent = wire.lastRequest().body().replaceAll("\\s+", "");
        assertFalse(sent.contains("Letmethinkaboutth"), "unsigned thinking stays home: " + sent);
        assertFalse(sent.contains("\"role\":\"assistant\",\"content\":[]"), "and no empty turn is left: " + sent);
    }

    /**
     * A connection that drops mid-answer ends the stream without message_stop. langchain4j reports nothing then, and
     * the turn hung until the stall watchdog minutes later; it is a retryable error at once.
     */
    @Test
    void aStreamThatEndsBeforeMessageStopIsARetryableError() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "content_block_start",
                                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                                        "content_block_delta",
                                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Half an ans\"}}"));

        var thrown = assertThrows(java.util.concurrent.ExecutionException.class, () -> run());

        assertTrue(org.pijota.util.ErrorUtil.isRetryable(thrown), thrown.toString());
        assertTrue(thrown.getCause().getMessage().contains("message_stop"), thrown.getCause().getMessage());
    }

    /**
     * Claude 4.6 and later take adaptive thinking: a budget is a 400 there, so the level goes out as an effort,
     * thinking is shown summarized (not as empty text), and a block replayed into a changed history is dropped, not a
     * 400. Off asks for nothing, as everywhere.
     */
    @Test
    void newerClaudeModelsGetAdaptiveThinkingAndAnEffort() throws Exception {
        for (var level : new ThinkingLevel[] {ThinkingLevel.XHIGH, ThinkingLevel.OFF}) {
            boolean off = level == ThinkingLevel.OFF;
            wire.replaySse(WireFixture.sseNamed("message_start",
                                            "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                            + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                            "message_delta",
                                            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}",
                                            "message_stop", "{\"type\":\"message_stop\"}"));
            var llm = new LlmService("anthropic", "claude-opus-5-5", p -> "test-key", wire.baseUrl(), List.of(), null);
            llm.setThinkingLevel(level);
            llm.streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}).get(20, TimeUnit.SECONDS);

            var sent = Util.MAPPER.readTree(wire.lastRequest().body());
            assertEquals(64_000, sent.at("/max_tokens").asInt(), "no budget to clear: room to think and write a file");
            if (off) {
                // Off (and unset, which arrives as off) asks for nothing: the model's own default effort, not "low".
                assertTrue(sent.at("/thinking").isMissingNode(), sent.toString());
                assertTrue(sent.at("/output_config").isMissingNode(), sent.toString());
                continue;
            }
            assertEquals("adaptive", sent.at("/thinking/type").asText(), sent.toString());
            assertEquals("summarized", sent.at("/thinking/display").asText());
            assertEquals("drop_block", sent.at("/thinking/block_binding/prefix_mismatch_behavior").asText());
            assertTrue(sent.at("/thinking/budget_tokens").isMissingNode(), "a budget is a 400 on these models");
            assertEquals("xhigh", sent.at("/output_config/effort").asText());
            assertTrue(wire.lastRequest().header("anthropic-beta").contains("thinking-binding-controls-2026-08-01"),
                                            "block_binding is a 400 without its beta header");
        }
    }

    /**
     * Which models take a budget is a closed set: the Claude models released before adaptive thinking, and non-Claude.
     */
    @Test
    void onlyClaudeModelsBeforeAdaptiveThinkingKeepABudget() {
        for (String budget : List.of("claude-opus-4-5-20251101", "claude-sonnet-4-5-20250929", "claude-haiku-4-5",
                                        "claude-sonnet-4-20250514", "claude-opus-4-1-20250805",
                                        "claude-3-7-sonnet-latest", "k3-256k", "MiniMax-M2.5"))
            assertFalse(ProviderFactory.AnthropicProvider.adaptiveThinking(budget), budget);
        for (String adaptive : List.of("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-2",
                                        "claude-opus-4-6", "claude-sonnet-4-6", "claude-opus-4-8", "claude-opus-5"))
            assertTrue(ProviderFactory.AnthropicProvider.adaptiveThinking(adaptive), adaptive);
    }

    /**
     * A refusal is an HTTP 200 whose stop reason is "refusal" and whose content is empty. It ended the turn as an empty
     * reply, an answer that said nothing; it fails the turn with the reason instead, and is not retried. The response
     * also carries input_transformations (a thinking block dropped from a changed history), which must not break it.
     */
    @Test
    void aRefusalIsReportedNotAnEmptyAnswer() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"input_transformations\":[{\"type\":\"thinking_dropped\",\"path\":"
                                                                        + "\"messages.1.content.0\",\"reason\":\"prefix_binding_mismatch\"}],"
                                                                        + "\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}",
                                        "message_delta",
                                        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"},\"usage\":{\"output_tokens\":0}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));

        var failure = assertThrows(java.util.concurrent.ExecutionException.class, this::run).getCause();

        assertTrue(failure.getMessage().contains("declined to answer"), failure.getMessage());
        assertFalse(org.pijota.util.ErrorUtil.isRetryable(failure), "the same request is declined the same way");
    }

    /**
     * cache_ttl "1h" keeps the cache across a pause: every breakpoint (system prompt and conversation alike, a 1h entry
     * may not follow a 5m one) carries the hour. Unset, nothing changes: the default five minutes, no ttl sent.
     */
    @Test
    void cacheTtlIsOptInAndCoversEveryBreakpoint() throws Exception {
        try {
            for (String ttl : new String[] {null, "1h"}) {
                ProviderFactory.AnthropicProvider.configureCacheTtl(ttl);
                wire.replaySse(WireFixture.sseNamed("message_start",
                                                "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                                + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                                "message_stop", "{\"type\":\"message_stop\"}"));
                service().streamMessages(List.of(new Message.System("sys"), user("hello")), List.of(), (a, b) -> {})
                                                .get(20, TimeUnit.SECONDS);

                var sent = Util.MAPPER.readTree(wire.lastRequest().body());
                var system = sent.at("/system/0/cache_control");
                var conversation = sent.at("/messages/0/content/0/cache_control");
                assertEquals("ephemeral", system.path("type").asText(), sent.toString());
                assertEquals("ephemeral", conversation.path("type").asText(), sent.toString());
                assertEquals(ttl == null ? "" : "1h", system.path("ttl").asText(), sent.toString());
                assertEquals(ttl == null ? "" : "1h", conversation.path("ttl").asText(), sent.toString());
            }
        } finally {
            ProviderFactory.AnthropicProvider.configureCacheTtl(null);
        }
    }

    /**
     * Kimi Coding always thinks and reads how hard as an effort; it was sent a budget, which changed nothing. Its
     * endpoint accepts output_config.effort (checked live: low gives a shorter think than max).
     */
    @Test
    void kimiCodingIsSentAnEffortNotABudget() throws Exception {
        wire.replaySse(WireFixture.sseNamed("message_start",
                                        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"role\":\"assistant\",\"content\":[],"
                                                                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}",
                                        "message_stop", "{\"type\":\"message_stop\"}"));
        var llm = new LlmService("kimi-coding", "k3.1-pro", p -> "test-key", wire.baseUrl(), List.of(), null);
        llm.setThinkingLevel(ThinkingLevel.MAX);
        llm.streamMessages(List.of(user("hello")), List.of(), (a, b) -> {}).get(20, TimeUnit.SECONDS);

        var sent = Util.MAPPER.readTree(wire.lastRequest().body());
        assertEquals("max", sent.at("/output_config/effort").asText(), sent.toString());
        assertTrue(sent.at("/thinking").isMissingNode(), "no budget: " + sent);
    }
}
