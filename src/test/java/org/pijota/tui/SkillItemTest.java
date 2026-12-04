package org.pijota.tui;

import org.pijota.extensions.skills.SkillLoader;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SkillItemTest {
    private static SkillItem item(String description, Path source) {
        return SkillItem.of(new SkillLoader.Skill("ponytail", description, "", source));
    }

    @Test
    void theRowSaysTheFirstSentenceAndTheDetailsTheRest() {
        var item = item(" Forces the laziest solution.\n  Use on ANY coding task. ", Path.of("/x/SKILL.md"));
        assertEquals("Forces the laziest solution.", item.detailText());
        assertEquals("Forces the laziest solution. Use on ANY coding task.", item.details().text(),
                                        "one paragraph, however the YAML folded it");
        assertEquals("/x/SKILL.md", item.details().meta());
        assertEquals("Edits settings.json and skills", item("Edits settings.json and skills", null).detailText(),
                                        "a dot inside a word ends nothing");
    }

    @Test
    void searchFindsWordsOfTheDescriptionToo() {
        assertTrue(item("Writes commit messages.", null).searchText().contains("commit"));
    }

    @Test
    void aBuiltInSaysSoRatherThanAPathThatDoesNotExist() {
        assertEquals("built-in", item("x", Path.of("(built-in)", "pijota.md")).details().meta());
    }

    @Test
    void nothingFromTheFileReachesTheTerminalRaw() {
        var item = item("Clears \u001B[2Jthe screen.", null);
        assertFalse(item.details().text().contains("\u001B"), item.details().text());
        assertFalse(item.detailText().contains("\u001B"));
    }

    @Test
    void completesAfterSkillColon() {
        var registry = new SlashCommandRegistry(java.util.List.of(),
                                        java.util.List.of(item("Lazy mode.", null).completion()));
        assertEquals(java.util.List.of("/skill:ponytail"), registry.complete("/skill:po"));
        assertFalse(registry.complete("/po").contains("/skill:ponytail"), "not in the menu every / opens");
    }
}
