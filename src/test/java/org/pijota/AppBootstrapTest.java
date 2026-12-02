package org.pijota;

import org.pijota.agent.SessionManager;
import org.pijota.cli.ArgParser;
import org.pijota.cli.Args;
import org.pijota.config.AppConfig;
import org.pijota.config.ProviderCatalog;
import org.pijota.config.SettingsManager;
import org.pijota.extensions.testkit.ExtensionJars;
import org.pijota.llm.ThinkingLevel;
import org.pijota.messages.Message;
import org.pijota.util.Cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AppBootstrapTest {

    /** Deleted after every test. These used to be hand-rolled temp dirs that nothing cleaned up. */
    @TempDir
    Path tempDir;

    private static SettingsManager settings(Path tmp, Map<String, String> aliases, String defaultModel) {
        var config = new AppConfig().withApiKey("openai", "sk-test").withDefaultProviderModel("openai", defaultModel)
                                        .withSessionDir(tmp.toString()).toBuilder().aliases(aliases).build();
        return new SettingsManager(config, ignored -> {});
    }

    /**
     * The first thing a new user ever sees. It used to be the bare line "Trust project resources in <path>? [y/N]",
     * printed before the banner: a security question asked of someone with no basis to answer it, defaulting to no, and
     * never saying what no costs. Declining is safe and almost invisible, which is exactly why it must be said --
     * otherwise the folder's agents and skills are quietly absent and read as a missing feature.
     */
    @Test
    void theTrustPromptIntroducesPijotaAndSaysWhatDecliningCosts() {
        String prompt = AppBootstrap.trustPrompt("/home/someone/project");

        assertTrue(prompt.contains("pijota "), "it must say what is asking: " + prompt);
        assertTrue(prompt.contains("/home/someone/project"), "it must name the folder: " + prompt);
        assertTrue(prompt.contains(".pijota/"), "it must say what 'project resources' means: " + prompt);
        assertTrue(prompt.contains("AGENTS.md"), prompt);
        assertTrue(prompt.contains("/trust"), "it must say the answer is changeable: " + prompt);
        assertTrue(prompt.contains("works normally"), "it must say declining is safe: " + prompt);
    }

    @Test
    void noToolsActivatesNothing() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");
        var result = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--no-tools", "--api-key", "sk-test"}),
                                        settings);
        // The tool policy registers everything but activates none. --no-tools disables all tools, bash included.
        assertTrue(result.tools().activeTools().isEmpty(),
                                        "--no-tools activates no tools: " + result.tools().activeTools());
    }

    @Test
    void noBuiltinExtensionsDropsShippedExtensionsButKeepsCoreTools() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");
        var result = AppBootstrap.bootstrap(ArgParser.parse(
                                        new String[] {"--no-builtin-extensions", "--api-key", "sk-test"}), settings);
        var active = result.tools().activeTools().stream().map(t -> t.name()).toList();
        assertTrue(active.contains("read"), "built-in TOOLS stay (separate axis from extensions): " + active);
        assertFalse(active.contains("task"), "shipped-extension tools go with -nbe: " + active);
        assertFalse(active.contains("goal_set"), active.toString());
    }

    @Test
    void noExtensionsDropsAllExtensionToolsButNotCoreTools() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");
        var result = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--no-extensions", "--api-key", "sk-test"}),
                                        settings);
        var active = result.tools().activeTools().stream().map(t -> t.name()).toList();
        assertTrue(active.contains("read"), active.toString());
        assertFalse(active.contains("task"), "-ne drops shipped extensions too: " + active);
    }

    /**
     * {@code --no-jobs} is a capability flag: its own help text names four tools. It used to withdraw the registry too,
     * which took Ctrl+B, /jobs and /kill away with it -- so the flag that stopped the model from backgrounding things
     * also stopped the user from doing it, and from stopping what was already running.
     */
    @Test
    void noJobsTakesTheModelsToolsAndLeavesTheUserTheirs() throws Exception {
        Path tmp = tempDir;
        var on = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--api-key", "sk-test"}),
                                        settings(tmp, Map.of(), "gpt-5.5"));
        assertNotNull(on.jobs(), "jobs on by default → registry wired");
        assertTrue(on.tools().activeToolNames().contains("jobs_run"), "the model can background commands");

        var off = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--no-jobs", "--api-key", "sk-test"}),
                                        settings(tmp, Map.of(), "gpt-5.5"));
        assertFalse(off.tools().activeToolNames().contains("jobs_run"), "--no-jobs takes the model's tools");
        assertNotNull(off.jobs(), "...and leaves the user Ctrl+B, /jobs and /kill");
    }

    @Test
    void variousFeatureFlagsStillProduceAWiredSession() throws Exception {
        for (String[] flags : new String[][] {{"--no-extensions"}, {"--no-skills"}, {"--no-prompt-templates"},
                {"--no-context-files"}, {"--no-session"}, {"--append-system-prompt", "EXTRA RULES"},
                {"--system-prompt", "CUSTOM"}, {"--tools", "read,bash"}, {"--continue"}, {"--recover"},
                {"--no-transcendence"}}) {
            Path tmp = tempDir;
            var args = new ArrayList<>(List.of("--api-key", "sk-test"));
            args.addAll(List.of(flags));
            var result = AppBootstrap.bootstrap(ArgParser.parse(args.toArray(new String[0])),
                                            settings(tmp, Map.of(), "gpt-5.5"));
            assertNotNull(result.session(), "session wired for flags " + Arrays.toString(flags));
            assertNotNull(result.extensions());
            assertNotNull(result.llm());
        }
    }

    @Test
    void enabledToolsRestrictsToolsToTheAllowlist() throws Exception {
        Path tmp = tempDir;
        var result = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--tools", "read", "--api-key", "sk-test"}),
                                        settings(tmp, Map.of(), "gpt-5.5"));
        assertTrue(result.tools().get("read").isPresent());
    }

    @Test
    void continueLoadsTheMostRecentSessionForTheCwd() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");
        // pre-create a session for the current cwd in the session dir, so --continue resolves + loads it
        var sm = new SessionManager(settings.sessionDir());
        String cwd = System.getProperty("user.dir");
        var file = sm.createSession(cwd);
        sm.saveMessages(file, List.of(new Message.User("a prior question"),
                                        new Message.Assistant("a prior answer", List.of(), "")), cwd);

        var result = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--continue", "--api-key", "sk-test"}),
                                        settings);

        assertTrue(result.session().messages().stream().anyMatch(
                                        m -> m instanceof Message.User u && u.content().contains("a prior question")),
                                        "the prior session is continued");
    }

    /** A continued session comes up on its own model and thinking level, unless the command line names them. */
    @Test
    void aContinuedSessionKeepsItsModelUnlessTheCommandLineNamesOne() throws Exception {
        var settings = settings(tempDir, Map.of(), "gpt-5.5");
        var sm = new SessionManager(settings.sessionDir());
        String cwd = System.getProperty("user.dir");
        var file = sm.createSession(cwd);
        sm.saveMessages(file, List.of(new Message.User("q"), new Message.Assistant("a", List.of(), "")), cwd);
        sm.appendModelChange(file, "openai", "gpt-6.1-terra", 0);
        sm.appendThinkingLevelChange(file, ThinkingLevel.HIGH.name());

        var kept = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--continue", "--api-key", "sk-test"}),
                                        settings);
        assertEquals("gpt-6.1-terra", kept.session().model(), "unnamed, the conversation's model");
        assertEquals(ThinkingLevel.HIGH, kept.llm().thinkingLevel(), "and its thinking level");

        var named = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--continue", "--model", "openai/gpt-6.2-sol",
                "--thinking", "low", "--api-key", "sk-test"}), settings);
        assertEquals("gpt-6.2-sol", named.session().model(), "named, the command line's");
        assertEquals(ThinkingLevel.LOW, named.llm().thinkingLevel(), "and its thinking level");
    }

    @Test
    void whoamiFlagRegistersTheWhoamiTool() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");
        var result = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--whoami", "--api-key", "sk-test"}),
                                        settings);
        assertTrue(result.tools().get("whoami").isPresent(), "--whoami opts the tool in");
    }

    /**
     * The self-rebuild's merge flags are read by AppBootstrap itself rather than by an extension, so the unknown-flag
     * check used to call them dead ("it does nothing") while the merge ran.
     */
    @Test
    void theSelfRebuildsMergeFlagsAreNotReportedAsUnknown() throws Exception {
        var saved = System.err;
        var captured = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            var settings = settings(tempDir, Map.of(), "gpt-5.5");
            AppBootstrap.bootstrap(ArgParser.parse(
                                            new String[] {"--transcend-merge-branch=qa/x", "--api-key", "sk-test"}),
                                            settings);
        } finally {
            System.setErr(saved);
        }
        String err = captured.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(err.contains("transcend-merge-branch"), err);
        assertFalse(err.contains("unknown option"), err);
    }

    @Test
    void explicitExtensionPathIsLoadedDuringBootstrap() throws Exception {
        Path tmp = tempDir;
        Path jar = ExtensionJars.serviceLoaderJar(tmp, "org.pijota.extensions.testkit.PathLoadedExtension");

        var result = AppBootstrap.bootstrap(ArgParser
                                        .parse(new String[] {"--extension", jar.toString(), "--api-key", "sk-test"}),
                                        settings(tmp, Map.of(), "gpt-5.5"));

        assertTrue(result.extensions().slashCommands().stream().anyMatch(c -> c.name().equals("path-loaded")));
    }

    @Test
    void explicitExtensionPathHonorsCliEnablementFlagsDuringBootstrap() throws Exception {
        Path tmp = tempDir;
        Path jar = ExtensionJars.serviceLoaderJar(tmp, "org.pijota.extensions.testkit.DefaultOffPathLoadedExtension");
        var settings = settings(tmp, Map.of(), "gpt-5.5");

        var disabled = AppBootstrap.bootstrap(ArgParser
                                        .parse(new String[] {"--extension", jar.toString(), "--api-key", "sk-test"}),
                                        settings);
        assertFalse(disabled.extensions().slashCommands().stream().anyMatch(c -> c.name().equals("path-default-off")));

        var enabled = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--extension", jar.toString(),
                "--path-default-off", "--api-key", "sk-test"}), settings);
        assertTrue(enabled.extensions().slashCommands().stream().anyMatch(c -> c.name().equals("path-default-off")));
    }

    @Test
    void transcendencePromptGuidanceFollowsExtensionEnablement() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");

        var defaultResult = AppBootstrap.bootstrap(ArgParser.parse(new String[] {"--api-key", "sk-test"}), settings);
        assertFalse(systemPrompt(defaultResult).contains("TRANSCENDENCE:"),
                                        "default sessions should not advertise disabled self-modification");
        assertFalse(defaultResult.tools().get("transcendence").isPresent());

        var enabledResult = AppBootstrap.bootstrap(
                                        ArgParser.parse(new String[] {"--transcendence", "--api-key", "sk-test"}),
                                        settings);
        assertTrue(systemPrompt(enabledResult).contains("TRANSCENDENCE:"));
        assertTrue(enabledResult.tools().get("transcendence").isPresent());

        var noExtensionsResult = AppBootstrap.bootstrap(
                                        ArgParser.parse(new String[] {"--no-extensions", "--api-key", "sk-test"}),
                                        settings);
        assertFalse(systemPrompt(noExtensionsResult).contains("TRANSCENDENCE:"));
    }

    @Test
    void printModeResolvesThePrintAliasModel() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of("print", "openai/gpt-4.1-mini"), "gpt-5.5");
        Args args = ArgParser.parse(new String[] {"--print", "hi", "--api-key", "sk-test"});

        var result = AppBootstrap.bootstrap(args, settings);

        assertEquals("gpt-4.1-mini", result.llm().model(), "print/-p uses the 'print' alias when no --model is given");
    }

    @Test
    void printModeWithoutPrintAliasKeepsDefaultModel() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of(), "gpt-5.5");
        Args args = ArgParser.parse(new String[] {"--print", "hi", "--api-key", "sk-test"});

        assertEquals("gpt-5.5", AppBootstrap.bootstrap(args, settings).llm().model());
    }

    @Test
    void interactiveModeIgnoresThePrintAlias() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of("print", "openai/gpt-4.1-mini"), "gpt-5.5");
        Args args = ArgParser.parse(new String[] {"--api-key", "sk-test"}); // no --print

        assertEquals("gpt-5.5", AppBootstrap.bootstrap(args, settings).llm().model());
    }

    @Test
    void explicitModelOverridesThePrintAlias() throws Exception {
        Path tmp = tempDir;
        var settings = settings(tmp, Map.of("print", "openai/gpt-4.1-mini"), "gpt-5.5");
        Args args = ArgParser.parse(new String[] {"--print", "hi", "--model", "openai/gpt-5.5", "--api-key",
                "sk-test"});

        assertEquals("gpt-5.5", AppBootstrap.bootstrap(args, settings).llm().model());
    }

    @Test
    void missingApiKeyErrorIncludesProviderModelAndNextSteps() throws Exception {
        Path tmp = tempDir;
        var provider = new ProviderCatalog.Provider("missing-test", "Missing Test", "openai",
                                        "https://example.invalid/v1", List.of("PIJOTA_MISSING_TEST_API_KEY"),
                                        "test-model", Map.of(), null, null);
        var config = new AppConfig().withDefaultProviderModel("missing-test", "test-model")
                                        .withSessionDir(tmp.toString()).toBuilder().providers(List.of(provider))
                                        .build();
        var settings = new SettingsManager(config, ignored -> {});

        var ex = assertThrows(IllegalStateException.class, () -> AppBootstrap.bootstrap(
                                        ArgParser.parse(new String[] {"--provider", "missing-test"}), settings));

        assertTrue(ex.getMessage().contains("missing-test/test-model"));
        assertTrue(ex.getMessage().contains("PIJOTA_MISSING_TEST_API_KEY"));
        assertTrue(ex.getMessage().contains("--list-models missing-test"));
        assertTrue(ex.getMessage().contains("local/OpenAI-compatible server"));
        assertFalse(ex.getMessage().contains(Cli.name() + " login missing-test"),
                                        "non-OAuth providers should not suggest login");
    }

    @Test
    void missingOauthProviderKeySuggestsLogin() throws Exception {
        Path tmp = tempDir;
        var oauth = new ProviderCatalog.OAuth("https://device.example", "https://token.example",
                                        "https://oauth.example", "client", "scope");
        var provider = new ProviderCatalog.Provider("oauth-test", "OAuth Test", "openai", "https://example.invalid/v1",
                                        List.of(), "oauth-model", Map.of(), oauth, null);
        var config = new AppConfig().withDefaultProviderModel("oauth-test", "oauth-model")
                                        .withSessionDir(tmp.toString()).toBuilder().providers(List.of(provider))
                                        .build();
        var settings = new SettingsManager(config, ignored -> {});

        var ex = assertThrows(IllegalStateException.class, () -> AppBootstrap.bootstrap(
                                        ArgParser.parse(new String[] {"--provider", "oauth-test"}), settings));

        assertTrue(ex.getMessage().contains("oauth-test/oauth-model"));
        assertTrue(ex.getMessage().contains(Cli.name() + " login oauth-test"));
        assertTrue(ex.getMessage().contains("--list-models oauth-test"));
    }

    @Test
    void missingApiKeyDoesNotBlockHeadlessAgentBootstrap() throws Exception {
        Path tmp = tempDir;
        var provider = new ProviderCatalog.Provider("agent-missing-test", "Agent Missing Test", "openai",
                                        "https://example.invalid/v1", List.of("PIJOTA_AGENT_MISSING_TEST_API_KEY"),
                                        "test-model", Map.of(), null, null);
        var config = new AppConfig().withDefaultProviderModel("agent-missing-test", "test-model")
                                        .withSessionDir(tmp.toString()).toBuilder().providers(List.of(provider))
                                        .build();
        var settings = new SettingsManager(config, ignored -> {});

        var result = AppBootstrap.bootstrap(
                                        ArgParser.parse(new String[] {"--agent", "--provider", "agent-missing-test"}),
                                        settings);

        assertEquals("agent-missing-test", result.llm().provider());
        assertEquals("test-model", result.llm().model());
    }

    @Test
    void missingApiKeyMessageUsesExplicitProviderAndModel() throws Exception {
        Path tmp = tempDir;
        var provider = new ProviderCatalog.Provider("explicit-missing-test", "Explicit Missing Test", "openai",
                                        "https://example.invalid/v1", List.of("PIJOTA_EXPLICIT_MISSING_TEST_API_KEY"),
                                        "default-model", Map.of(), null, null);
        var config = new AppConfig().withDefaultProviderModel("explicit-missing-test", "default-model")
                                        .withSessionDir(tmp.toString()).toBuilder().providers(List.of(provider))
                                        .build();
        var settings = new SettingsManager(config, ignored -> {});

        var ex = assertThrows(IllegalStateException.class, () -> AppBootstrap.bootstrap(
                                        ArgParser.parse(new String[] {"--model", "explicit-missing-test/custom-model"}),
                                        settings));

        assertTrue(ex.getMessage().contains("explicit-missing-test/custom-model"));
        assertTrue(ex.getMessage().contains("PIJOTA_EXPLICIT_MISSING_TEST_API_KEY"));
    }

    @Test
    void bootstrapAgentModeReturnsWiredResult() throws Exception {
        Path tmp = tempDir;
        var config = new AppConfig().withApiKey("openai", "sk-test").withDefaultProviderModel("openai", "gpt-4o")
                                        .withSessionDir(tmp.toString());
        var settings = new SettingsManager(config, ignored -> {});
        Args args = ArgParser.parse(new String[] {"--agent", "--api-key", "sk-test"});

        var result = AppBootstrap.bootstrap(args, settings);

        assertNotNull(result.llm());
        assertNotNull(result.tools());
        assertNotNull(result.extensions());
        assertNotNull(result.session());
        assertNotNull(result.sessions());
        assertSame(settings, result.settings());
        assertSame(args, result.args());
        assertNotNull(result.cwd());
    }

    private static String systemPrompt(AppBootstrap.Result result) {
        return result.session().messages().stream().filter(m -> m instanceof Message.System)
                                        .map(m -> (Message.System) m).findFirst().orElseThrow().content();
    }

    @Test
    void bootstrapPrintModeReturnsWiredResult() throws Exception {
        Path tmp = tempDir;
        var config = new AppConfig().withApiKey("openai", "sk-test").withDefaultProviderModel("openai", "gpt-4o")
                                        .withSessionDir(tmp.toString());
        var settings = new SettingsManager(config, ignored -> {});
        Args args = ArgParser.parse(new String[] {"--print", "hello", "--api-key", "sk-test"});

        var result = AppBootstrap.bootstrap(args, settings);

        assertNotNull(result.llm());
        assertNotNull(result.session());
        assertTrue(result.args().print());
    }

    @Test
    void bootstrapAppliesThinkingLevel() throws Exception {
        Path tmp = tempDir;
        var config = new AppConfig().withApiKey("openai", "sk-test").withDefaultProviderModel("openai", "gpt-4o")
                                        .withThinkingLevel("low").withSessionDir(tmp.toString());
        var settings = new SettingsManager(config, ignored -> {});
        Args args = ArgParser.parse(new String[] {"--agent", "--api-key", "sk-test"});

        var result = AppBootstrap.bootstrap(args, settings);

        assertEquals(ThinkingLevel.LOW, result.llm().thinkingLevel());
    }

    @Test
    void bootstrapArgsThinkingLevelOverridesSettings() throws Exception {
        Path tmp = tempDir;
        var config = new AppConfig().withApiKey("openai", "sk-test").withDefaultProviderModel("openai", "gpt-4o")
                                        .withThinkingLevel("off").withSessionDir(tmp.toString());
        var settings = new SettingsManager(config, ignored -> {});
        Args args = ArgParser.parse(new String[] {"--agent", "--api-key", "sk-test", "--thinking", "high"});

        var result = AppBootstrap.bootstrap(args, settings);

        assertEquals(ThinkingLevel.HIGH, result.llm().thinkingLevel());
    }

    /**
     * {@code --api-key} was parsed, resolved, and then dropped: the resolved value went into a local nothing read, and
     * the run looked the credential up in settings regardless. So the flag silently ran on the stored key, or, with
     * nothing stored, failed as "apiKey cannot be null or blank" while holding the key it had just been handed.
     */
    @Test
    void theApiKeyFlagIsTheKeyTheRunUses() {
        var settings = new SettingsManager(new AppConfig().withApiKey("openai", "stored"), ignored -> {});

        var withFlag = AppBootstrap.apiKeyResolver("openai", "from-the-flag", settings);
        assertEquals("from-the-flag", withFlag.apply("openai"));

        var withoutFlag = AppBootstrap.apiKeyResolver("openai", null, settings);
        assertEquals("stored", withoutFlag.apply("openai"), "with no flag, the store is still the source");
        assertEquals("stored", AppBootstrap.apiKeyResolver("openai", "  ", settings).apply("openai"));
    }

    /** Scoped to the provider it was given with: switching model mid-session must not leak the key to another one. */
    @Test
    void theApiKeyFlagDoesNotFollowYouToAnotherProvider() {
        var settings = new SettingsManager(new AppConfig().withApiKey("openai", "stored"), ignored -> {});

        var resolver = AppBootstrap.apiKeyResolver("anthropic", "anthropic-only", settings);

        assertEquals("anthropic-only", resolver.apply("anthropic"));
        assertEquals("stored", resolver.apply("openai"), "openai must not be handed anthropic's key");
        assertDoesNotThrow(() -> resolver.apply(null));
    }

    /**
     * Which door opens the session, and in what order. The four ways in used to be four arms that each repeated the
     * model and thinking-level restore afterwards; the restore is now written once at the call site, which only works
     * if this reports honestly whether anything was opened.
     */
    @Test
    void anExplicitSessionBeatsContinuingTheLastOne() throws Exception {
        var ts = org.pijota.agent.TestSession.in(tempDir).build();
        Path wanted = ts.sessionManager().createSession(tempDir.toString());
        Path newer = ts.sessionManager().createSession(tempDir.toString());
        // Two sessions, and the one -c would reach is deliberately not the one named: with a single session on disk
        // both doors open the same file and the precedence is unobservable. Stamped rather than assumed, because two
        // files created in the same millisecond tie.
        java.nio.file.Files.setLastModifiedTime(wanted, java.nio.file.attribute.FileTime.fromMillis(1_000_000));
        java.nio.file.Files.setLastModifiedTime(newer, java.nio.file.attribute.FileTime.fromMillis(2_000_000));

        Args args = ArgParser.parse(new String[] {"--session", wanted.toString(), "-c"});
        assertTrue(AppBootstrap.openRequestedSession(args, ts.session()));

        assertEquals(wanted, ts.session().sessionFile(), "--session wins over -c, which would have taken " + newer);
    }

    /**
     * {@code -s <path>} names the file to use, so a path that does not exist yet starts a session there. It used to
     * resolve to nothing, fall through to "starting fresh", and write to a new file under the sessions dir while the
     * named path was never created -- the one thing a caller appending to a known file cannot notice until it looks.
     */
    @Test
    void anExplicitSessionPathIsUsedEvenWhenItDoesNotExistYet() throws Exception {
        var ts = org.pijota.agent.TestSession.in(tempDir).build();
        Path named = tempDir.resolve("chosen.jsonl");
        var args = ArgParser.parse(new String[] {"--session", named.toString()});

        assertTrue(AppBootstrap.openRequestedSession(args, ts.session()));
        assertEquals(named.toAbsolutePath().normalize(), ts.session().sessionFile().toAbsolutePath().normalize());
    }

    /** An id that matches nothing is a typo, not an invitation to start a conversation somewhere else. */
    @Test
    void anUnknownSessionIdIsStillAnError() throws Exception {
        var ts = org.pijota.agent.TestSession.in(tempDir).build();
        var args = ArgParser.parse(new String[] {"--session", "deadbeef"});
        assertThrows(java.io.IOException.class, () -> AppBootstrap.openRequestedSession(args, ts.session()));
    }

    @Test
    void withNoSessionFlagNothingIsOpenedAndNothingIsRestored() throws Exception {
        var ts = org.pijota.agent.TestSession.in(tempDir).build();
        Path fresh = ts.session().sessionFile();

        assertFalse(AppBootstrap.openRequestedSession(ArgParser.parse(new String[] {}), ts.session()),
                                        "no flag asked for a session");
        assertEquals(fresh, ts.session().sessionFile(), "and none was opened");
    }

    /** --recover with nothing to recover says so on screen and reports that it opened nothing. */
    @Test
    void recoverWithNothingToRecoverOpensNothingAndSaysWhy() throws Exception {
        var ts = org.pijota.agent.TestSession.in(tempDir).build();
        assertFalse(AppBootstrap.openRequestedSession(ArgParser.parse(new String[] {"--recover"}), ts.session()));
    }

    /** "--tools +name" adds to the defaults; plain names stay an allowlist; with --read-only it adds to that set. */
    @Test
    void aPlusInToolsAddsRatherThanRestricts() {
        var added = AppBootstrap.toolPolicy(ArgParser.parse(new String[] {"--tools", "+tmux"}));
        assertEquals(Set.of("tmux"), added.add());
        assertTrue(added.allow().isEmpty(), "no allowlist: the defaults stay");

        var mixed = AppBootstrap.toolPolicy(ArgParser.parse(new String[] {"--tools", "read,+bash"}));
        assertEquals(Set.of("read"), mixed.allow());
        assertEquals(Set.of("bash"), mixed.add());

        var readOnlyPlus = AppBootstrap.toolPolicy(ArgParser.parse(new String[] {"--read-only", "--tools", "+bash"}));
        assertTrue(readOnlyPlus.allow().contains("read"), "the read-only set, not an empty allowlist");
        assertTrue(readOnlyPlus.keep("bash", true, true));
    }

    @Test
    void closingResultStopsJobsAndRunsExtensionShutdownOnce() throws Exception {
        var result = AppBootstrap.bootstrap(ArgParser
                                        .parse(new String[] {"--no-builtin-extensions", "--api-key", "sk-test"}),
                                        settings(tempDir, Map.of(), "gpt-5.5"));
        var shutdowns = new java.util.concurrent.atomic.AtomicInteger();
        result.extensions().register(new org.pijota.extensions.Extension() {
            @Override
            public String name() {
                return "shutdown-probe";
            }

            @Override
            public String description() {
                return "test probe";
            }

            @Override
            public void onShutdown(org.pijota.extensions.ExtensionRuntime runtime) {
                shutdowns.incrementAndGet();
            }
        });
        var jobCmd = org.pijota.util.Platform.isWindows()
                                        ? List.of("cmd", "/c", "ping -n 20 127.0.0.1 > nul")
                                        : List.of("/bin/sh", "-c", "sleep 20");
        String jobId = result.jobs().start(jobCmd, tempDir);
        assertTrue(result.jobs().isRunning(jobId));

        result.close();
        result.close();

        assertEquals(1, shutdowns.get(), "extension cleanup should be idempotent across repeated close()");
        result.jobs().read(jobId);
        assertFalse(result.jobs().isRunning(jobId), "closing bootstrap result must reap background jobs");
    }

    @Test
    void extensionNotLoadedReasonExplainsNativeImageLimitation() throws Exception {
        Path missing = tempDir.resolve("missing.jar");
        assertEquals("no such file", AppBootstrap.extensionNotLoadedReason(missing, false));
        assertEquals("no such file", AppBootstrap.extensionNotLoadedReason(missing, true));

        Path jar = java.nio.file.Files.createTempFile(tempDir, "ext-", ".jar");
        assertTrue(AppBootstrap.extensionNotLoadedReason(jar, false).contains("META-INF/services"));
        assertTrue(AppBootstrap.extensionNotLoadedReason(jar, true).contains("native images cannot load bytecode"));
    }
}
