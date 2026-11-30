package org.pijota.llm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The LLM timeout knobs expose positive durations and honor their system-property overrides. */
class LlmTimeoutsTest {

    @Test
    void defaultsArePositiveDurations() {
        assertTrue(LlmTimeouts.request("gpt-6.2-sol").toSeconds() > 0);
        assertTrue(LlmTimeouts.connect().toSeconds() > 0);
    }

    @Test
    void requestTimeoutHonorsTheSystemProperty() {
        System.setProperty("pijota.llm.request-timeout", "90");
        try {
            assertEquals(90, LlmTimeouts.request("gpt-6.2-sol").toSeconds());
        } finally {
            System.clearProperty("pijota.llm.request-timeout");
        }
    }

    @Test
    void firstTokenDefaultsShorterThanTheRequestTimeout() {
        assertTrue(LlmTimeouts.firstToken("gpt-6.2-sol").toSeconds() > 0);
        assertTrue(LlmTimeouts.firstToken("gpt-6.2-sol").toSeconds() < LlmTimeouts.request("gpt-6.2-sol").toSeconds(),
                                        "silence must be given up on before a stream that is arriving");
    }

    @Test
    void firstTokenHonorsTheSystemProperty() {
        System.setProperty("pijota.llm.first-token-timeout", "12");
        try {
            assertEquals(12, LlmTimeouts.firstToken("gpt-6.2-sol").toSeconds());
        } finally {
            System.clearProperty("pijota.llm.first-token-timeout");
        }
    }

    /**
     * A silence deadline longer than the total would never fire: the request timeout would settle the stream first, and
     * the knob would look like it did nothing. Clamped, so lowering the request timeout lowers this with it.
     */
    @Test
    void firstTokenNeverOutlastsTheRequestTimeout() {
        System.setProperty("pijota.llm.request-timeout", "20");
        System.setProperty("pijota.llm.first-token-timeout", "300");
        try {
            assertEquals(20, LlmTimeouts.firstToken("gpt-6.2-sol").toSeconds());
        } finally {
            System.clearProperty("pijota.llm.request-timeout");
            System.clearProperty("pijota.llm.first-token-timeout");
        }
    }

    /**
     * DeepSeek and Gemini go quiet for minutes on healthy requests (DeepSeek's queue, Gemini thinking before a large
     * tool call), on whichever host serves them; abandoning them at the usual deadlines retried requests about to
     * answer.
     */
    @Test
    void deepSeekAndGeminiAreGivenLongerToStartAndToPause() {
        for (String model : new String[] {"deepseek-flash", "deepseek/deepseek-v4-pro", "gemini-4-argon"}) {
            assertEquals(600, LlmTimeouts.firstToken(model).toSeconds(), model);
            assertEquals(900, LlmTimeouts.request(model).toSeconds(), model);
        }
        assertEquals(60, LlmTimeouts.firstToken("claude-opus-5-5").toSeconds());
        assertEquals(300, LlmTimeouts.request("claude-opus-5-5").toSeconds());
        System.setProperty("pijota.llm.first-token-timeout", "30");
        try {
            assertEquals(30, LlmTimeouts.firstToken("deepseek-flash").toSeconds(), "an explicit setting still wins");
        } finally {
            System.clearProperty("pijota.llm.first-token-timeout");
        }
    }
}
