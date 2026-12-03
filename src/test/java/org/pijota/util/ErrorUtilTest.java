package org.pijota.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class ErrorUtilTest {

    /**
     * The same fact is spelled {@code api key}, {@code api-key}, {@code api_key} or {@code x-api-key}, and matching one
     * spelling missed Anthropic's {@code invalid x-api-key}: a bad Anthropic key printed the provider's words with no
     * way to fix it.
     */
    @Test
    void theAuthHintSurvivesEverySpellingOfApiKey() {
        for (String said : new String[] {"invalid x-api-key", // Anthropic
                "x-api-key header is required", // Anthropic, no key at all
                "incorrect api key provided", // OpenAI
                "invalid_api_key", // OpenAI, machine form
                "API key not valid", // Gemini
                "Authentication Fails, Your api key: *** is invalid", // DeepSeek
                "authentication_error", // Anthropic's error type
                "Unauthorized"}) { // generic
            String hint = ErrorUtil.hint(new IllegalStateException(said), "anthropic");
            assertTrue(hint.contains("login anthropic"), said + " -> " + hint);
        }
        // Quota and network wording is spelled variously too, and must not be mistaken for an auth problem.
        assertTrue(ErrorUtil.hint(new IllegalStateException("insufficient_quota"), "x").contains("credit"));
        assertTrue(ErrorUtil.hint(new IllegalStateException("insufficient-quota"), "x").contains("credit"));
        assertTrue(ErrorUtil.hint(new java.net.ConnectException(), "x").contains("network"));
        assertEquals("", ErrorUtil.hint(new IllegalStateException("something else"), "x"));
    }

    @Test
    void messagelessNetworkErrorsBecomeActionableText() {
        // a bare "ConnectException" tells a user nothing. message() should explain it
        String connect = ErrorUtil.message(new ConnectException());
        assertFalse(connect.equals("ConnectException"), connect);
        assertTrue(connect.toLowerCase().contains("connect") || connect.toLowerCase().contains("reach"), connect);
        // unwraps wrappers too (the agent loop completes the future with a CompletionException)
        String wrapped = ErrorUtil.message(new CompletionException(new ConnectException()));
        assertEquals(connect, wrapped);
        // a timeout reads as a timeout, not the class name
        assertTrue(ErrorUtil.message(new HttpTimeoutException("")).toLowerCase().contains("time"),
                                        "timeouts should mention time");
        // the stream safety-net's bare java.util.concurrent.TimeoutException also reads as a timeout, not the class
        // name
        String stall = ErrorUtil.message(new TimeoutException());
        assertNotEquals("TimeoutException", stall, stall);
        assertTrue(stall.toLowerCase().contains("time"), stall);
    }

    @Test
    void unwrapPeelsCompletionAndExecutionExceptions() {
        var cause = new RuntimeException("real");
        var wrapped = new CompletionException(new ExecutionException(cause));

        assertEquals(cause, ErrorUtil.unwrap(wrapped));
    }

    @Test
    void messageStripsApiKeysAndSecrets() {
        var t = new RuntimeException("api key: sk-abc123def456 secret info");

        var msg = ErrorUtil.message(t);
        assertFalse(msg.contains("abc123"));
        assertTrue(msg.contains("***"));
    }

    @Test
    void messageSanitizesAuthorizationHeaders() {
        var t = new RuntimeException("Authorization: Bearer token-secret-xyz response");

        var msg = ErrorUtil.message(t);
        assertFalse(msg.contains("token-secret"));
        assertTrue(msg.contains("***"));
    }

    @Test
    void isContextOverflowDetectsKnownPatterns() {
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("context_length_exceeded")));
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("maximum context length")));
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("prompt is too long")));
    }

    /**
     * llama.cpp-shaped local servers never say "context": they derive the output budget as n_ctx minus the prompt and
     * report the subtraction going negative. pijota sends no max_tokens on this wire format, so the server computed it.
     */
    @Test
    void isContextOverflowDetectsLocalServerWording() {
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException(
                                        "{\"error\":{\"message\":\"Invalid argument: max_tokens must be non-negative\","
                                                                        + "\"type\":\"invalid_request_error\"}}")));
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("prompt exceeds context of 4096")));
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("input is larger than the context window")));
    }

    /** Overflow is not retryable: the same request fails the same way, so backoff only wastes the budget. */
    @Test
    void localServerOverflowIsNotRetried() {
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("Invalid argument: max_tokens must be non-negative")));
    }

    @Test
    void isContextOverflowReturnsFalseForRegularErrors() {
        assertFalse(ErrorUtil.isContextOverflow(new RuntimeException("network timeout")));
        assertFalse(ErrorUtil.isContextOverflow(null));
    }

    @Test
    void isRetryableDetectsTransientErrors() {
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("rate limit exceeded")));
        assertTrue(ErrorUtil.isRetryable(new IOException("connection reset")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("503 server error")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("RESOURCE_EXHAUSTED: quota exceeded"))); // Gemini/Vertex
    }

    @Test
    void isRetryableRejectsAuthAndContextOverflowErrors() {
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("401 unauthorized")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("context_length_exceeded")));
        assertFalse(ErrorUtil.isRetryable(null));
    }

    @Test
    void isRetryableRejectsHardQuotaAndBillingLimits() {
        // A 429 that won't clear by retrying. Surface it immediately instead of burning the retry budget.
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("429 insufficient_quota: check your billing")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("You are out of budget")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("Monthly usage limit reached")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("enable available balance to continue")));
    }

    @Test
    void isRetryableDetectsPrematureStreamEndingsAndRetryHints() {
        // Provider-specific transient stream aborts + explicit mid-stream retry guidance.
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("Anthropic stream ended before message_stop")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("stream ended before a terminal response event")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("http2 request did not get a response")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("An error occurred. You can retry your request.")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("504 gateway timeout")));
    }

    @Test
    void messageFallsBackToClassNameWhenMissing() {
        var t = new RuntimeException();
        assertEquals("RuntimeException", ErrorUtil.message(t));
    }

    @Test
    void sanitizeHandlesNull() {
        assertEquals("", ErrorUtil.sanitize(null));
    }

    @Test
    void isRetryableRecognizesIoAndTimeoutExceptions() {
        assertTrue(ErrorUtil.isRetryable(new TimeoutException("timed out")));
        assertTrue(ErrorUtil.isRetryable(new IOException("boom")));
    }

    @Test
    void isRetryableStatusCodeBoundaries() {
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("server error 1401")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("server error 401x")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("401 unauthorized")));
    }

    @Test
    void unwrapReturnsNonWrappedException() {
        var ex = new RuntimeException("plain");
        assertEquals(ex, ErrorUtil.unwrap(ex));
    }

    @Test
    void isRetryableMatchesTransientKeywords() {
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("connection refused")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("502 bad gateway")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("503 service unavailable")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("internal error")));
    }

    @Test
    void isContextOverflowMatchesTooLong() {
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("reduce the length")));
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException("Prompt too long")));
    }

    /** Each provider's own words for "the prompt did not fit"; a miss fails the turn instead of compacting. */
    @Test
    void isContextOverflowKnowsEachProvidersWording() {
        for (String m : List.of("Your request exceeded model token limit: 262144 (requested: 270001)", // Kimi
                                        "The input token count (1196265) exceeds the maximum number of tokens allowed "
                                                                        + "(1048575)", // Gemini
                                        "This model's maximum prompt length is 131072 but the request contains 537812 tokens",
                                        "the request exceeds the available context size, try increasing it", // llama.cpp
                                        "tokens to keep from the initial prompt is greater than the context length",
                                        "The input (300000 tokens) is longer than the model's context length (262144 tokens).",
                                        "input length and `max_tokens` exceed context limit: 180000 + 32768 > 200000",
                                        "Your input exceeds the context window of this model", // OpenAI
                                        "{\"type\":\"error\",\"error\":{\"type\":\"request_too_large\"}}"))
            assertTrue(ErrorUtil.isContextOverflow(new RuntimeException(m)), m);
    }

    /** A throttle that words itself like an overflow is a throttle: compacting would throw context away for nothing. */
    @Test
    void aThrottleIsNotAnOverflow() {
        assertFalse(ErrorUtil.isContextOverflow(new RuntimeException(
                                        "ThrottlingException: Too many tokens, please wait. Rate limit")));
        assertFalse(ErrorUtil.isContextOverflow(new RuntimeException("Too many requests: token limit exceeded")));
    }

    /** "500" inside "65000" is not a server error, and a 400 must not be retried five times because of it. */
    @Test
    void statusCodesAreMatchedAsNumbersNotDigitRuns() {
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("max_tokens: 65000 > 64000, the model's limit")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException("request id 4291 rejected: bad schema")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("HTTP 529: overloaded")));
        assertTrue(ErrorUtil.isRetryable(new RuntimeException("status 503")));
        assertTrue(ErrorUtil.hasStatusCode("got 1400 then 400", 400), "a later standalone occurrence still counts");
    }

    /** A ChatGPT plan cap resets in hours; backing off for a minute first only delays saying so. */
    @Test
    void codexUsageLimitsFailFast() {
        assertFalse(ErrorUtil.isRetryable(new RuntimeException(
                                        "Codex request failed: HTTP 429 - {\"error\":{\"type\":\"usage_limit_reached\","
                                                                        + "\"message\":\"The usage limit has been reached\"}}")));
        assertFalse(ErrorUtil.isRetryable(new RuntimeException(
                                        "HTTP 429 - subscription_sharing_workplace_individual_usage_limit_exceeded")));
    }

    @Test
    void messageExtractsErrorFromNestedProviderJson() {
        // Codex/OpenAI "response.failed" blob that echoes the whole request. Must not dump it all.
        String blob = "{\"type\":\"response.failed\",\"response\":{\"id\":\"resp_abc\",\"status\":\"failed\","
                                        + "\"error\":{\"code\":\"server_is_overloaded\",\"message\":\"Our servers are currently "
                                        + "overloaded. Please try again later.\"},\"instructions\":\"You are pijota, a very long "
                                        + "system prompt that should never reach the terminal...\"}}";
        String msg = ErrorUtil.message(new RuntimeException(blob));
        assertEquals("Our servers are currently overloaded. Please try again later. (server_is_overloaded)", msg);
        assertFalse(msg.contains("You are pijota"), "the echoed system prompt must be stripped");
    }

    @Test
    void messageExtractsTopLevelOpenAiErrorObject() {
        String blob = "{\"error\":{\"message\":\"Invalid API key\",\"type\":\"invalid_request_error\"}}";
        assertEquals("Invalid API key", ErrorUtil.message(new RuntimeException(blob)));
    }

    @Test
    void messageHandlesErrorAsPlainString() {
        assertEquals("boom", ErrorUtil.message(new RuntimeException("{\"error\":\"boom\"}")));
    }

    @Test
    void messageLeavesPlainTextUnchanged() {
        assertEquals("connection reset by peer", ErrorUtil.message(new RuntimeException("connection reset by peer")));
    }

    @Test
    void messageTruncatesHugeNonJsonText() {
        String huge = "x".repeat(5000);
        String msg = ErrorUtil.message(new RuntimeException(huge));
        assertTrue(msg.length() < huge.length());
        assertTrue(msg.endsWith("… (truncated)"));
    }

    @Test
    void messageStillRedactsSecretsAfterExtraction() {
        String blob = "{\"error\":{\"message\":\"bad key sk-abcdef123456 supplied\"}}";
        String msg = ErrorUtil.message(new RuntimeException(blob));
        assertTrue(msg.contains("sk-***"), msg);
        assertFalse(msg.contains("sk-abcdef123456"));
    }

    @Test
    void contextOverflowStillDetectedFromNestedJson() {
        String blob = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"This model's maximum context "
                                        + "length is 128000 tokens.\"}}";
        assertTrue(ErrorUtil.isContextOverflow(new RuntimeException(blob)));
    }

    /** Esc during /compact cancels the summary; the report says so in words, not with a class name. */
    @Test
    void aCancellationReadsAsAnInterrupt() {
        assertEquals("interrupted", ErrorUtil.message(new java.util.concurrent.CompletionException(
                                        new java.util.concurrent.CancellationException())));
    }

    /**
     * A bad credential is a dead end without the command that fixes it, and only the terminal said so. The hint is now
     * one answer for every frontend, and it says nothing where nothing helps.
     */
    @Test
    void theHintNamesTheFixForTheFailuresAUserCanFix() {
        String auth = ErrorUtil.hint(new IllegalStateException("Authentication Fails, Your api key: *** is invalid"),
                                        "deepseek");
        assertTrue(auth.contains("login deepseek"), auth);
        assertTrue(auth.contains("pj login deepseek"), "a command the user can type, named as installed: " + auth);
        assertTrue(ErrorUtil.hint(new IllegalStateException("unauthorized"), "deepseek", "/login")
                                        .contains("`/login deepseek`"), "the terminal signs in without a restart");

        String noProvider = ErrorUtil.hint(new IllegalStateException("unauthorized"), null);
        assertTrue(noProvider.contains("pj login") || noProvider.contains("API key"), noProvider);

        String credit = ErrorUtil.hint(new IllegalStateException("insufficient_quota: out of budget"), "openai");
        assertTrue(credit.contains("credit") || credit.contains("billing"), credit);

        String network = ErrorUtil.hint(new ConnectException(), "deepseek");
        assertTrue(network.contains("network") || network.contains("base URL"), network);

        assertEquals("", ErrorUtil.hint(new IllegalStateException("something else entirely"), "deepseek"),
                                        "no invented advice for the rest");
        assertTrue(ErrorUtil.hint(new java.util.concurrent.CompletionException(
                                        new IllegalStateException("invalid_api_key")), "x").contains("login x"),
                                        "unwrapped like message()");
    }
}
