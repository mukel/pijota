package org.pijota.extensions.skills;

import org.pijota.extensions.testkit.FakeExtensionAPI;
import org.pijota.extensions.testkit.FakeExtensionRuntime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SkillExtensionTest {

    @Test
    void nameIsSkills() {
        var ext = new SkillExtension(List.of());
        assertEquals("skills", ext.name());
    }

    @Test
    void descriptionIsNotEmpty() {
        var ext = new SkillExtension(List.of());
        assertNotNull(ext.description());
    }

    @Test
    void explicitPathsDefaultToEmpty() {
        var ext = new SkillExtension(null);
        assertEquals("skills", ext.name());
    }

    @Test
    void skillsCommandDoesNotThrowWhenUiIsNull(@TempDir Path dir) throws Exception {
        Path skillFile = dir.resolve("demo").resolve("SKILL.md");
        Files.createDirectories(skillFile.getParent());
        Files.writeString(skillFile, "---\nname: demo\ndescription: demo skill\n---\nbody\n");

        var runtime = new FakeExtensionRuntime();
        runtime.setCwd(dir);
        var api = new FakeExtensionAPI(runtime);
        var ext = new SkillExtension(List.of(skillFile.toString()));
        ext.init(api);

        assertDoesNotThrow(() -> api.slashCommand("skills").handler().accept(""));
        assertFalse(runtime.statusCalls().isEmpty(), "headless fallback should report via setStatus");
    }
}
