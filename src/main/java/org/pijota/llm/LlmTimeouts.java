package org.pijota.llm;

import org.pijota.util.Env;

import java.time.Duration;
import java.util.Locale;

/**
 * LLM network timeouts, tunable without a rebuild. Raise the request timeout for very slow endpoints, lower it to fail
 * (and retry) faster on flaky networks. Each reads a {@code pijota.*} system property first, then a {@code PIJOTA_*}
 * env var, else the default (matching the convention in {@link org.pijota.util.PijotaHome}). Values are whole seconds;
 * a missing, blank, non-numeric, or non-positive value falls back to the default.
 *
 * <ul>
 * <li>{@code -Dpijota.llm.request-timeout=SECONDS} / {@code PIJOTA_LLM_REQUEST_TIMEOUT} (default 300, 900 for a
 * {@linkplain #slowToStart slow-to-start} model): how long a stream may go quiet before failing with a retryable
 * timeout; applied to every provider and to LlmService's stream watchdog. A stream that keeps producing is never cut
 * off: a long answer is not a stalled one.</li>
 * <li>{@code -Dpijota.llm.first-token-timeout=SECONDS} / {@code PIJOTA_LLM_FIRST_TOKEN_TIMEOUT} (default 60, 600 for a
 * slow-to-start model): how long a request may produce nothing at all before failing with a retryable timeout. A
 * stalled prefill is a different failure from a slow stream: nothing has arrived, so nothing is lost by asking again on
 * a fresh connection, and waiting the full request timeout for it means a stall costs minutes per attempt instead of
 * one.</li>
 * <li>{@code -Dpijota.llm.connect-timeout=SECONDS} / {@code PIJOTA_LLM_CONNECT_TIMEOUT} (default 10): how long to wait
 * for a TCP connection before giving up.</li>
 * </ul>
 */
public final class LlmTimeouts {

    private LlmTimeouts() {}

    /**
     * DeepSeek and Gemini models can send nothing for minutes on a healthy request: DeepSeek while it sits in its queue
     * (it asks clients to allow at least 15 minutes), Gemini while it thinks before a large tool call. Abandoning them
     * at the usual deadlines retried requests that were about to answer. Matched on the model id, so they are slow to
     * start on every host that serves them (OpenRouter, Fireworks, ...). After opencode's deadlines for the same.
     */
    static boolean slowToStart(String model) {
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        return id.contains("deepseek") || id.contains("gemini");
    }

    /** How long a request may go quiet, applied to every provider builder and LlmService's stream watchdog. */
    public static Duration request(String model) {
        return Duration.ofSeconds(Env.seconds("pijota.llm.request-timeout", "PIJOTA_LLM_REQUEST_TIMEOUT",
                                        slowToStart(model) ? 900 : 300));
    }

    /**
     * How long a request may produce nothing before it is abandoned and retried.
     *
     * <p>
     * Shorter than {@link #request(String)} on purpose: that one bounds a pause in a stream that is arriving, this one
     * bounds a stream that never starts. Kept at or below the request timeout, so a stall is never given longer than a
     * pause.
     */
    public static Duration firstToken(String model) {
        long seconds = Env.seconds("pijota.llm.first-token-timeout", "PIJOTA_LLM_FIRST_TOKEN_TIMEOUT",
                                        slowToStart(model) ? 600 : 60);
        return Duration.ofSeconds(Math.min(seconds, request(model).toSeconds()));
    }

    /** TCP connect timeout for the hand-rolled clients. */
    public static Duration connect() {
        return Duration.ofSeconds(Env.seconds("pijota.llm.connect-timeout", "PIJOTA_LLM_CONNECT_TIMEOUT", 10));
    }
}
