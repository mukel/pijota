package org.pijota.llm;

import org.pijota.config.ProviderCatalog;
import org.pijota.util.Proxies;

import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GoogleAiGeminiStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Builds the client for a provider family.
 *
 * <p>
 * Three wire formats cover every provider pijota speaks to: OpenAI-compatible, Google and Anthropic. A new provider is
 * usually a catalog entry naming one of these, not new code.
 */
public interface ProviderFactory {

    StreamingChatModel create(String baseUrl, String apiKey, String modelName, String providerName,
                                    ThinkingLevel thinkingLevel);

    default boolean supports(String provider) {
        return false;
    }

    /**
     * A langchain4j HTTP client builder that routes through the configured proxy, or {@code null} when no proxy is set
     * (leaving langchain4j's default client). Explicitly instantiating the JDK builder also avoids a ServiceLoader
     * lookup that would need extra native-image metadata.
     */
    static HttpClientBuilder proxiedClientBuilder() {
        var selector = Proxies.selector();
        return selector == null
                                        ? null
                                        : new JdkHttpClientBuilder().httpClientBuilder(
                                                                        HttpClient.newBuilder().proxy(selector));
    }

    /**
     * The HTTP client an Anthropic-shaped model streams through: the proxied one if a proxy is set, and in either case
     * one that reports a stream which closed before {@code message_stop}. langchain4j's Anthropic client says nothing
     * then -- no completion, no error -- so a dropped connection hung the turn until the stall watchdog fired minutes
     * later. Reported on every close: after a normal finish the stream has settled and the report is ignored.
     */
    static HttpClientBuilder anthropicClientBuilder() {
        var base = proxiedClientBuilder();
        return new StreamEndReporting(base != null ? base : new JdkHttpClientBuilder());
    }

    record StreamEndReporting(HttpClientBuilder delegate) implements HttpClientBuilder {
        @Override
        public Duration connectTimeout() {
            return delegate.connectTimeout();
        }

        @Override
        public HttpClientBuilder connectTimeout(Duration timeout) {
            delegate.connectTimeout(timeout);
            return this;
        }

        @Override
        public Duration readTimeout() {
            return delegate.readTimeout();
        }

        @Override
        public HttpClientBuilder readTimeout(Duration timeout) {
            delegate.readTimeout(timeout);
            return this;
        }

