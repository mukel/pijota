package org.pijota.util;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

public final class ErrorUtil {
    private ErrorUtil() {}

    public static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                                        && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static final int MAX_MESSAGE_LEN = 600;

    public static String message(Throwable t) {
        Throwable unwrapped = unwrap(t);
        String message = unwrapped.getMessage();
        if (message == null || message.isBlank())
            message = describe(unwrapped);
        return truncate(sanitize(concise(message)));
    }

    /** {@link #hint(Throwable, String, String)} for a frontend whose user signs in from a shell: {@code pj login}. */
    public static String hint(Throwable t, String provider) {
        return hint(t, provider, Cli.name() + " login");
    }

    /**
     * What the user can do about this failure, or blank when there is nothing useful to add. One answer for every
     * frontend, as {@link #message} is: only the terminal named the command that fixes a bad key, and the others showed
     * the provider's raw text and stopped. {@code login} is how this frontend signs in ({@code /login} in the TUI).
     */
    public static String hint(Throwable t, String provider, String login) {
        // message(), not getMessage(): a messageless ConnectException is described as "couldn't reach the model
        // server (connection refused)", and that is the text the network branch below has to recognise.
        String msg = flat(message(t));
        boolean auth = contains(msg, "api key", "unauthorized", "authentication", "invalid api key",
                                        "permission denied");
        if (auth)
            return "run `" + login + (provider == null || provider.isBlank() ? "" : " " + provider)
                                            + "` to update the key";
        if (contains(msg, "insufficient quota", "out of budget", "billing", "available balance", "usage limit"))
            return "the account is out of credit or over its plan limit; check the provider's billing page";
        if (contains(msg, "connection refused", "unknown host", "no route to host"))
            return "check the network, and the provider's base URL if this is a local server";
        return "";
    }

    /**
     * Lower-cased, with every separator spelled the same way. Providers write the same fact as {@code api key},
     * {@code api-key}, {@code api_key} and {@code x-api-key}, and matching one spelling missed Anthropic's
     * {@code invalid x-api-key} -- so a bad Anthropic key printed the provider's words and no way to fix it.
     */
    private static String flat(String text) {
        return text.toLowerCase(java.util.Locale.ROOT).replace('-', ' ').replace('_', ' ');
    }

    /** Whether {@code flatMessage} (already {@linkplain #flat flattened}) contains any of these phrases. */
    private static boolean contains(String flatMessage, String... phrases) {
        for (String phrase : phrases)
            if (flatMessage.contains(flat(phrase)))
                return true;
        return false;
    }

    /**
     * Human-readable fallback for exceptions that arrive with no message. A bare class name like "ConnectException"
     * tells a user nothing. Common network failures (the model endpoint unreachable / slow / misnamed) get actionable
     * text; anything else degrades to the class's simple name.
     */
    private static final String NO_RESPONSE_IN_TIME = "the model server didn't respond in time (timeout)";

    private static String describe(Throwable t) {
        return switch (t) {
            case ConnectException e ->
                "couldn't reach the model server (connection refused). Is it running and is the base URL correct?";
            case UnknownHostException e -> "unknown host \"" + e.getMessage() + "\". Check the provider's base URL";
            case HttpTimeoutException e -> NO_RESPONSE_IN_TIME;
            case SocketTimeoutException e -> NO_RESPONSE_IN_TIME;
            case TimeoutException e -> "the model stream stalled, no response in time (timeout)";
            case CancellationException e -> "interrupted"; // Esc, stopping a request (a compaction's summary)
            case NoRouteToHostException e -> "no route to the model server. Check the host/port and network";
            default -> t.getClass().getSimpleName();
        };
    }

    /**
     * Provider errors frequently arrive as a JSON blob, sometimes echoing the entire request (system prompt and all).
     * Pull out the human-readable part ({@code error.message}, plus {@code error.code} when present) so the terminal
     * shows one short line instead of a screenful. Returns the input unchanged when it isn't recognizable error JSON.
     */
    static String concise(String raw) {
        if (raw == null)
            return "";
        String msg = raw.strip();
        int brace = msg.indexOf('{');
        if (brace < 0)
            return msg;
        try {
            var root = Util.MAPPER.readTree(msg.substring(brace));
            var err = root.findValue("error"); // first "error" node at any depth (often nested under "response")
            if (err != null && err.isTextual() && !err.asText().isBlank())
                return err.asText();
            var node = err != null && err.isObject() ? err : root;
            String m = node.path("message").asText(null);
            if (m != null && !m.isBlank()) {
                String code = node.path("code").asText(null);
                return code != null && !code.isBlank() ? m + " (" + code + ")" : m;
            }
        } catch (Exception ignored) {
            // not JSON we understand, fall back to the raw text (the caller truncates it)
        }
        return msg;
    }

