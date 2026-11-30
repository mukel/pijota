package org.pijota.agent;

import org.pijota.config.AppConfig;
import org.pijota.llm.SummaryResult;
import org.pijota.messages.Message;
import org.pijota.messages.Usage;
import org.pijota.util.Util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Keeps a conversation inside the model's context window by summarising its older half.
 *
 * <p>
 * Token counts are estimated from characters for the pre-flight decision; the provider's reported usage is the truth
 * once a response arrives. Summarising costs a call of its own, which is why it is deferred to a threshold rather than
 * run eagerly.
 */
public final class CompactionManager {
    private static final int DEFAULT_CONTEXT_WINDOW = 128_000;
    private static final int DEFAULT_RESERVE_TOKENS = 16_384;
    private static final int DEFAULT_KEEP_RECENT_TOKENS = 20_000;
    private static final Logger log = LoggerFactory.getLogger(CompactionManager.class);

    private volatile int contextWindow;
    private volatile boolean enabled;
    private final AppConfig.Reserve reserve;
    private final int keepRecentTokens;
    private final int triggerTokens; // absolute auto-compact threshold; 0 = "near the window" (contextWindow - reserve)
    private final SummaryGenerator summaryGenerator;
    private volatile CompactionAppender sessionAppender;

    public CompactionManager(SummaryGenerator summaryGenerator) {
        this(DEFAULT_CONTEXT_WINDOW, new AppConfig.CompactionConfig(), summaryGenerator);
    }

    public CompactionManager(int contextWindow, AppConfig.CompactionConfig config, SummaryGenerator summaryGenerator) {
        var cfg = config != null ? config : new AppConfig.CompactionConfig();
        this.contextWindow = contextWindow > 0 ? contextWindow : DEFAULT_CONTEXT_WINDOW;
        this.enabled = cfg.enabled();
        this.reserve = cfg.reserve();
        this.keepRecentTokens = cfg.keepRecentTokens() > 0 ? cfg.keepRecentTokens() : DEFAULT_KEEP_RECENT_TOKENS;
        this.triggerTokens = Math.max(0, cfg.triggerTokens());
        this.summaryGenerator = summaryGenerator;
    }

