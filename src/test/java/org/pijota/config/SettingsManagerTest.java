package org.pijota.config;

import org.pijota.util.PijotaHome;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SettingsManagerTest {

    private static SettingsManager managerWith(AppConfig config) {
        return new SettingsManager(config, c -> {});
    }

    @Test
    void constructionNeverPersistsSettings() {
        // Guards against the footgun where startup rewrote settings.json every launch (project_dir auto-save),
        // risking clobbering the user's file. project_dir is resolved in-memory; nothing is written on construction.
        var saves = new AtomicInteger();
        var sm = new SettingsManager(new AppConfig(), c -> saves.incrementAndGet()); // project_dir unset
        assertEquals(0, saves.get(), "constructing a SettingsManager must not write settings.json");
        assertNotNull(sm.projectDir(), "project_dir is still resolved on demand");
    }

    @Test
    void defaultConfigContextFilesEnabled() {
        var sm = managerWith(new AppConfig());
        assertTrue(sm.contextFilesEnabled());
    }

    @Test
    void setContextFilesEnabledPropagates() {
        var sm = managerWith(new AppConfig());
        sm.setContextFilesEnabled(false);
        assertFalse(sm.contextFilesEnabled());
        assertFalse(sm.config().contextFiles());
    }

    @Test
    void setThinkingLevel() {
        var sm = managerWith(new AppConfig());
        sm.setThinkingLevel("high");
        assertEquals("high", sm.config().thinkingLevel());
    }

    @Test
    void setHideThinking() {
        var sm = managerWith(new AppConfig());
        sm.setHideThinking(true);
        assertTrue(sm.config().hideThinking());
    }

    @Test
    void setQuietStartup() {
        var sm = managerWith(new AppConfig());
        sm.setQuietStartup(true);
        assertTrue(sm.config().quietStartup());
    }

    @Test
    void compactionEnabledDefaultTrue() {
        var sm = managerWith(new AppConfig());
        assertTrue(sm.compactionEnabled());
    }

    @Test
    void setCompactionEnabled() {
        var sm = managerWith(new AppConfig());
        sm.setCompactionEnabled(false);
        assertFalse(sm.compactionEnabled());
    }

    @Test
    void pathDisplayDefaultsToCompact() {
        var sm = managerWith(new AppConfig());
        assertEquals(PathDisplay.COMPACT, sm.pathDisplay());
    }

    @Test
    void maxTurnsDefaultsWhenUnset() {
        assertEquals(AppConfig.DEFAULT_MAX_TURNS, managerWith(new AppConfig()).maxTurns());
    }

    @Test
    void maxTurnsHonorsConfigIncludingZeroForUnlimited() {
        assertEquals(7, managerWith(new AppConfig().toBuilder().maxTurns(7).build()).maxTurns());
        assertEquals(0, managerWith(new AppConfig().toBuilder().maxTurns(0).build()).maxTurns()); // 0 = unlimited
    }

    @Test
    void setPathDisplayPersistsMode() {
        var sm = managerWith(new AppConfig());
        sm.setPathDisplay(PathDisplay.NAME);
        assertEquals(PathDisplay.NAME, sm.pathDisplay());
    }

    @Test
    void sessionDirDefault() {
        var sm = managerWith(new AppConfig());
        var dir = sm.sessionDir();
        assertTrue(dir.startsWith(PijotaHome.dir()), dir + " should sit under " + PijotaHome.dir());
    }

    @Test
    void sessionDirCustom() {
        var config = new AppConfig(null, null, null, null, null, null, "/custom/sessions", null, null, null, null, null,
                                        false, false, null, null, null, null, null, List.of(), Map.of(), null);
        var sm = managerWith(config);
        assertEquals(Path.of("/custom/sessions"), sm.sessionDir());
    }

    @Test
    void configHome() {
        var sm = managerWith(new AppConfig());
        assertEquals(PijotaHome.dir(), sm.configHome(), "the manager's home is the process's home");
    }

    @Test
    void requiresApiKeyForKnownProvider() {
        assertTrue(SettingsManager.requiresApiKey("openai"));
        assertTrue(SettingsManager.requiresApiKey("anthropic"));
    }

    @Test
    void requiresApiKeyForUnknownProviderReturnsFalse() {
        assertFalse(SettingsManager.requiresApiKey("nonexistent-provider"));
    }

    @Test
    void apiKeyHintReturnsEnvVarName() {
        var hint = managerWith(new AppConfig()).apiKeyHint("anthropic");
        assertTrue(hint.contains("API_KEY"));
    }

    @Test
    void effectiveShellPathUsesConfig() {
        var config = new AppConfig(null, null, null, null, "/bin/zsh", null, null, null, null, null, null, null, false,
                                        false, null, null, null, null, null, List.of(), Map.of(), null);
        var sm = managerWith(config);
        assertEquals("/bin/zsh", sm.effectiveShellPath());
    }

    @Test
    void effectiveShellPathFallbackToDefault() {
        var sm = managerWith(new AppConfig());
        assertNotNull(sm.effectiveShellPath());
        assertFalse(sm.effectiveShellPath().isBlank());
    }

    @Test
    void saveDoesNotThrowWithMockStore() {
        var recorded = new AppConfig[1];
        var sm = new SettingsManager(new AppConfig(), c -> recorded[0] = c);
        sm.save();
        assertNotNull(recorded[0]);
    }

    @Test
    void saveApiKeyUpdatesConfigAndCallsOnSave() throws Exception {
        var recorded = new AppConfig[1];
        var sm = new SettingsManager(new AppConfig(), c -> recorded[0] = c);
        sm.saveApiKey("openai", "sk-123", "gpt-4");
        assertNotNull(recorded[0]);
        assertEquals("sk-123", recorded[0].apiKeys().get("openai"));
    }

    @Test
    void removeApiKeyUpdatesConfigAndCallsOnSave() throws Exception {
        var config = new AppConfig().withApiKey("openai", "sk-123");
        var recorded = new AppConfig[1];
        var sm = new SettingsManager(config, c -> recorded[0] = c);
        sm.removeApiKey("openai");
        assertTrue(recorded[0].apiKeys().isEmpty() || !recorded[0].apiKeys().containsKey("openai"));
    }

    @Test
    void setDefaultModelForProviderCallsOnSave() throws Exception {
        var recorded = new AppConfig[1];
        var sm = new SettingsManager(new AppConfig(), c -> recorded[0] = c);
        sm.setDefaultModelForProvider("openai", "gpt-4o");
        assertNotNull(recorded[0]);
    }

    @Test
    void requiresApiKeyForOAuthProvider() {
        assertTrue(SettingsManager.requiresApiKey("openai-codex"));
    }

    @Test
    void resolveApiKeyReturnsEmptyForProviderWithoutKey() {
        var sm = managerWith(new AppConfig());
        assertEquals("", sm.resolveApiKey("local"));
    }

    @Test
    void resolveApiKeyReturnsStoredKey() {
        var sm = managerWith(new AppConfig().withApiKey("openai", "sk-stored"));
        assertEquals("sk-stored", sm.resolveApiKey("openai"));
    }

    @Test
    void resolveApiKeyReturnsNullWhenNoKeyAvailable() {
        var sm = managerWith(new AppConfig());
        assertNull(sm.resolveApiKey("openai"));
    }

    @Test
    void effectiveShellPathFallsBackToShellEnvironmentVariable() {
        var config = new AppConfig(null, null, null, null, null, null, null, null, null, null, null, null, false, false,
                                        null, null, null, null, null, List.of(), Map.of(), null);
        var sm = managerWith(config);
        String expected = System.getenv().getOrDefault("SHELL", "/bin/bash");
        assertEquals(expected, sm.effectiveShellPath());
    }

    @Test
    void apiKeyHintFallsBackToConventionForUnknownProvider() {
        var sm = managerWith(new AppConfig());
        assertEquals("MY_PROVIDER_API_KEY", sm.apiKeyHint("my-provider"));
    }

    @Test
    void projectDirUsesExplicitConfig() {
        var config = new AppConfig().withProjectDir("/explicit/repo");
        var sm = managerWith(config);
        assertEquals("/explicit/repo", sm.projectDir());
    }

    /**
     * The warning names what the file says, not only what it should have said. Listing the legal values alone sends the
     * reader back to their own file to work out which of them they missed.
     */
    @Test
    void aBadEnumSettingNamesTheValueTheUserActuallyWrote() {
        var config = org.pijota.util.Util.MAPPER.convertValue(java.util.Map.of("default_project_trust", "trusted"),
                                        AppConfig.class);

        var warnings = SettingsManager.validate(config);

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("\"trusted\""), warnings.getFirst());
        assertTrue(warnings.getFirst().contains("ask, always, or never"), warnings.getFirst());
    }

    /**
     * These print to stderr before there is any terminal handling to pass them through, and the text is the user's. An
     * ESC in a mistyped setting would be a command, not a character, on the very line complaining about it.
     */
    @Test
    void aSettingValueCannotRepaintTheTerminalItIsReportedOn() {
        var config = org.pijota.util.Util.MAPPER.convertValue(
                                        java.util.Map.of("path_display", "\u001b[31mred\u0007" + "x".repeat(80)),
                                        AppConfig.class);

        String warning = SettingsManager.validate(config).getFirst();

        assertFalse(warning.contains("\u001b"), "no escape reaches the terminal: " + warning);
        assertFalse(warning.contains("\u0007"), "nor a bell");
        assertTrue(warning.contains("?"), "controls are shown as ? so the value is still recognisable");
        assertTrue(warning.contains("…"), "and a long value is cut: " + warning);
        assertTrue(warning.length() < 140, "bounded: " + warning.length());
    }

    /**
     * Explicit beats ambient. $EDITOR belongs to the shell and is usually whatever that user wants for git; the setting
     * was written down for pijota, so it is asked first.
     */
    @Test
    void theEditorSettingBeatsTheAmbientEnvironment() {
        var withSetting = new SettingsManager(org.pijota.util.Util.MAPPER.convertValue(Map.of("editor", "  hx  "),
                                        AppConfig.class), c -> {});
        assertEquals("hx", withSetting.effectiveEditor(), "trimmed, and preferred over $VISUAL/$EDITOR");

        var withoutSetting = new SettingsManager(new AppConfig(), c -> {});
        String fallback = withoutSetting.effectiveEditor();
        String ambient = System.getenv("VISUAL") != null ? System.getenv("VISUAL") : System.getenv("EDITOR");
        assertEquals(ambient != null && !ambient.isBlank() ? ambient.trim() : "vi", fallback,
                                        "with no setting it is the environment's, or the per-OS default");
    }

    @Test
    void resolveApiKeyReadsOAuthStoreOnlyForOAuthProviders() {
        var store = new OAuthTokenStore();
        store.save("openai-codex", "oauth-codex", "ref", System.currentTimeMillis() + 60_000, null, null, null);
        store.save("openai", "oauth-openai-ignored", "ref", System.currentTimeMillis() + 60_000, null, null, null);
        try {
            var sm = managerWith(new AppConfig());
            assertEquals("oauth-codex", sm.resolveApiKey("openai-codex"));
            assertNull(sm.resolveApiKey("openai"), "non-OAuth provider must not consult auth.json");
        } finally {
            store.remove("openai-codex");
            store.remove("openai");
        }
    }
}