        @Override
        public dev.langchain4j.http.client.HttpClient build() {
            var client = delegate.build();
            return new dev.langchain4j.http.client.HttpClient() {
                @Override
                public SuccessfulHttpResponse execute(HttpRequest request) {
                    return client.execute(request);
                }

                @Override
                public void execute(HttpRequest request, ServerSentEventParser parser,
                                                ServerSentEventListener listener) {
                    client.execute(request, parser, new ServerSentEventListener() {
                        @Override
                        public void onOpen(SuccessfulHttpResponse response) {
                            listener.onOpen(response);
                        }

                        @Override
                        public void onEvent(ServerSentEvent event) {
                            listener.onEvent(event);
                        }

                        @Override
                        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                            listener.onEvent(event, context);
                        }

                        @Override
                        public void onError(Throwable error) {
                            listener.onError(error);
                        }

                        @Override
                        public void onClose() {
                            listener.onClose();
                            listener.onError(new IOException("Anthropic stream ended before message_stop"));
                        }
                    });
                }
            };
        }
    }

    /** Point a langchain4j model builder's {@code httpClientBuilder} at the configured proxy, if one is set. */
    private static void applyProxy(Consumer<HttpClientBuilder> httpClientBuilder) {
        var proxy = proxiedClientBuilder();
        if (proxy != null)
            httpClientBuilder.accept(proxy);
    }

    /**
     * Extra OpenAI request-body params some compatible runtimes need to toggle reasoning (llama.cpp / vLLM / Qwen chat
     * templates), selected by the provider's declared {@code thinkingFormat}. Standard OpenAI providers declare none
     * and get an empty map.
     */
    static Map<String, Object> thinkingParameters(String thinkingFormat, ThinkingLevel level) {
        if (thinkingFormat == null)
            return Map.of();
        boolean enabled = level != null && level != ThinkingLevel.OFF;
        return switch (thinkingFormat) {
            case "qwen" -> Map.of("enable_thinking", enabled);
            case "qwen-chat-template" ->
                Map.of("enable_thinking", enabled, "chat_template_kwargs", Map.of("enable_thinking", enabled));
            // DeepSeek V4: a switch, and an effort while on. Its API lists low/high/max and accepts every level.
            case "deepseek" -> enabled
                                            ? Map.of("thinking", Map.of("type", "enabled"), "reasoning_effort",
                                                                            level.effort())
                                            : Map.of("thinking", Map.of("type", "disabled"));
            default -> Map.of();
        };
    }

    record OpenAiCompatible() implements ProviderFactory {
        @Override
        public StreamingChatModel create(String baseUrl, String apiKey, String modelName, String providerName,
                                        ThinkingLevel thinkingLevel) {
            if ("openai-codex".equals(providerName)) {
                return new CodexStreamingChatModel(baseUrl, apiKey, modelName, providerName, thinkingLevel);
            }
            boolean thinkingOn = thinkingLevel != null && thinkingLevel != ThinkingLevel.OFF;
            var builder = OpenAiStreamingChatModel.builder().baseUrl(baseUrl).apiKey(apiKey).modelName(modelName)
                                            .timeout(LlmTimeouts.request(modelName));
            applyProxy(builder::httpClientBuilder);
            if (thinkingOn)
                builder.returnThinking(true);
            var thinkingParams = thinkingParameters(ProviderCatalog.thinkingFormat(providerName), thinkingLevel);
            if (!thinkingParams.isEmpty())
                builder.customParameters(thinkingParams);
            return builder.build();
        }

        @Override
        public boolean supports(String p) {
            String apiType = ProviderCatalog.apiType(p);
            return apiType == null || "openai".equals(apiType);
        }
    }

    record GoogleProvider() implements ProviderFactory {
        @Override
        public StreamingChatModel create(String baseUrl, String apiKey, String modelName, String providerName,
                                        ThinkingLevel thinkingLevel) {
            var builder = GoogleAiGeminiStreamingChatModel.builder().apiKey(apiKey).modelName(modelName)
                                            .timeout(LlmTimeouts.request(modelName))
                                            // Gemini 3 signs its reasoning and rejects a function call replayed
                                            // without that signature; langchain4j only attaches it, and the thinking,
                                            // when told to send thinking back.
                                            .returnThinking(true).sendThinking(true);
            if (baseUrl != null && !baseUrl.isBlank())
                builder.baseUrl(baseUrl);
            applyProxy(builder::httpClientBuilder);
            // Off leaves the model at its default: Gemini's Pro models cannot turn thinking off, and reject a budget of
            // zero. Any other level asks for that much, shown as thinking.
            if (thinkingLevel != null && thinkingLevel != ThinkingLevel.OFF) {
                var thinking = GeminiThinkingConfig.builder().includeThoughts(true);
                if (thinkingLevels(modelName))
                    thinking.thinkingLevel(geminiLevel(thinkingLevel));
                else // within the smallest model ceiling
                    thinking.thinkingBudget(Math.min(thinkingLevel.budgetTokens(), 24_576));
                builder.thinkingConfig(thinking.build());
            }
            return builder.build();
        }

        /**
         * Gemini 3 and later take a thinking level rather than a token budget; the models before levels are a closed
         * set (1.x, 2.x), so a new Gemini gets levels without being listed.
         */
        static boolean thinkingLevels(String model) {
            return model != null && model.startsWith("gemini-") && !model.matches("gemini-[12][.-].*");
        }

        /**
         * Every Gemini that takes levels takes low to high; xhigh exists on only some, so the top levels ask for high.
         */
        static String geminiLevel(ThinkingLevel level) {
            String effort = level.effort();
            return "xhigh".equals(effort) || "max".equals(effort) ? "high" : effort;
        }

        @Override
        public boolean supports(String p) {
            String apiType = ProviderCatalog.apiType(p);
            return apiType == null ? "google".equals(p) : "google".equals(apiType);
        }
    }

    /**
     * The output ceiling for an Anthropic-shaped request, which the wire format requires and does not default.
     *
     * <p>
     * It was pinned at 4096, low enough that writing a page of HTML ran out of room mid-tool-call. That truncation is
     * not a graceful stop: the arguments arrive as unterminated JSON, the tool reports its fields missing, and the
     * malformed call then sits in the history poisoning every later request. Providers on this wire format include
     * {@code kimi-coding}, which is the default, so the default configuration was the one that hit it.
     *
     * <p>
     * The ceiling has to clear the thinking budget too, or the request is rejected outright: reasoning is drawn from
     * the same allowance, and at {@code --thinking max} that budget alone is 65536.
     */
    static int maxOutputTokens(ThinkingLevel thinkingLevel) {
        int thinking = thinkingLevel == null ? 0 : thinkingLevel.budgetTokens();
        // Enough for a real file in one call, and every model on this wire format in the catalogue accepts it.
        return Math.max(32_768, thinking + 8192);
    }

    record AnthropicProvider() implements ProviderFactory {
        private static volatile String cacheTtl;

        /**
         * Settings' {@code cache_ttl}: {@code "1h"} keeps Claude's prompt cache for an hour instead of five minutes, so
         * a reply after a pause reads the conversation from the cache instead of paying for all of it again. Opt-in: a
         * cache write then costs 2x the input price instead of 1.25x, which pays off only if pauses of 5-60 minutes are
         * common. Anything else is the default. Set at startup, before any model is built.
         */
        public static void configureCacheTtl(String ttl) {
            cacheTtl = "1h".equals(ttl) ? "1h" : null;
        }

        @Override
        public StreamingChatModel create(String baseUrl, String apiKey, String modelName, String providerName,
                                        ThinkingLevel thinkingLevel) {
            boolean adaptive = adaptiveThinking(modelName);
            // The large static prefix (system prompt, tool schemas) is cached, read back every turn at about a tenth of
            // the input price. Other providers cache it on their own. Adaptive thinking has no budget to clear; its
            // ceiling is room for deep thinking plus a real file.
            var builder = AnthropicStreamingChatModel.builder().baseUrl(baseUrl).apiKey(apiKey).modelName(modelName)
                                            .version("2023-06-01")
                                            .maxTokens(adaptive ? 64_000 : maxOutputTokens(thinkingLevel))
                                            .timeout(LlmTimeouts.request(modelName))
                                            .customHeaders(ProviderCatalog.headers(providerName))
                                            .cacheSystemMessages(true).cacheTools(true).cacheTtl(cacheTtl);
            builder.httpClientBuilder(anthropicClientBuilder());
            // Off asks for nothing, as on every provider: the model's default, which on the newest models is to think
            // anyway (they cannot turn it off). That thinking is not returned, so none is replayed into a history it
            // was not written for. Unset arrives as off, so a run nobody configured gets the model's own default.
            if (thinkingLevel == null || thinkingLevel == ThinkingLevel.OFF)
                return builder.build();
            // returnThinking defaults to false, so without it the turn is billed for reasoning tokens and the thinking
            // is discarded before it reaches the handler: no thinking block in the TUI, while /usage counts the tokens.
            builder.returnThinking(true);
            if (adaptive)
                builder.sendThinking(true).beta("thinking-binding-controls-2026-08-01")
                                                .customParameters(adaptiveThinkingParameters(thinkingLevel));
            // Kimi Coding: always thinks, and takes how hard as an effort; a budget is not something it reads.
            else if ("effort".equals(ProviderCatalog.thinkingFormat(providerName)))
                builder.customParameters(Map.of("output_config", Map.of("effort", thinkingLevel.effort())));
            else
                builder.thinkingType("enabled").thinkingBudgetTokens(thinkingLevel.budgetTokens());
            return builder.build();
        }

        /**
         * Claude models that take adaptive thinking: every one but those released before it, a closed set. They reject
         * a thinking budget (a 400 from 4.7 on), and the level becomes {@code output_config.effort} instead. Other
         * models on this wire format (Kimi, MiniMax) keep the budget, as do pre-4.6 Claude ids.
         */
        static boolean adaptiveThinking(String model) {
            return model != null && model.startsWith("claude-") && !BUDGET_THINKING.matcher(model).lookingAt();
        }

        private static final Pattern BUDGET_THINKING = Pattern.compile(
                                        "claude-(3|instant|(opus|sonnet|haiku)-4-(0|1|5)(-|$)|(opus|sonnet)-4-20)");

        /**
         * The request fields langchain4j has no setter for. Thinking is shown summarized: by default these models
         * stream it as empty text, a long silence before the answer. And a thinking block replayed into a history that
         * changed since it was written (compaction, a model switch, a request-only note) is dropped rather than failing
         * the request with a 400 that repeats on every retry: the model answers that turn without the old reasoning.
         */
        static Map<String, Object> adaptiveThinkingParameters(ThinkingLevel level) {
            return Map.of("thinking", Map.of("type", "adaptive", "display", "summarized", "block_binding",
                                            Map.of("prefix_mismatch_behavior", "drop_block")), "output_config",
                                            Map.of("effort", level.effort()));
        }

        @Override
        public boolean supports(String p) {
            return "anthropic".equals(ProviderCatalog.apiType(p));
        }
    }

    static ProviderFactory resolve(String provider, List<ProviderFactory> customProviders) {
        for (var p : customProviders) {
            if (p.supports(provider))
                return p;
        }
        for (var p : builtins()) {
            if (p.supports(provider))
                return p;
        }
        throw new IllegalArgumentException("No LangChain4j provider for " + provider);
    }

    private static List<ProviderFactory> builtins() {
        var list = new ArrayList<ProviderFactory>();
        list.add(new OpenAiCompatible());
        try {
            list.add(new GoogleProvider());
        } catch (NoClassDefFoundError ignored) {}
        try {
            list.add(new AnthropicProvider());
        } catch (NoClassDefFoundError ignored) {}
        return list;
    }
}
