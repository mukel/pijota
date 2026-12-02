package org.pijota.llm;

import org.pijota.config.ProviderCatalog;
import org.pijota.messages.Message;
import org.pijota.messages.ToolCall;
import org.pijota.messages.Usage;
import org.pijota.tools.Tool;
import org.pijota.tools.ToolManifest;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.googleai.GoogleAiGeminiTokenUsage;
import dev.langchain4j.model.openai.OpenAiTokenUsage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

public final class LlmService implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(LlmService.class);

    private final ConcurrentHashMap<ModelCacheKey, StreamingChatModel> modelCache = new ConcurrentHashMap<>();
    private final List<ProviderFactory> customProviders;
    private final UsageTracker usage;

    private volatile String providerName;
    private volatile String modelName;
    private final Function<String, String> apiKeyResolver;
    private volatile String lastResolvedKey;
    private final String customBaseUrl;
    private volatile ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
    private volatile BiConsumer<String, String> modelChangeCallback;

    // A single cancel hook for the in-flight stream; abort() runs it. langchain4j models register their
    // StreamingHandle::cancel once streaming starts; the custom Codex model registers its own abort() up front.
    private final AtomicReference<Runnable> activeCancel = new AtomicReference<>();
    private volatile CompletableFuture<StreamResult> summaryStream; // the summary in flight, for abort()
    private volatile LlmClient.RequestSpeed lastRequestSpeed;

    @Override
    public LlmClient.RequestSpeed lastRequestSpeed() {
        return lastRequestSpeed;
    }

    private record ModelCacheKey(String provider, String model, String apiKey, ThinkingLevel thinkingLevel) {
    }

    private static String defaultProvider(String apiKey) {
        if (apiKey != null) {
            if (apiKey.startsWith("sk-ant"))
                return "anthropic";
            if (apiKey.startsWith("sk-"))
                return "openai";
        }
        if (System.getenv("ANTHROPIC_API_KEY") != null)
            return "anthropic";
        if (System.getenv("OPENAI_API_KEY") != null)
            return "openai";
        if (System.getenv("GEMINI_API_KEY") != null)
            return "google";
        return "openai";
    }

    public LlmService(String provider, String modelName, Function<String, String> apiKeyResolver) {
        this(provider, modelName, apiKeyResolver, null, List.of(), null);
    }

    /**
     * Primary constructor with a dynamic API key resolver. The resolver is called before each LLM request with the
     * current provider name, enabling transparent OAuth token refresh mid-session.
     */
    public LlmService(String provider, String modelName, Function<String, String> apiKeyResolver, String customBaseUrl,
                                    List<ProviderFactory> customProviders, Double budgetLimit) {
        String initialProvider = provider != null
                                        ? provider
                                        : defaultProvider(apiKeyResolver != null ? apiKeyResolver.apply(null) : null);
        var providerModel = ModelRegistry.resolveProviderModel(initialProvider, modelName, null);
        this.providerName = providerModel.provider();
        this.modelName = providerModel.model();
        this.apiKeyResolver = apiKeyResolver != null ? apiKeyResolver : p -> "";
        String initialKey = this.apiKeyResolver.apply(this.providerName);
        this.lastResolvedKey = initialKey != null ? initialKey : "";
        this.customBaseUrl = customBaseUrl;
        this.customProviders = customProviders;
        this.usage = new UsageTracker(budgetLimit);
    }

    public UsageTracker usage() {
        return usage;
    }

    public long totalInputTokens() {
        return usage.totalInputTokens();
    }

    @Override
    public long lastContextTokens() {
        return usage.lastContextTokens();
    }

    public long totalOutputTokens() {
        return usage.totalOutputTokens();
    }

    @Override
    public long totalCacheReadTokens() {
        return usage.totalCacheReadTokens();
    }

    @Override
    public long totalCacheWriteTokens() {
        return usage.totalCacheWriteTokens();
    }

    @Override
    public long totalReasoningTokens() {
        return usage.totalReasoningTokens();
    }

    @Override
    public double totalCost() {
        return usage.totalCost();
    }

    @Override
    public Double costBudget() {
        return usage.budgetLimit();
    }

    @Override
    public boolean hasUnpricedUsage() {
        return usage.hasUnpricedUsage();
    }

    public CompletableFuture<StreamResult> streamMessages(List<Message> messages, List<Tool> tools,
                                    BiConsumer<String, String> onPartial) {
        return streamMessages(messages, tools, onPartial, thinkingLevel);
    }

    @Override
    public CompletableFuture<StreamResult> streamMessages(List<Message> messages, List<Tool> tools,
                                    BiConsumer<String, String> onPartial, ThinkingLevel thinking) {
        return streamMessages(messages, tools, onPartial, thinking, (name, chars) -> {});
    }

    @Override
    public CompletableFuture<StreamResult> streamMessages(List<Message> messages, List<Tool> tools,
                                    BiConsumer<String, String> onPartial, ThinkingLevel thinking,
                                    BiConsumer<String, Integer> onToolCallProgress) {
        if (usage.overBudget()) {
            var r = new StreamResult();
            r.setContent("[Budget limit exceeded]");
            return CompletableFuture.completedFuture(r);
        }
        resolveCurrentApiKey();
        var adapted = MessageTransformer.transform(messages, providerName, modelName);
        var specs = tools.stream().sorted(Comparator.comparing(Tool::name)).map(t -> ToolSpecification.builder()
                                        .name(t.name()).description(t.description())
                                        .parameters(ToolSchema.objectFromMap(ToolManifest.canonicalSchema(t.schema())))
                                        .build()).toList();
        return streamLangChain4j(lc4jModel(thinking), adapted, specs, onPartial, activeCancel, onToolCallProgress);
    }

    private CompletableFuture<StreamResult> streamLangChain4j(StreamingChatModel model, List<Message> messages,
                                    List<ToolSpecification> tools, BiConsumer<String, String> onPartial,
                                    AtomicReference<Runnable> cancelRef,
                                    BiConsumer<String, Integer> onToolCallProgress) {
        // The custom Codex model runs its own virtual-thread SSE loop that langchain4j's StreamingHandle never reaches,
        // so register its abort() up front; langchain4j models register their handle's cancel once streaming starts.
        if (cancelRef != null)
            cancelRef.set(model instanceof CodexStreamingChatModel c ? c::abort : null);
        log.debug("LLM request → {}/{} · {} message(s) · {} tool(s)", providerName, modelName, messages.size(),
                                        tools == null ? 0 : tools.size());
        var future = new CompletableFuture<StreamResult>();
        var result = new StreamResult();
        var settled = new AtomicBoolean(false);
        // Per tool call in this stream: arguments stream as deltas, and only the running total is worth showing.
        var toolCallChars = new ConcurrentHashMap<Integer, Integer>();
        // One watchdog, and it bounds silence, not length: if the provider stalls (no HTTP-level timeout fires), fail
        // with a retryable timeout so AgentLoop retries, never silently returning a truncated response as a successful
        // turn. A stream that keeps producing may take as long as it needs -- a 32k-token write runs for minutes, and a
        // cap on the total killed it at the same point on every retry. Before the first chunk the allowance is the
        // shorter first-token deadline: a stalled prefill has produced nothing, so asking again on a fresh connection
        // loses nothing, and waiting the full allowance spends minutes per attempt discovering the same silence.
        var lastChunkNanos = new AtomicLong(); // 0 until the first chunk of any kind
        long startNanos = System.nanoTime();
        long firstTokenAllowance = LlmTimeouts.firstToken(modelName).toNanos();
        long streamAllowance = LlmTimeouts.request(modelName).toNanos();
        var watchdog = new Runnable() {
            @Override
            public void run() {
                if (future.isDone())
                    return;
                long last = lastChunkNanos.get();
                long allowance = last == 0 ? firstTokenAllowance : streamAllowance;
                long idle = System.nanoTime() - (last == 0 ? startNanos : last);
                if (idle < allowance) {
                    CompletableFuture.delayedExecutor(allowance - idle, TimeUnit.NANOSECONDS).execute(this);
                    return;
                }
                if (!settled.compareAndSet(false, true))
                    return;
                String silence = (last == 0 ? "no response from " : "the stream from ") + providerName + "/" + modelName
                                                + (last == 0 ? " within " : " went quiet for ")
                                                + TimeUnit.NANOSECONDS.toSeconds(allowance) + "s";
                log.warn("{}; abandoning and retrying", silence);
                // Settle first: this runs on a timer, where a cancel that throws vanishes and would leave the turn
                // waiting forever on a stream nobody is reading.
                future.completeExceptionally(new TimeoutException(silence));
                Runnable cancel = cancelRef != null ? cancelRef.get() : null;
                try {
                    if (cancel != null)
                        cancel.run(); // stop the abandoned stream so it can't keep consuming in the background
                } catch (RuntimeException e) {
                    log.debug("cancelling the abandoned stream failed", e);
                }
            }
        };
        CompletableFuture.delayedExecutor(firstTokenAllowance, TimeUnit.NANOSECONDS).execute(watchdog);

        // Gate attachments to the active model's accepted modalities (unsupported media is dropped with a note), so we
        // never send an image/PDF/audio/video to a model that can't read it; langchain4j maps the rest natively.
        var chatMessages = MessageConverter.toLangChain4j(messages,
                                        ModelRegistry.inputModalities(providerName, modelName));
        if ("anthropic".equals(ProviderCatalog.apiType(providerName)))
            chatMessages = MessageConverter.withCacheBreakpoint(chatMessages);
        var requestBuilder = ChatRequest.builder().messages(chatMessages);
        if (tools != null && !tools.isEmpty())
            requestBuilder.toolSpecifications(tools);

        model.chat(requestBuilder.build(), new StreamingChatResponseHandler() {
            private final StringBuilder thinkingBuf = new StringBuilder();
            private final long streamStartNanos = System.nanoTime();
            private long firstTokenNanos = 0; // time-to-first-token: marks the end of prefill / start of decode

            private void markFirstToken() {
                long now = System.nanoTime();
                if (firstTokenNanos == 0)
                    firstTokenNanos = now;
                lastChunkNanos.set(now); // whatever arrived, the stream is alive: the watchdog's clock restarts
            }

            @Override
            public void onPartialResponse(String t) {
                markFirstToken();
                applyPartialContent(result, t);
                onPartial.accept(result.content(), thinkingBuf.toString());
            }

            @Override
            public void onPartialResponse(PartialResponse pr, PartialResponseContext ctx) {
                if (ctx != null && ctx.streamingHandle() != null && cancelRef != null)
                    cancelRef.set(ctx.streamingHandle()::cancel);
                String t = pr.text();
                if (t != null) {
                    markFirstToken();
                    applyPartialContent(result, t);
                    onPartial.accept(result.content(), thinkingBuf.toString());
                }
            }

            /**
             * Tool-call arguments arrive in deltas like everything else, and were the one kind that reached nobody. A
             * `write` big enough to take minutes left the status line reading "waiting for model" the whole time.
             */
            @Override
            public void onPartialToolCall(PartialToolCall ptc) {
                markFirstToken();
                if (ptc == null)
                    return;
                String delta = ptc.partialArguments();
                int soFar = toolCallChars.merge(ptc.index(), delta == null ? 0 : delta.length(), Integer::sum);
                onToolCallProgress.accept(ptc.name(), soFar);
            }

            @Override
            public void onPartialThinking(PartialThinking pt, PartialThinkingContext ctx) {
                if (ctx != null && ctx.streamingHandle() != null && cancelRef != null)
                    cancelRef.set(ctx.streamingHandle()::cancel);
                String ptText = pt.text();
                if (ptText != null) {
                    markFirstToken();
                    thinkingBuf.append(ptText); // guard the append too; a null delta must not add the literal "null"
                }
                onPartial.accept(result.content(), thinkingBuf.toString());
            }

            @Override
            public void onCompleteResponse(ChatResponse r) {
                if (!settled.compareAndSet(false, true))
                    return; // the safety-net timeout already settled this stream
                var ai = r.aiMessage();
                if (ai != null) {
                    if (ai.text() != null && !ai.text().isEmpty())
                        result.setContent(ai.text());
                    if (ai.thinking() != null && !ai.thinking().isBlank() && thinkingBuf.isEmpty())
                        result.setThinking(ai.thinking());
                    result.setThinkingSignature(ai.attribute(MessageConverter.THINKING_SIGNATURE, String.class));
                    if (ai.toolExecutionRequests() != null)
                        result.setToolCalls(ai.toolExecutionRequests().stream()
                                                        .map(tc -> new ToolCall(tc.id(), tc.name(), tc.arguments()))
                                                        .toList());
                }
                if (!thinkingBuf.isEmpty())
                    result.setThinking(thinkingBuf.toString());
                var u = r.metadata().tokenUsage();
                if (u != null)
                    result.setUsage(usageFrom(u));
                var fr = r.metadata().finishReason();
                if (fr != null)
                    result.setFinishReason(fr.name());
                usage.add(result.usage(), ModelRegistry.pricingFor(providerName, modelName)); // billed either way
                if (cancelRef != null)
                    cancelRef.set(null);
                Exception failure = failure(fr, result);
                if (failure != null) {
                    future.completeExceptionally(failure);
                } else {
                    recordSpeed(result.usage());
                    future.complete(result);
                }
            }

            /**
             * A stream that reached its end without an answer, or null. Gemini ends every answer with a finishReason,
             * so one without was cut off: a dropped connection reaches the end like a finished reply ("ended without"
             * is retryable). Not the other families: OpenAI-compatible servers often omit it, and the Anthropic wire
             * format's cut is caught at the transport (see ProviderFactory.anthropicClientBuilder). And a stop by a
             * filter, or for a reason langchain4j does not know (Anthropic's "refusal"), with nothing said, is an empty
             * turn that looked finished: the user is told, and it is not retried, since it would be declined again.
             */
            private Exception failure(FinishReason fr, StreamResult result) {
                if (fr == null && "google".equals(ProviderCatalog.apiType(providerName)))
                    return new IOException(providerName + " stream ended without a stop reason");
                if ((fr == FinishReason.CONTENT_FILTER || fr == FinishReason.OTHER) && result.content().isBlank()
                                                && result.toolCalls().isEmpty())
                    return new IllegalStateException(modelName + " declined to answer (a safety filter or a refusal). "
                                                    + "Rephrase the request, or try another model.");
                return null;
            }

            /**
             * prefill = prompt tokens actually processed / time-to-first-token; decode = output tokens / the rest.
             *
             * <p>
             * Takes the converted {@link Usage}, not the provider's raw counts, because that conversion is where cached
             * prompt tokens are already subtracted -- and a cache hit is precisely the prompt the server did not
             * process. Reading the raw count divided a whole conversation's prompt by the fraction of a second a
             * KV-cache reuse takes, which reads as hundreds of thousands of tokens a second. Local servers show it
             * worst because they reuse the cache most aggressively, but any provider with prompt caching inflates the
             * same way.
             */
            private void recordSpeed(Usage u) {
                long completeNanos = System.nanoTime();
                long ttft = firstTokenNanos == 0 ? completeNanos : firstTokenNanos;
                double prefillSec = (ttft - streamStartNanos) / 1e9;
                double decodeSec = (completeNanos - ttft) / 1e9;
                long in = u != null ? u.inputTokens() : 0;
                long out = u != null ? u.outputTokens() : 0;
                double prefill = prefillSec > 0 ? in / prefillSec : 0;
                double decode = decodeSec > 0 ? out / decodeSec : 0;
                lastRequestSpeed = new LlmClient.RequestSpeed(prefill, decode);
            }

            @Override
            public void onError(Throwable e) {
                if (!settled.compareAndSet(false, true))
                    return; // the safety-net timeout already settled this stream
                if (cancelRef != null)
                    cancelRef.set(null);
                future.completeExceptionally(e);
            }
        });

        return future;
    }

    // Normalizes a provider's usage into pijota's Usage, whose inputTokens always EXCLUDES the cached ones (real prompt
    // size = input + cacheRead + cacheWrite). Each provider's extra counts live on a concrete TokenUsage subtype, read
    // through the typed API (not reflection) so they still populate in the GraalVM native image; reflective getMethod
    // would be dropped there without registration and silently return 0. Both modules are non-optional deps.
    //
    // Anthropic reports its cache tokens apart from the input count already; OpenAI-compatible providers (OpenAI,
    // Mistral, xAI…) fold the cached read into prompt_tokens, so it's subtracted back out here to hold the invariant
    // and avoid double-counting in the context meter.
    static Usage usageFrom(TokenUsage u) {
        long input = nz(u.inputTokenCount());
        long output = nz(u.outputTokenCount());
        if (u instanceof AnthropicTokenUsage a)
            return new Usage(input, output, nz(a.cacheReadInputTokens()), nz(a.cacheCreationInputTokens()), 0);
        if (u instanceof OpenAiTokenUsage o) {
            long cacheRead = o.inputTokensDetails() != null ? nz(o.inputTokensDetails().cachedTokens()) : 0;
            long reasoning = o.outputTokensDetails() != null ? nz(o.outputTokensDetails().reasoningTokens()) : 0;
            return new Usage(Math.max(0, input - cacheRead), output, cacheRead, 0, reasoning);
        }
        // Gemini counts cached tokens inside the prompt total and thinking outside the output total, the opposite of
        // how both are billed: as reported, a cache hit cost full price and reasoning cost nothing.
        if (u instanceof GoogleAiGeminiTokenUsage g) {
            long cacheRead = nz(g.cachedContentTokenCount());
            long thoughts = nz(g.thoughtsTokenCount());
            return new Usage(Math.max(0, input - cacheRead), output + thoughts, cacheRead, 0, thoughts);
        }
        return new Usage(input, output);
    }

    /** Null-safe widening: langchain4j reports each token count as a possibly-null {@link Integer}. */
    private static long nz(Integer count) {
        return count != null ? count : 0;
    }

    private static void applyPartialContent(StreamResult result, String text) {
        if (text == null || text.isEmpty())
            return;
        String current = result.content();
        if (text.startsWith(current)) {
            result.setContent(text);
        } else {
            result.appendContent(text);
        }
    }

    private String resolveCurrentApiKey() {
        String key = apiKeyResolver.apply(providerName);
        if (key == null)
            key = "";
        if (!key.equals(lastResolvedKey)) {
            modelCache.clear();
            lastResolvedKey = key;
            if (key.isBlank()) // diagnostic: a blank key usually means an unset key or a failed OAuth refresh → cryptic
                               // 401
                log.warn("No API key resolved for provider '{}'; requests may fail with an authentication error.",
                                                providerName);
        }
        return key;
    }

    private StreamingChatModel lc4jModel() {
        return lc4jModel(thinkingLevel);
    }

    /**
     * The same model at a chosen reasoning effort. Already a cache dimension, so an off-thread handle costs nothing.
     */
    private StreamingChatModel lc4jModel(ThinkingLevel thinking) {
        var pm = ModelRegistry.resolveProviderModel(providerName, modelName, null);
        var key = new ModelCacheKey(pm.provider(), pm.model(), lastResolvedKey, thinking);
        return modelCache.computeIfAbsent(key,
                                        ck -> createModel(ck.provider(), ck.model(), ck.apiKey(), ck.thinkingLevel()));
    }

    /** Builds a model handle from an already-resolved provider+model+key, the shared tail of both resolution paths. */
    private StreamingChatModel createModel(String provider, String model, String key, ThinkingLevel thinking) {
        var factory = ProviderFactory.resolve(provider, customProviders);
        String url = customBaseUrl != null ? customBaseUrl : ProviderCatalog.baseUrl(provider);
        return factory.create(url, key, model, provider, thinking);
    }

    public void abort() {
        var cancel = activeCancel.getAndSet(null);
        if (cancel != null) {
            cancel.run();
        }
        var summary = summaryStream; // a cancelled handle stops the tokens; this releases the caller waiting on them
        if (summary != null)
            summary.cancel(true);
        modelCache.clear();
    }

    /**
     * Summarize with optional model override and custom system prompt. If {@code modelOverride} is non-null, a one-off
     * model instance is created without affecting the cached model used for the main conversation.
     * <p>
     * Throws when no usable summary came back (a provider error, an abort, a truncated or empty answer): the caller is
     * about to delete what this summarizes, and only it knows whether to retry, keep the history, or give up.
     */
    public SummaryResult summarizeWithUsage(List<Message> toSummarize, String instructions, String previousSummary,
                                    BiConsumer<String, String> onPartial, String modelOverride,
                                    String customSystemPrompt) {
        // The transcript has to fit the window of the model writing the summary (a summarize agent may name another,
        // smaller one), beside the instructions and the summary itself: 20k tokens set aside, and 2.5 characters a
        // token, since code and JSON pack tighter than prose.
        boolean overridden = modelOverride != null && !modelOverride.isEmpty();
        var writer = overridden
                                        ? resolveOverride(modelOverride)
                                        : new ModelRegistry.ProviderModel(providerName, modelName);
        long window = ModelRegistry.resolveContextWindow(writer.provider(), writer.model());
        int budget = (int) Math.min(Integer.MAX_VALUE, Math.max(20_000, (window - 20_000) * 5 / 2));
        String prompt = Summarizer.buildSummaryPrompt(toSummarize, instructions, previousSummary, budget);
        String effectiveSystemPrompt = customSystemPrompt != null && !customSystemPrompt.isBlank()
                                        ? customSystemPrompt
                                        : "You are a context summarization assistant. Read the conversation and output only the structured summary requested.";
        // Reuse the main conversation's model handle (same cached, fully-resolved provider+model+key) so
        // summarization works for every provider, notably Codex/OAuth, where re-resolving from modelName alone
        // loses the model. A summarize sub-agent can still force a different model via modelOverride.
        var model = overridden ? lc4jModelForModel(modelOverride) : lc4jModel();
        var sysMsg = new Message.System(UUID.randomUUID(), Instant.now(), effectiveSystemPrompt);
        var userMsg = new Message.User(prompt);
        var messages = List.<Message>of(sysMsg, userMsg);
        // Cancellable like a turn: Esc during a compaction stops the request instead of letting it rewrite the
        // history a minute later. The stream's own deadlines bound how long it can take.
        var stream = streamLangChain4j(model, messages, List.of(),
                                        onPartial != null ? onPartial : (ignoredKind, ignoredDelta) -> {}, activeCancel,
                                        (ignoredTool, ignoredChars) -> {}); // a summary has no tool calls to report
        summaryStream = stream;
        StreamResult result;
        try {
            result = stream.join();
        } finally {
            summaryStream = null;
        }
        // A length stop means the text is partial, and a partial summary persisted as the session checkpoint
        // silently drops the middle of the conversation.
        if (result.lengthLimited())
            throw new IllegalStateException("the summary hit the model's output limit");
        if (result.content() == null || result.content().isBlank())
            throw new IllegalStateException("the model returned an empty summary");
        return new SummaryResult(result.content().strip(), result.usage());
    }

    private StreamingChatModel lc4jModelForModel(String m) {
        var target = resolveOverride(m);
        String key = apiKeyResolver.apply(target.provider());
        return createModel(target.provider(), target.model(), key != null ? key : "", thinkingLevel);
    }

    /** The provider and model an override such as a summarize agent's {@code model:} names, completed from this one. */
    private ModelRegistry.ProviderModel resolveOverride(String m) {
        var pm = ModelRegistry.parseProviderModel(m != null && !m.isEmpty() ? m : null);
        String explicitProvider = pm.provider();
        String requested = pm.model();
        String effectiveProvider = explicitProvider != null
                                        ? explicitProvider
                                        : requested != null ? ModelRegistry.providerForModel(requested) : providerName;
        if (effectiveProvider == null || effectiveProvider.isBlank())
            effectiveProvider = providerName;
        var providerModel = ModelRegistry.resolveProviderModel(effectiveProvider, requested, null);
        effectiveProvider = providerModel.provider();
        String effectiveModel = providerModel.model();
        // Never hand a null or blank model to a provider (Codex 400s on "the 'null' model").
        if (effectiveModel == null || effectiveModel.isBlank())
            effectiveModel = modelName;
        return new ModelRegistry.ProviderModel(effectiveProvider, effectiveModel);
    }

    public String provider() {
        return providerName;
    }

    public String model() {
        return modelName;
    }

    public String apiKey() {
        return lastResolvedKey;
    }

    public void setModelName(String name) {
        String old = this.modelName;
        var providerModel = ModelRegistry.resolveProviderModel(this.providerName, name, null);
        this.providerName = providerModel.provider();
        this.modelName = providerModel.model();
        modelCache.clear();
        if (modelChangeCallback != null && !this.modelName.equals(old))
            modelChangeCallback.accept(old, this.modelName);
    }

    public void setModelChangeCallback(BiConsumer<String, String> callback) {
        this.modelChangeCallback = callback;
    }

    public void setProviderAndModel(String newProvider, String newModel, String newApiKey) {
        String old = this.modelName;
        var providerModel = ModelRegistry.resolveProviderModel(newProvider, newModel, null);
        this.providerName = providerModel.provider();
        this.modelName = providerModel.model();
        this.lastResolvedKey = newApiKey != null ? newApiKey : "";
        modelCache.clear();
        if (modelChangeCallback != null && !this.modelName.equals(old))
            modelChangeCallback.accept(old, this.modelName);
    }

    public ThinkingLevel thinkingLevel() {
        return thinkingLevel;
    }

    public void setThinkingLevel(ThinkingLevel level) {
        this.thinkingLevel = level != null ? level : ThinkingLevel.OFF;
        modelCache.clear();
    }

    @Override
    public void close() {
        modelCache.clear();
        abort();
    }

    static final class UsageTracker {
        // Single writer (the LLM async thread, one turn at a time), multiple readers (the TUI/web render threads read
        // the token/cost footer). volatile gives those readers visibility and rules out torn double reads of totalCost;
        // the read-modify-write in add() is safe because there is exactly one writer.
        private final Double budgetLimit;
        private volatile int totalInputTokens;
        private volatile int totalOutputTokens;
        private volatile int totalCacheReadTokens; // input served from the provider cache (cache hits)
        private volatile int totalCacheWriteTokens; // input written to the provider cache (cache misses that populate
                                                    // it)
        private volatile int totalReasoningTokens; // thinking tokens billed within the output count
        private volatile int lastContextTokens; // input+output of the most recent response ≈ next request's prompt size
        private volatile double totalCost;
        private volatile boolean hasUnpricedUsage;

        UsageTracker(Double budgetLimit) {
            this.budgetLimit = budgetLimit;
        }

        boolean overBudget() {
            return budgetLimit != null && totalCost >= budgetLimit;
        }

        int totalInputTokens() {
            return totalInputTokens;
        }

        int totalOutputTokens() {
            return totalOutputTokens;
        }

        int totalCacheReadTokens() {
            return totalCacheReadTokens;
        }

        int totalCacheWriteTokens() {
            return totalCacheWriteTokens;
        }

        int totalReasoningTokens() {
            return totalReasoningTokens;
        }

        int lastContextTokens() {
            return lastContextTokens;
        }

        double totalCost() {
            return totalCost;
        }

        Double budgetLimit() {
            return budgetLimit;
        }

        /** Whether any recorded usage ran on a model with unknown pricing (so {@link #totalCost} understates spend). */
        boolean hasUnpricedUsage() {
            return hasUnpricedUsage;
        }

        void add(Usage usage, ModelRegistry.Pricing pricing) {
            if (usage == null)
                return;
            int in = (int) usage.inputTokens();
            int out = (int) usage.outputTokens();
            int cacheRead = (int) usage.cacheReadTokens();
            int cacheWrite = (int) usage.cacheWriteTokens();
            int cached = cacheRead + cacheWrite;
            totalInputTokens += in;
            totalOutputTokens += out;
            totalCacheReadTokens += cacheRead;
            totalCacheWriteTokens += cacheWrite;
            totalReasoningTokens += (int) usage.reasoningTokens();
            if (in > 0 || cached > 0)
                // the real prompt size this turn (input + any cached input) + output, which re-enters context
                lastContextTokens = in + cached + out;
            if (pricing != null) {
                // Long-context tiers are chosen by the request's total input size (fresh + cached).
                var rates = pricing.ratesFor(in + cached);
                totalCost += (in / 1_000_000.0) * rates.inputPerMTok() + (out / 1_000_000.0) * rates.outputPerMTok();
            } else if (in > 0 || out > 0)
                hasUnpricedUsage = true;
        }
    }
}