    public void setContextWindow(int contextWindow) {
        if (contextWindow > 0)
            this.contextWindow = contextWindow;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public void setSessionAppender(CompactionAppender appender) {
        this.sessionAppender = appender;
    }

    public CompactionResult checkAndCompact(List<Message> messages, long realContextTokens,
                                    Consumer<List<Message>> onCompact) {

        int estimatedChars = estimateChars(messages);
        // Trust the provider's real prompt size when available: it captures tool-schema tokens + true tokenization
        // the byte heuristic misses, while the heuristic captures cached message bytes the provider reports
        // separately, so the max of the two is the safe, conservative context-size estimate for the trigger.
        int contextTokens = (int) Math.max(realContextTokens, estimateTokens(messages));
        // Auto-compact at the earlier of "near the window" (contextWindow - reserve) and, when set, the absolute
        // trigger_tokens ceiling -- so a 1M-window model can still be held to e.g. 100k.
        int reserveTokens = reserve.of(contextWindow);
        int limit = Math.max(0, contextWindow - (reserveTokens > 0 ? reserveTokens : DEFAULT_RESERVE_TOKENS));
        if (triggerTokens > 0)
            limit = Math.min(limit, triggerTokens);

        if (!enabled || contextTokens < limit) {
            return new CompactionResult(false, estimatedChars, contextTokens, 0);
        }

        int compactedCount = compact(messages, null, onCompact, null);
        return new CompactionResult(true, estimatedChars, contextTokens, compactedCount);
    }

    public CompactionResult compactNow(List<Message> messages, String instructions, Consumer<List<Message>> onCompact) {
        return compactNow(messages, instructions, onCompact, null);
    }

    public CompactionResult compactNow(List<Message> messages, String instructions, Consumer<List<Message>> onCompact,
                                    BiConsumer<String, String> onPartial) {
        int estimatedChars = estimateChars(messages);
        int estimatedTokens = estimateTokens(messages);
        int compactedCount = compact(messages, instructions, onCompact, onPartial);
        return new CompactionResult(compactedCount > 0, estimatedChars, estimatedTokens, compactedCount);
    }

    private int compact(List<Message> messages, String instructions, Consumer<List<Message>> onCompact,
                                    BiConsumer<String, String> onPartial) {
        int keepFrom = messages.size();
        int recentTokens = 0;

        for (int i = messages.size() - 1; i >= 1; i--) {
            recentTokens += estimateTokens(messages.get(i));
            keepFrom = i;
            if (recentTokens >= keepRecentTokens)
                break;
        }

        keepFrom = ensureToolCallOwners(messages, keepFrom);

        if (keepFrom <= 2)
            return 0;

        // A prior summary at the head is fed via the previousSummary param (the incremental-update prompt), not
        // re-summarized inline, so it's incorporated exactly once. The head of this history is the only source: the
        // same manager outlives /new, /load, /fork and /tree, so a summary remembered from an earlier compaction would
        // write another conversation's goals into this one's checkpoint.
        int from = 1;
        String priorSummary = null;
        if (messages.get(1) instanceof Message.CompactionSummary cs) {
            priorSummary = cs.summary();
            from = 2;
        }

        // Compaction deletes everything it summarizes, so a summary that failed is no reason to delete anything: the
        // generator's exception propagates and the history stays as it was. Only a missing summarizer (null) falls
        // back to the heuristic, because there no summary is ever coming.
        List<Message> before = List.copyOf(messages);
        List<Message> toSummarize = sanitizedCopy(messages.subList(from, keepFrom));
        var generated = summaryGenerator != null
                                        ? summaryGenerator.generate(toSummarize, instructions, priorSummary, onPartial)
                                        : null;
        String summary = generated != null
                                        ? generated.text()
                                        : "[degraded: LLM summarizer unavailable] " + summarize(toSummarize);
        Usage usage = generated != null ? generated.usage() : null;
        summary = Util.stripSystemReminders(summary).strip();

        var compactedList = new ArrayList<Message>();
        compactedList.add(messages.getFirst()); // keep system prompt
        compactedList.add(new Message.CompactionSummary(summary));
        compactedList.addAll(before.subList(keepFrom, before.size()));

        // The summary took a network round trip, and an abort can hand the history to a new prompt meanwhile. Commit
        // only onto the history that was summarized; anything else would erase messages the summary never saw.
        synchronized (messages) {
            if (!messages.equals(before)) {
                log.warn("History changed while compacting; discarding the summary");
                return 0;
            }
            messages.clear();
            messages.addAll(compactedList);
        }

        var firstKept = compactedList.size() > 2 ? compactedList.get(2).id().toString() : null;

        if (sessionAppender != null) {
            try {
                sessionAppender.accept(summary, keepFrom - 1, firstKept, usage);
            } catch (Exception e) {
                log.warn("Failed to persist compaction summary", e);
            }
        }

        onCompact.accept(List.copyOf(compactedList));
        return keepFrom;
    }

    private static int ensureToolCallOwners(List<Message> messages, int keepFrom) {
        var kept = messages.subList(keepFrom, messages.size());
        var referencedIds = new HashSet<String>();
        for (var msg : kept) {
            if (msg instanceof Message.ToolResult tr) {
                referencedIds.add(tr.toolCallId());
            }
        }
        if (referencedIds.isEmpty())
            return keepFrom;

        for (int i = keepFrom - 1; i >= 1; i--) {
            if (messages.get(i) instanceof Message.Assistant a && a.toolCalls() != null) {
                for (var tc : a.toolCalls()) {
                    if (referencedIds.remove(tc.id())) {
                        keepFrom = i;
                        break;
                    }
                }
            }
        }
        return keepFrom;
    }

    private String summarize(List<Message> toSummarize) {
        int users = 0, assistants = 0, toolResults = 0;
        for (var msg : toSummarize) {
            if (msg instanceof Message.User)
                users++;
            else if (msg instanceof Message.Assistant)
                assistants++;
            else if (msg instanceof Message.ToolResult)
                toolResults++;
        }
        return users + " user message(s), " + assistants + " assistant response(s), " + toolResults + " tool result(s)";
    }

    private static List<Message> sanitizedCopy(List<Message> messages) {
        var out = new ArrayList<Message>();
        for (var msg : messages) {
            out.add(sanitize(msg));
        }
        return out;
    }

    private static Message sanitize(Message msg) {
        return switch (msg) {
            case Message.User u -> new Message.User(u.id(), u.timestamp(), strip(u.content()), u.attachments());
            case Message.Assistant a -> new Message.Assistant(a.id(), a.timestamp(), strip(a.content()), a.toolCalls(),
                                            strip(a.thinking()), a.sourceProvider(), a.sourceModel());
            case Message.ToolResult tr -> new Message.ToolResult(tr.id(), tr.timestamp(), tr.toolCallId(),
                                            tr.toolName(), strip(tr.content()), tr.isError(), tr.details());
            case Message.System s -> new Message.System(s.id(), s.timestamp(), strip(s.content()));
            case Message.CompactionSummary cs ->
                new Message.CompactionSummary(cs.id(), cs.timestamp(), strip(cs.summary()));
            case Message.BranchSummary bs -> new Message.BranchSummary(bs.id(), bs.timestamp(), strip(bs.summary()));
            case Message.Custom c -> c;
        };
    }

    private static String strip(String value) {
        return value == null ? null : Util.stripSystemReminders(value);
    }

    public static int estimateChars(List<Message> messages) {
        int total = 0;
        for (var msg : messages)
            total += charCount(msg);
        return total;
    }

    public static int estimateTokens(List<Message> messages) {
        int total = 0;
        for (var msg : messages)
            total += estimateTokens(msg);
        return Math.max(1, total);
    }

    public static int estimateChars(Message msg) {
        return charCount(msg);
    }

    public static int estimateTokens(Message msg) {
        return Math.max(1, tokenCount(msg));
    }

    private static int charCount(Message msg) {
        if (msg instanceof Message.User u)
            return u.content().length();
        if (msg instanceof Message.Assistant a) {
            int chars = a.content() != null ? a.content().length() : 0;
            if (a.thinking() != null)
                chars += a.thinking().length();
            return chars;
        }
        if (msg instanceof Message.ToolResult tr)
            return tr.content().length();
        if (msg instanceof Message.System s)
            return s.content().length();
        if (msg instanceof Message.CompactionSummary cs)
            return cs.summary().length();
        if (msg instanceof Message.BranchSummary bs)
            return bs.summary().length();
        return 0;
    }

    private static int tokenCount(Message msg) {
        if (msg instanceof Message.User u)
            return estimateTextTokens(u.content());
        if (msg instanceof Message.Assistant a) {
            int tokens = estimateTextTokens(a.content());
            if (a.thinking() != null)
                tokens += estimateTextTokens(a.thinking());
            if (a.toolCalls() != null)
                for (var tc : a.toolCalls()) // the serialized call (name + JSON arguments), not a flat per-call guess
                    tokens += estimateTextTokens(tc.name() + (tc.arguments() != null ? tc.arguments() : ""));
            return tokens;
        }
        if (msg instanceof Message.ToolResult tr)
            return estimateTextTokens(tr.content());
        if (msg instanceof Message.System s)
            return estimateTextTokens(s.content());
        if (msg instanceof Message.CompactionSummary cs)
            return estimateTextTokens(cs.summary());
        if (msg instanceof Message.BranchSummary bs)
            return estimateTextTokens(bs.summary());
        return 100;
    }

    static int estimateTextTokens(String text) {
        if (text == null || text.isEmpty())
            return 0;
        return (int) Util.approxTokens(text.length());
    }

    /**
     * Summarizes the messages a compaction drops. Returns {@code null} when there is no summarizer at all (the
     * heuristic stands in), and throws when one was asked and failed, which leaves the history untouched.
     */
    @FunctionalInterface
    public interface SummaryGenerator {
        SummaryResult generate(List<Message> toSummarize, String instructions, String previousSummary,
                                        BiConsumer<String, String> onPartial);
    }

    @FunctionalInterface
    public interface CompactionAppender {
        void accept(String summary, int compactedCount, String firstKeptEntryId, Usage usage);
    }

    public record CompactionResult(boolean compacted, int estimatedChars, int estimatedTokens, int compactedCount) {
    }
}