    static String truncate(String s) {
        if (s == null)
            return "";
        return s.length() <= MAX_MESSAGE_LEN ? s : s.substring(0, MAX_MESSAGE_LEN) + "… (truncated)";
    }

    public static String sanitize(String message) {
        if (message == null)
            return "";
        return message.replaceAll("sk-[A-Za-z0-9_-]{6,}", "sk-***").replaceAll("sk-ant-[A-Za-z0-9_-]{6,}", "sk-ant-***")
                                        .replaceAll("(?i)(api[_ -]?key[^:]*: )[^\\s,}]+", "$1***")
                                        .replaceAll("(?i)(authorization: bearer )[^\\s,}]+", "$1***");
    }

    /** The full stack trace of {@code t} as a string (for logs and error transcripts). */
    public static String stackTrace(Throwable t) {
        var sw = new StringWriter();
        var pw = new PrintWriter(sw, true);
        t.printStackTrace(pw);
        return sw.toString();
    }

    /**
     * What to say when the request overflows with nothing left to compact. Every other overflow is recoverable by
     * dropping history, so the advice is "wait, pijota is fixing it"; this one is not, and the fixes all live outside
     * the conversation.
     */
    public static final String CONTEXT_FLOOR_HINT = "the request doesn't fit the model's context even with no "
                                    + "conversation: the system prompt and tool schemas alone are over the limit, so "
                                    + "compacting cannot help. Send fewer tools (--no-builtin-tools, or --tools with a "
                                    + "short list), shorten the system prompt (--system-prompt), or serve the model "
                                    + "with a larger context.";

    /**
     * The prompt did not fit, in each provider's words (the list follows pi's, which records an example for each). In
     * order: llama.cpp-shaped local servers (llama-server, jinfer), which never name the context and report an output
     * budget instead -- they derive it as n_ctx minus the prompt and complain when the subtraction goes negative, and
     * pijota sends no max_tokens on that wire format (only the Anthropic path sets one, see ProviderFactory), so the
     * server computed it and a negative result means the window is full; then Anthropic, z.ai and Ollama; z.ai's CN
     * endpoint; Anthropic's request byte size; Bedrock; OpenAI, LiteLLM and MiniMax; OpenAI-compatible servers (two);
     * Gemini; xAI; Groq; OpenRouter/Poolside; Together; llama.cpp; LM Studio; Kimi For Coding; Anthropic's "exceed
     * context limit" and local servers; DS4; DashScope/Qwen; and two generic wordings.
     */
    private static final Pattern CONTEXT_OVERFLOW = Pattern.compile(String.join("|", List.of(
                                    "max_tokens must be non-negative", "prompt (is )?too long",
                                    "prompt exceeds max length", "request_too_large",
                                    "input is too long for requested model", "context window",
                                    "context[_ ]length[_ ]exceeded", "maximum context length",
                                    "input token count.*exceeds the maximum", "maximum prompt length is",
                                    "reduce the length", "maximum allowed input length",
                                    "longer than the model'?s context length", "exceeds the available context size",
                                    "greater than the context length", "exceeded model token limit", "exceeds? context",
                                    "the configured context size", "range of input length should be",
                                    "token limit exceeded", "too many tokens")), Pattern.CASE_INSENSITIVE);

    // A throttle can word itself like an overflow ("Too many tokens, please wait"); compacting would not help it.
    private static final Pattern NOT_OVERFLOW = Pattern.compile("rate limit|too many requests|throttl",
                                    Pattern.CASE_INSENSITIVE);

    public static boolean isContextOverflow(Throwable t) {
        // Match the RAW message, not the concise() one: the overflow hint may live outside error.message.
        String m = t != null ? unwrap(t).getMessage() : null;
        return m != null && CONTEXT_OVERFLOW.matcher(m).find() && !NOT_OVERFLOW.matcher(m).find();
    }

