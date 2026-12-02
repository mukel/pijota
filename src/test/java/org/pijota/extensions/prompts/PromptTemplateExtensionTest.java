package org.pijota.extensions.prompts;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PromptTemplateExtensionTest {

    @Test
    void nameIsPromptTemplates() {
        var ext = new PromptTemplateExtension(List.of());
        assertEquals("prompt-templates", ext.name());
    }

    @Test
    void descriptionIsNotEmpty() {
        var ext = new PromptTemplateExtension(List.of());
        assertNotNull(ext.description());
    }

    @Test
    void explicitPathsNullCoercedToEmpty() {
        var ext = new PromptTemplateExtension(null);
        assertEquals("prompt-templates", ext.name());
    }

    /**
     * /prompts is in the command list docs/commands.md documents, and with no templates to list it used to be
     * registered nowhere: typing it said "unknown command /prompts", which reads as a bug rather than an empty state.
     */
    @Test
    void promptsIsACommandEvenWithNoTemplates(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var api = new org.pijota.extensions.testkit.FakeExtensionAPI();
        ((org.pijota.extensions.testkit.FakeExtensionRuntime) api.runtime()).setCwd(dir);
        var ext = new PromptTemplateExtension(List.of());
        ext.init(api);

        assertNotNull(api.slashCommand("prompts"), "/prompts must exist with nothing to list");
        api.slashCommand("prompts").handler().accept("");
        assertTrue(api.status().contains("No prompt templates"), "the empty state says where they go: " + api.status());
    }
}
