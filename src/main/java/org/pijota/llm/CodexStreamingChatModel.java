package org.pijota.llm;

import org.pijota.config.OAuthTokenStore;
import org.pijota.util.Proxies;
import org.pijota.util.Util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiTokenUsage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

final class CodexStreamingChatModel implements StreamingChatModel {
    private static final String DEFAULT_BASE_URL = "https://chatgpt.com/backend-api";
    /**
     * One id for this process's requests: the backend routes requests sharing it to the same prompt cache, which a
     * conversation whose prefix only grows keeps hitting. Without it every request is a cold start, and on a ChatGPT
     * plan the plan's usage limit pays for re-reading the whole context each time.
     */
    private static final String SESSION_ID = UUID.randomUUID().toString();
    /** GPT-6 models that reject reasoning effort "none": Off leaves the effort to the model's default instead. */
    private static final Set<String> NO_NONE_EFFORT = Set.of("gpt-6-astra", "gpt-6.1-sol", "gpt-6.2-astra",
                                    "gpt-6.2-sol");

    private final HttpClient client;
    private final String baseUrl;
    private final String apiKey;
    private final String modelName;
    private final String providerName;
    private final ThinkingLevel thinkingLevel;

    // Cancellation: the in-flight SSE stream, closed by abort() to unblock the reading virtual thread immediately
    // (langchain4j's StreamingHandle does not reach this custom model, so we cancel it ourselves).
    private final AtomicReference<Closeable> inflight = new AtomicReference<>();
    private volatile boolean aborted;

    CodexStreamingChatModel(String baseUrl, String apiKey, String modelName, String providerName,
                                    ThinkingLevel thinkingLevel) {
        // Connect timeout so an unreachable host fails fast instead of stalling up to the full request timeout.
        this(Proxies.httpClientBuilder().connectTimeout(LlmTimeouts.connect()).build(), baseUrl, apiKey, modelName,
                                        providerName, thinkingLevel);
    }