    /** Whether {@code msg} names one of {@code codes} as a number of its own, not as digits inside a longer one. */
    public static boolean hasStatusCode(String msg, int... codes) {
        for (int code : codes) {
            var m = Pattern.compile("(?<!\\d)" + code + "(?!\\d)").matcher(msg);
            if (m.find())
                return true;
        }
        return false;
    }

    // Hard quota/billing/subscription-cap failures: a 429 (or gateway error) that will NOT clear by retrying. The
    // account is out of credits or over a plan limit. Checked BEFORE the retryable patterns so it surfaces immediately
    // instead of burning the whole retry budget on backoff.
    // NB: bare "quota exceeded" is deliberately NOT here. Gemini/Vertex RESOURCE_EXHAUSTED uses it for per-minute rate
    // quotas that DO clear on retry (see isRetryableDetectsTransientErrors). Only unambiguously-hard billing/plan-cap
    // wording goes here.
    private static final List<String> NON_RETRYABLE = List.of("insufficient_quota", "out of budget", "billing",
                                    "monthly usage limit reached", "available balance", "gousagelimiterror",
                                    "freeusagelimiterror",
                                    // bad credentials never heal on retry; providers word them without a status code
                                    // (OpenAI "incorrect api key", Anthropic "authentication_error", Gemini "api key
                                    // not valid"), so name them or a dead key silently backs off for minutes
                                    "invalid_api_key", "incorrect api key", "invalid api key", "api key not valid",
                                    "authentication_error", "unauthorized",
                                    // ChatGPT plan caps through Codex: a 429 that resets in hours, not seconds
                                    "usage_limit_reached", "usage_limit_exceeded", "usage_not_included");

    // Transient failures worth retrying: throttles, 5xx, transport drops, and premature stream endings that typically
    // clear on a fresh request. Substrings are matched against the lower-cased message.
    private static final List<String> RETRYABLE = List.of(
                                    // throttling / capacity
                                    "rate limit", "rate_limit", "ratelimit", "too many requests", "overloaded",
                                    "capacity", "resource_exhausted", "resource exhausted",
                                    // 5xx / server-side transient
                                    "server error", "internal error", "temporarily unavailable", "service unavailable",
                                    "provider returned error",
                                    // network / transport drops
                                    "timeout", "timed out", "connection reset", "connection refused", "connection lost",
                                    "network error", "other side closed", "fetch failed", "upstream connect",
                                    "reset before headers", "socket hang up",
                                    // premature stream endings + explicit mid-stream retry guidance
                                    "ended without", "stream ended before message_stop",
                                    "stream ended before a terminal response event",
                                    "http2 request did not get a response", "retry delay", "you can retry your request",
                                    "try your request again", "please retry your request");

    public static boolean isRetryable(Throwable ex) {
        if (ex == null)
            return false;
        Throwable unwrapped = unwrap(ex);
        String msg = unwrapped.getMessage() != null ? unwrapped.getMessage().toLowerCase() : "";

        if (hasStatusCode(msg, 400, 401, 403, 404, 413))
            return false;
        if (isContextOverflow(unwrapped))
            return false;
        if (containsAny(msg, NON_RETRYABLE)) // hard quota/billing, retrying won't help, fail fast
            return false;

        // Status codes as numbers of their own: "max_tokens: 65000 > 64000" holds a 500 only as digits.
        return containsAny(msg, RETRYABLE) || hasStatusCode(msg, 429, 500, 502, 503, 504, 520, 522, 524, 529)
                                        || unwrapped instanceof IOException || unwrapped instanceof TimeoutException;
    }

    private static boolean containsAny(String haystack, List<String> needles) {
        for (String needle : needles)
            if (haystack.contains(needle))
                return true;
        return false;
    }

    /** Default cap for backoff waits, so a long server-requested or computed delay can't stall a turn/loop forever. */
    public static final long MAX_BACKOFF_MS = 60_000L;

    /** Exponential backoff in ms: {@code baseMs * 2^attempt} (0-based), capped at {@code capMs}. */
    public static long backoffMs(long baseMs, int attempt, long capMs) {
        if (attempt <= 0)
            return Math.min(baseMs, capMs);
        if (attempt >= 62) // the cap dominates long before this; guard the shift from overflow
            return capMs;
        return Math.min(baseMs << attempt, capMs);
    }

}
