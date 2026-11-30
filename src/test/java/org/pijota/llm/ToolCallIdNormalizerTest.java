package org.pijota.llm;

import org.pijota.config.ProviderCatalog;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;

import static org.junit.jupiter.api.Assertions.*;

class ToolCallIdNormalizerTest {

    private static String openaiProv;
    private static String anthropicProv;
    private static String unknownProv;

    @BeforeAll
    static void lookupProviders() {
        openaiProv = resolveOpenAiProvider();
        anthropicProv = "anthropic";
        unknownProv = "nonexistent-provider-xyz";
    }

    private static String resolveOpenAiProvider() {
        var provs = ProviderCatalog.providers();
        for (var p : provs) {
            if ("openai".equals(p.apiType()))
                return p.id();
        }
        return "deepseek";
    }

    @Test
    void normalizeOpenAiTruncatesTo40Chars() {
        var longId = "a".repeat(100);
        var result = ToolCallIdNormalizer.normalize(longId, openaiProv);
        assertTrue(result.length() <= 40);
    }

    @Test
    void normalizeAnthropicTruncatesTo64Chars() {
        var longId = "a".repeat(100);
        var result = ToolCallIdNormalizer.normalize(longId, anthropicProv);
        assertTrue(result.length() <= 64);
    }

    @Test
    void normalizeOpenAiStripsAfterPipe() {
        var result = ToolCallIdNormalizer.normalize("call_abc|something", openaiProv);
        assertEquals("call_abc", result);
    }

    @Test
    void normalizeReplacesControlChars() {
        var result = ToolCallIdNormalizer.normalize("hello\nworld", anthropicProv);
        assertFalse(result.contains("\n"));
        assertTrue(result.contains("_"));
    }

    @Test
    void normalizeBlankIdProducesFallback() {
        var result = ToolCallIdNormalizer.normalize("   ", openaiProv);
        assertFalse(result.isBlank());
        assertTrue(result.startsWith("call_"));
    }

    @Test
    void normalizeNullIdProducesFallback() {
        var result = ToolCallIdNormalizer.normalize(null, openaiProv);
        assertTrue(result.startsWith("call_"));
    }

    @Test
    void normalizeTrimsWhitespace() {
        var result = ToolCallIdNormalizer.normalize("  hello  ", anthropicProv);
        assertEquals("hello", result);
    }

    @Test
    void normalizePreservesAlphanumeric() {
        var result = ToolCallIdNormalizer.normalize("test_123-id", anthropicProv);
        assertEquals("test_123-id", result);
    }

    @Test
    void uniqueReturnsNormalizedWhenNoCollision() {
        var used = new LinkedHashSet<String>();
        var result = ToolCallIdNormalizer.unique("call_abc", anthropicProv, used);
        assertEquals("call_abc", result);
        assertTrue(used.contains("call_abc"));
    }

    @Test
    void uniqueWithCollisionAppendsSuffix() {
        var used = new LinkedHashSet<String>();
        used.add("call_abc");

        var result = ToolCallIdNormalizer.unique("call_abc", anthropicProv, used);
        assertNotEquals("call_abc", result);
        assertTrue(result.startsWith("call"));
        assertTrue(result.contains("_"));
    }

    @Test
    void uniqueOpenAirTruncates() {
        var used = new LinkedHashSet<String>();
        var longId = "a".repeat(80);
        var result = ToolCallIdNormalizer.unique(longId, openaiProv, used);
        assertTrue(result.length() <= 40);
    }

    @Test
    void normalizeOpenAiWithPipeAndLong() {
        var id = "call_very_long_name_that_exceeds_limit|extra_stuff";
        var result = ToolCallIdNormalizer.normalize(id, openaiProv);
        assertTrue(result.length() <= 40);
        assertFalse(result.contains("|"));
    }

    @Test
    void normalizePreservesHyphensAndUnderscores() {
        var result = ToolCallIdNormalizer.normalize("my-call_id", anthropicProv);
        assertEquals("my-call_id", result);
    }

    @Test
    void normalizeUnknownProviderDefaultsTo64() {
        var longId = "a".repeat(100);
        var result = ToolCallIdNormalizer.normalize(longId, unknownProv);
        assertTrue(result.length() <= 64);
    }

    /** An OpenAI-shaped route can end at Claude (OpenRouter), which accepts only [A-Za-z0-9_-]. */
    @Test
    void aKimiIdIsMadeSafeForAnOpenAiShapedRoute() {
        assertEquals("functions_bash_0", ToolCallIdNormalizer.normalize("functions.bash:0", "openrouter"));
    }

    /** Mistral takes exactly nine letters and digits, and the call and its result must still pair up. */
    @Test
    void mistralIdsAreNineAlphanumerics() {
        String id = ToolCallIdNormalizer.normalize("toolu_01ABCdef-ghi", "mistral");
        assertTrue(id.matches("[a-zA-Z0-9]{9}"), id);
        assertEquals(id, ToolCallIdNormalizer.normalize("toolu_01ABCdef-ghi", "mistral"), "deterministic");

        var used = new java.util.HashSet<String>();
        String first = ToolCallIdNormalizer.unique("same", "mistral", used);
        String second = ToolCallIdNormalizer.unique("same", "mistral", used);
        assertNotEquals(first, second);
        assertTrue(second.matches("[a-zA-Z0-9]{9}"), second);
    }
}