    /** Test seam: inject the HTTP client so streaming + cancellation can be exercised without a live endpoint. */
    CodexStreamingChatModel(HttpClient client, String baseUrl, String apiKey, String modelName, String providerName,
                                    ThinkingLevel thinkingLevel) {
        this.client = client;
        this.baseUrl = baseUrl != null && !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL;
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.providerName = providerName;
        this.thinkingLevel = thinkingLevel != null ? thinkingLevel : ThinkingLevel.OFF;
    }

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
        aborted = false;
        Thread.startVirtualThread(() -> {
            try {
                var body = requestBody(request);
                var httpRequest = HttpRequest.newBuilder().uri(URI.create(resolveCodexUrl(baseUrl)))
                                                .timeout(LlmTimeouts.request())
                                                .header("Authorization", "Bearer " + apiKey)
                                                .header("chatgpt-account-id", accountId())
                                                .header("originator", "pijota").header("User-Agent", userAgent())
                                                .header("OpenAI-Beta", "responses=experimental")
                                                .header("session-id", SESSION_ID)
                                                .header("x-client-request-id", SESSION_ID)
                                                .header("accept", "text/event-stream")
                                                .header("content-type", "application/json")
                                                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
                var response = client.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
                inflight.set(response.body()); // so abort() can close it and unblock the read
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    String error = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                    throw new IOException("Codex request failed: HTTP " + response.statusCode() + " - " + error);
                }
                streamResponse(response, handler);
            } catch (Throwable e) {
                handler.onError(e);
            } finally {
                inflight.set(null);
            }
        });
    }

    /** Cancel an in-flight stream (ESC / turn abort). Closes the SSE stream so the reading thread stops immediately. */
    void abort() {
        aborted = true;
        var stream = inflight.getAndSet(null);
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // closing solely to interrupt the blocking read; nothing actionable if it fails
            }
        }
    }

    private ObjectNode requestBody(ChatRequest request) {
        return buildRequestBody(request, modelName, thinkingLevel);
    }

    static ObjectNode buildRequestBody(ChatRequest request, String defaultModel, ThinkingLevel level) {
        var body = Util.MAPPER.createObjectNode();
        String model = request.modelName() != null ? request.modelName() : defaultModel;
        body.put("model", model);
        body.put("store", false);
        body.put("stream", true);
        body.put("prompt_cache_key", SESSION_ID);
        body.set("input", inputMessages(request.messages()));
        body.set("text", Util.MAPPER.createObjectNode().put("verbosity", "low"));
        body.set("include", Util.MAPPER.createArrayNode().add("reasoning.encrypted_content"));
        body.put("parallel_tool_calls", true);
        // Off is sent as effort "none": left out, the model reasons at its default effort and "off" still thinks.
        if (level != null && level != ThinkingLevel.OFF)
            body.set("reasoning", Util.MAPPER.createObjectNode().put("effort", codexThinkingLevel(level)).put("summary",
                                            "auto"));
        else if (!NO_NONE_EFFORT.contains(model))
            body.set("reasoning", Util.MAPPER.createObjectNode().put("effort", "none"));
        if (request.toolSpecifications() != null && !request.toolSpecifications().isEmpty()) {
            body.set("tools", tools(request.toolSpecifications()));
            // tool_choice without tools is a contradiction strict validators reject (and a summarization request is
            // always tool-less), so it only rides along when there are tools to choose from.
            body.put("tool_choice", "auto");
        }
        return body;
    }

    static ArrayNode inputMessages(List<ChatMessage> messages) {
        var input = Util.MAPPER.createArrayNode();
        for (var message : messages) {
            // System prompts travel as developer items where they stand, as Codex sends them. The top-level
            // `instructions` field kept only the first, and from GPT-6.2 on the backend places it after the input, so
            // the system prompt was never served from the prompt cache.
            if (message instanceof SystemMessage system) {
                input.add(messageItem("message", "developer", system.text()));
            } else if (message instanceof UserMessage user) {
                input.add(userMessageItem(user));
            } else if (message instanceof AiMessage ai) {
                if (ai.text() != null && !ai.text().isBlank()) {
                    input.add(messageItem("message", "assistant", ai.text()));
                }
                if (ai.toolExecutionRequests() != null) {
                    for (var tool : ai.toolExecutionRequests()) {
                        var item = Util.MAPPER.createObjectNode();
                        item.put("type", "function_call");
                        item.put("call_id", tool.id());
                        item.put("name", tool.name());
                        item.put("arguments", tool.arguments() != null ? tool.arguments() : "{}");
                        input.add(item);
                    }
                }
            } else if (message instanceof ToolExecutionResultMessage toolResult) {
                var item = Util.MAPPER.createObjectNode();
                item.put("type", "function_call_output");
                item.put("call_id", toolResult.id());
                item.put("output", toolResult.text() != null ? toolResult.text() : "");
                input.add(item);
            }
        }
        return input;
    }

    // A user message is a Responses-API content array of typed parts. Images MUST be their own "input_image" part
    // (a data URI / URL). The old code stringified every part into one "input_text", so an attached image reached the
    // model as raw base64 text it can't read (it echoed base64 garbage). Text parts stay "input_text".
    static ObjectNode userMessageItem(UserMessage user) {
        var item = Util.MAPPER.createObjectNode();
        item.put("type", "message");
        item.put("role", "user");
        var content = Util.MAPPER.createArrayNode();
        for (var part : user.contents()) {
            if (part instanceof ImageContent image)
                content.add(Util.MAPPER.createObjectNode().put("type", "input_image").put("image_url",
                                                imageUrl(image)));
            else if (part instanceof TextContent text)
                content.add(Util.MAPPER.createObjectNode().put("type", "input_text").put("text", text.text()));
            else // audio/pdf/video have no Responses-API form here, best-effort text so the turn still goes through
                content.add(Util.MAPPER.createObjectNode().put("type", "input_text").put("text", String.valueOf(part)));
        }
        if (content.isEmpty())
            content.add(Util.MAPPER.createObjectNode().put("type", "input_text").put("text", ""));
        item.set("content", content);
        return item;
    }

    static String imageUrl(ImageContent image) {
        var img = image.image();
        if (img.url() != null)
            return img.url().toString();
        return "data:" + img.mimeType() + ";base64," + img.base64Data();
    }

    static ObjectNode messageItem(String type, String role, String text) {
        var item = Util.MAPPER.createObjectNode();
        item.put("type", type);
        item.put("role", role);
        item.set("content", Util.MAPPER.createArrayNode().add(Util.MAPPER.createObjectNode()
                                        .put("type", role.equals("assistant") ? "output_text" : "input_text")
                                        .put("text", text != null ? text : "")));
        return item;
    }

    static ArrayNode tools(List<ToolSpecification> specs) {
        var tools = Util.MAPPER.createArrayNode();
        for (var spec : specs) {
            var tool = Util.MAPPER.createObjectNode();
            tool.put("type", "function");
            tool.put("name", spec.name());
            if (spec.description() != null)
                tool.put("description", spec.description());
            try {
                JsonNode json = Util.MAPPER.readTree(spec.toJson());
                if (json.has("parameters"))
                    tool.set("parameters", json.get("parameters"));
            } catch (Exception ignored) {}
            tools.add(tool);
        }
        return tools;
    }

    private void streamResponse(HttpResponse<InputStream> response, StreamingChatResponseHandler handler)
                                    throws IOException {
        var text = new StringBuilder();
        var toolCalls = new ArrayList<ToolExecutionRequest>();
        var seenToolCalls = new HashSet<String>();
        var end = new AtomicReference<JsonNode>();
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while (end.get() == null && (line = reader.readLine()) != null) {
                if (aborted)
                    break; // turn was cancelled, stop consuming the stream
                if (!line.startsWith("data:"))
                    continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || data.equals("[DONE]"))
                    continue;
                String delta = processSseLine(data, text, toolCalls, seenToolCalls, end::set, thinking -> handler
                                                .onPartialThinking(new PartialThinking(thinking), null));
                if (delta != null) {
                    handler.onPartialResponse(new PartialResponse(text.toString()), null);
                }
            }
        }
        // A connection that drops mid-answer reaches EOF like one that finished. Only the terminal event says the
        // answer is whole; without it the half-answer is an error (a retryable one), not a turn that ended early.
        if (end.get() == null && !aborted)
            throw new IOException("Codex stream ended without a stop reason");
        var ai = toolCalls.isEmpty() ? AiMessage.from(text.toString()) : AiMessage.from(text.toString(), toolCalls);
        // An empty TokenUsage was sent here unconditionally, so every Codex turn reported zero tokens: --token-speed
        // divides counts by elapsed time and could only ever print "pp 0 · tg 0.0", and the cache and reasoning
        // counters this provider does report were thrown away with them.
        var reported = usageOf(end.get());
        var builder = ChatResponse.builder().aiMessage(ai).tokenUsage(reported != null ? reported : new TokenUsage());
        if (end.get() != null && "max_output_tokens"
                                        .equals(end.get().path("incomplete_details").path("reason").asText()))
            builder.finishReason(FinishReason.LENGTH); // a cut-off answer, which a summary must not be taken for
        handler.onCompleteResponse(builder.build());
    }

    /**
     * Folds one SSE event into the answer so far, returning the text delta it carried, if any. The terminal event
     * ({@code response.completed}, or {@code .done} / {@code .incomplete}) hands its response object to {@code onEnd};
     * a failure ({@code response.failed}, or a bare {@code error} such as a usage limit) is thrown. Reasoning summaries
     * go to {@code onThinking}: besides showing what the model is weighing, they are the only sign of life a long
     * reasoning phase gives, and a stream with no sign of life is abandoned as stalled.
     */
    static String processSseLine(String data, StringBuilder text, List<ToolExecutionRequest> toolCalls,
                                    HashSet<String> seenToolCalls, Consumer<JsonNode> onEnd,
                                    Consumer<String> onThinking) throws IOException {
        JsonNode event = Util.MAPPER.readTree(data);
        String type = event.has("type") ? event.get("type").asText() : "";
        if (type.equals("response.output_text.delta") && event.has("delta")) {
            String delta = event.get("delta").asText();
            text.append(delta);
            return delta;
        } else if (type.equals("response.reasoning_summary_text.delta") && event.has("delta")) {
            onThinking.accept(event.get("delta").asText());
        } else if (type.equals("response.reasoning_summary_part.done")) {
            onThinking.accept("\n\n"); // summary parts are separate paragraphs
        } else if (type.equals("response.output_item.done") && event.has("item")) {
            addToolCall(event.get("item"), toolCalls, seenToolCalls);
        } else if (type.equals("response.completed") || type.equals("response.done")
                                        || type.equals("response.incomplete")) {
            var response = event.path("response");
            collectCompleted(response, toolCalls, seenToolCalls);
            onEnd.accept(response);
        } else if (type.equals("response.failed") || type.equals("error")) {
            throw new IOException(event.toString());
        }
        return null;
    }

    /**
     * The token counts the Responses API puts on {@code response.completed}.
     *
     * <p>
     * Built as an {@link OpenAiTokenUsage} rather than a bare one because the details are the interesting part here:
     * this provider bills nothing per token but does report how much of the prompt was served from cache and how many
     * of the output tokens were reasoning, and the usage conversion downstream already reads both from exactly this
     * type. Absent or malformed usage returns null, which leaves the turn reporting nothing rather than zero.
     */
    static TokenUsage usageOf(JsonNode response) {
        var u = response != null ? response.get("usage") : null;
        if (u == null || !u.isObject())
            return null;
        var builder = OpenAiTokenUsage.builder().inputTokenCount(u.path("input_tokens").asInt(0))
                                        .outputTokenCount(u.path("output_tokens").asInt(0))
                                        .totalTokenCount(u.path("total_tokens").asInt(0));
        var cached = u.path("input_tokens_details").path("cached_tokens");
        if (cached.isNumber())
            builder.inputTokensDetails(OpenAiTokenUsage.InputTokensDetails.builder().cachedTokens(cached.asInt())
                                            .build());
        var reasoning = u.path("output_tokens_details").path("reasoning_tokens");
        if (reasoning.isNumber())
            builder.outputTokensDetails(OpenAiTokenUsage.OutputTokensDetails.builder()
                                            .reasoningTokens(reasoning.asInt()).build());
        return builder.build();
    }

    static void collectCompleted(JsonNode response, List<ToolExecutionRequest> toolCalls,
                                    HashSet<String> seenToolCalls) {
        var output = response.get("output");
        if (output == null || !output.isArray())
            return;
        for (var item : output)
            addToolCall(item, toolCalls, seenToolCalls);
    }

    static void addToolCall(JsonNode item, List<ToolExecutionRequest> toolCalls, HashSet<String> seenToolCalls) {
        if (item == null || !"function_call".equals(item.path("type").asText()))
            return;
        String callId = item.path("call_id").asText(item.path("id").asText());
        String name = item.path("name").asText();
        if (callId.isBlank() || name.isBlank())
            return;
        if (!seenToolCalls.add(callId))
            return;
        toolCalls.add(ToolExecutionRequest.builder().id(callId).name(name)
                                        .arguments(item.path("arguments").asText("{}")).build());
    }

    private String accountId() {
        String fromStore = new OAuthTokenStore().getAccountId(providerName);
        if (fromStore != null && !fromStore.isBlank())
            return fromStore;
        String fromToken = extractAccountId(apiKey);
        if (fromToken != null && !fromToken.isBlank())
            return fromToken;
        throw new IllegalStateException("missing ChatGPT account id for " + providerName);
    }

    static String extractAccountId(String token) {
        try {
            var parts = token.split("\\.");
            if (parts.length != 3)
                return null;
            // Parse via String, not byte[]: Jackson's byte[] encoding-detection path returns null/throws under a
            // native image (Jackson is initialized at build time), whereas the char-based readTree(String) works.
            String json = new String(Base64.getUrlDecoder().decode(padBase64(parts[1])), StandardCharsets.UTF_8);
            var node = Util.MAPPER.readTree(json);
            var auth = node.get("https://api.openai.com/auth");
            return auth != null && auth.has("chatgpt_account_id") ? auth.get("chatgpt_account_id").asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String padBase64(String value) {
        int pad = (4 - value.length() % 4) % 4;
        return value + "=".repeat(pad);
    }

    static String resolveCodexUrl(String baseUrl) {
        String normalized = (baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl).replaceAll("/+$", "");
        if (normalized.endsWith("/codex/responses"))
            return normalized;
        if (normalized.endsWith("/codex"))
            return normalized + "/responses";
        return normalized + "/codex/responses";
    }

    static String codexThinkingLevel(ThinkingLevel thinkingLevel) {
        if (thinkingLevel == null)
            return "none";
        return switch (thinkingLevel) {
            case MINIMAL -> "low";
            case LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH -> "high";
            case XHIGH -> "xhigh";
            case MAX -> "max";
            case OFF -> "none";
        };
    }

    static String userAgent() {
        return "pijota (" + System.getProperty("os.name") + "; " + System.getProperty("os.arch") + ")";
    }
}
