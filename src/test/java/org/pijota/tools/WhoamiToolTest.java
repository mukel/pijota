package org.pijota.tools;

import org.pijota.llm.ModelInfo;
import org.pijota.llm.ModelRegistry;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.pijota.testkit.ToolRunner.run;

class WhoamiToolTest {

    @Test
    void nameIsWhoami() {
        var tool = unknownModel();
        assertEquals("whoami", tool.name());
    }

    @Test
    void descriptionIsNotEmpty() {
        var tool = unknownModel();
        assertNotNull(tool.description());
        assertFalse(tool.description().isBlank());
    }

    @Test
    void schemaHasObjectType() {
        var tool = unknownModel();
        var schema = tool.schema();
        assertEquals("object", schema.get("type"));
    }

    @Test
    void executeWithoutModelInfoReturnsError() {
        var tool = unknownModel();
        var result = run(tool, Map.of(), "/cwd");
        assertTrue(result.isError());
        assertTrue(result.content().contains("not available"));
    }

    @Test
    void executeWithModelInfoReturnsDetails() {
        var oldModels = ModelRegistry.KNOWN_MODELS;
        try {
            ModelRegistry.KNOWN_MODELS = List.of(new ModelInfo("gpt-4o", "openai", "GPT-4o", 128_000));

            var tool = new WhoamiTool(() -> "openai", () -> "gpt-4o");
            var result = run(tool, Map.of(), "/cwd");

            assertFalse(result.isError());
            assertTrue(result.content().contains("gpt-4o"));
            assertTrue(result.content().contains("openai"));
            assertTrue(result.content().contains("GPT-4o"));
            assertTrue(result.content().contains("128000"));
        } finally {
            ModelRegistry.KNOWN_MODELS = oldModels;
        }
    }

    /**
     * The model is read when asked, so a switch after the tool was built is what it reports. Pushed state reached the
     * tool only from the terminal: a one-shot, the web UI, RPC and ACP all said "not available".
     */
    @Test
    void theModelIsReadWhenAskedNotWhenBuilt() {
        var model = new java.util.concurrent.atomic.AtomicReference<String>();
        var tool = new WhoamiTool(() -> "deepseek", model::get);
        model.set("deepseek-flash");
        assertTrue(run(tool, Map.of(), "/cwd").content().contains("deepseek-flash"));
    }

    @Test
    void defaultEnabledIsTrue() {
        var tool = unknownModel();
        assertTrue(tool.defaultEnabled());
    }

    /** A tool with no model to report, for what does not depend on one. */
    private static WhoamiTool unknownModel() {
        return new WhoamiTool(() -> null, () -> null);
    }
}
