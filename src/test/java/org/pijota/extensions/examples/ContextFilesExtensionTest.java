package org.pijota.extensions.examples;

import org.pijota.config.ProjectTrust;
import org.pijota.config.TrustStore;
import org.pijota.extensions.ExtensionEvent;
import org.pijota.extensions.testkit.FakeExtensionAPI;
import org.pijota.extensions.testkit.FakeExtensionRuntime;
import org.pijota.modes.SlashCommand;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContextFilesExtensionTest {

    /**
     * Deleted after every test. The project dir and the trust store used to be two hand-rolled temp directories per
     * test, and nothing removed either.
     */
    @TempDir
    Path tempDir;

    /**
     * The hint used to name only AGENTS.md/CLAUDE.md and only appear when one existed, so a project whose resources are
     * all under .pijota/ -- skills, agents, commands -- said nothing at all. They were skipped in silence, and silence
     * reads as a missing feature rather than a decision the user made.
     */
    @Test
    void theUntrustedHintNamesWhateverIsActuallyWithheld() {
        assertTrue(ContextFilesExtension.untrustedHint(true, false).contains("AGENTS.md"));

        String resourcesOnly = ContextFilesExtension.untrustedHint(false, true);
        assertTrue(resourcesOnly.contains(".pijota/"), resourcesOnly);
        assertTrue(resourcesOnly.contains("skills"), "it should say what is in there: " + resourcesOnly);

        String both = ContextFilesExtension.untrustedHint(true, true);
        assertTrue(both.contains(".pijota/") && both.contains("AGENTS.md"), both);

        for (String hint : List.of(resourcesOnly, both, ContextFilesExtension.untrustedHint(true, false)))
            assertTrue(hint.contains("/trust"), "every form must say how to fix it: " + hint);
    }

    @Test
    void nameIsContextFiles() {
        var ext = new ContextFilesExtension("/cwd");
        assertEquals("context-files", ext.name());
    }

    @Test
    void descriptionIsNotEmpty() {
        var ext = new ContextFilesExtension("/cwd");
        assertNotNull(ext.description());
        assertFalse(ext.description().isBlank());
    }

    @Test
    void contextFilesInjectedOnlyWhenProjectIsTrusted() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "PROJECT RULES");
        var trust = newTrust();
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);

        // untrusted: a cloned repo's AGENTS.md must NOT reach the prompt
        var untrusted = new StringBuilder("BASE");
        api.fire(new ExtensionEvent.BeforeAgentStart(List.of(), untrusted, List.of()));
        assertFalse(untrusted.toString().contains("PROJECT RULES"));

        // once trusted, it loads from the next turn
        grantTrust(trust, dir);
        var trusted = new StringBuilder("BASE");
        api.fire(new ExtensionEvent.BeforeAgentStart(List.of(), trusted, List.of()));
        assertTrue(trusted.toString().contains("PROJECT RULES"));
    }

    /** Trusting says when each part arrives: context from the next turn, skills and templates at the next start. */
    @Test
    void trustSaysWhenEachPartLoads() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("trusted"));
        Files.writeString(dir.resolve("AGENTS.md"), "PROJECT RULES");
        var api = new FakeExtensionAPI();
        new ContextFilesExtension(dir.toString(), newTrust()).init(api);

        api.slashCommand("trust").handler().accept("");
        assertTrue(api.status().contains("next turn") && api.status().contains("next starts"), api.status());
    }

    /**
     * A directory with {@code AGENTS.override.md} is saying "read this instead of my own AGENTS.md/CLAUDE.md", which is
     * how a vendored or generated subtree drops conventions it does not follow.
     */
    @Test
    void anOverrideReplacesItsOwnDirectorysContextFiles() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "NORMAL RULES");
        Files.writeString(dir.resolve("CLAUDE.md"), "OTHER AGENT RULES");
        Files.writeString(dir.resolve("AGENTS.override.md"), "OVERRIDE RULES");

        String prompt = contextFor(dir);

        assertTrue(prompt.contains("OVERRIDE RULES"), prompt);
        assertFalse(prompt.contains("NORMAL RULES"), "the override replaces AGENTS.md: " + prompt);
        assertFalse(prompt.contains("OTHER AGENT RULES"), "and CLAUDE.md with it: " + prompt);
    }

    /** The override speaks only for its own directory; ancestors still layer, so the root's rules are not discarded. */
    @Test
    void anOverrideDoesNotDiscardAncestorContext() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(root.resolve("AGENTS.md"), "ROOT RULES");
        Path sub = Files.createDirectories(root.resolve("vendored"));
        Files.writeString(sub.resolve("AGENTS.md"), "SUB RULES");
        Files.writeString(sub.resolve("AGENTS.override.md"), "SUB OVERRIDE");

        String prompt = contextFor(sub);

        assertTrue(prompt.contains("ROOT RULES"), "the level above still layers: " + prompt);
        assertTrue(prompt.contains("SUB OVERRIDE"), prompt);
        assertFalse(prompt.contains("SUB RULES"), "but this directory's own AGENTS.md is replaced: " + prompt);
    }

    /** Without an override, nothing changes: AGENTS.md still wins over CLAUDE.md in the same directory. */
    @Test
    void withoutAnOverrideAgentsStillWinsOverClaude() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "NORMAL RULES");
        Files.writeString(dir.resolve("CLAUDE.md"), "OTHER AGENT RULES");

        String prompt = contextFor(dir);

        assertTrue(prompt.contains("NORMAL RULES"), prompt);
        assertFalse(prompt.contains("OTHER AGENT RULES"), prompt);
    }

    /** Runs a trusted turn in {@code dir} and returns the system prompt the extension contributed to. */
    private String contextFor(Path dir) throws Exception {
        var trust = newTrust();
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);
        grantTrust(trust, dir);
        var prompt = new StringBuilder("BASE");
        api.fire(new ExtensionEvent.BeforeAgentStart(List.of(), prompt, List.of()));
        return prompt.toString();
    }

    /**
     * {@code -na} refuses a folder for this run whatever the store remembers. Reading the store directly meant the flag
     * stopped extensions, skills and MCP servers while AGENTS.md was injected anyway, which is the surface the flag
     * exists for.
     */
    @Test
    void aRunThatRefusesTrustIsHonouredOverTheRememberedDecision() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "PROJECT RULES");
        var trust = newTrust();
        trust.trust(dir.toString()); // remembered from an earlier session
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);

        ProjectTrust.resolve(dir.toString(), false); // this run said no
        assertFalse(injected(api).contains("PROJECT RULES"), "-na must outrank the store");

        var rt = new FakeExtensionRuntime();
        ext.onReady(rt);
        assertTrue(rt.keyedStatuses().getOrDefault("trust", "").contains("untrusted"),
                                        "and the status line must say so, not claim the folder is trusted");
    }

    @Test
    void trustCommandEnablesThenRevokeDisablesInjection() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "PROJECT RULES");
        var trust = newTrust();
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);
        SlashCommand cmd = trustCommand(api);

        assertFalse(injected(api).contains("PROJECT RULES")); // untrusted
        cmd.handler().accept(""); // /trust
        assertTrue(trust.isTrusted(dir.toString()));
        assertTrue(injected(api).contains("PROJECT RULES")); // loads now
        cmd.handler().accept("revoke"); // /trust revoke
        assertFalse(trust.isTrusted(dir.toString()));
        assertFalse(injected(api).contains("PROJECT RULES"));
    }

    @Test
    void trustStatusCommandReportsState() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "X");
        var trust = newTrust();
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);
        SlashCommand cmd = trustCommand(api);

        cmd.handler().accept("status");
        assertTrue(api.status().contains("NOT trusted"), api.status());
        cmd.handler().accept("");
        cmd.handler().accept("status");
        assertTrue(api.status().contains("trusted"), api.status());
    }

    @Test
    void onReadyHintsWhenUntrustedWithContextFiles() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "X");
        var trust = newTrust();
        var rt = new FakeExtensionRuntime();
        var ext = new ContextFilesExtension(dir.toString(), trust);
        ext.init(new FakeExtensionAPI(rt));
        ext.onReady(rt);
        assertTrue(rt.keyedStatuses().getOrDefault("trust", "").contains("untrusted"));
    }

    @Test
    void onReadyDoesNotHintWhenNoContextFiles() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("empty")); // no AGENTS.md/CLAUDE.md
        var trust = newTrust();
        var rt = new FakeExtensionRuntime();
        var ext = new ContextFilesExtension(dir.toString(), trust);
        ext.init(new FakeExtensionAPI(rt));
        ext.onReady(rt);
        assertNull(rt.keyedStatuses().get("trust"));
    }

    @Test
    void discoversPijotaContextMdWhenTrusted() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.createDirectories(dir.resolve(".pijota"));
        Files.writeString(dir.resolve(".pijota/CONTEXT.md"), "DOTPIJOTA CONTEXT");
        var trust = newTrust();
        grantTrust(trust, dir);
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);
        assertTrue(injected(api).contains("DOTPIJOTA CONTEXT"));
    }

    /**
     * Symlinking CLAUDE.md to AGENTS.md is the usual way to keep one set of conventions for every agent, and pijota
     * reads both names. Without dedup that bought a second, identical copy of them in the system prompt of every turn.
     */
    @Test
    void aClaudeMdSymlinkedToAgentsMdIsLoadedOnce() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "PROJECT RULES");
        Files.createSymbolicLink(dir.resolve("CLAUDE.md"), Path.of("AGENTS.md"));
        var trust = newTrust();
        grantTrust(trust, dir);
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);

        String injected = injected(api);
        assertTrue(injected.contains("PROJECT RULES"), injected);
        assertEquals(1, injected.split("PROJECT RULES", -1).length - 1, "the same file must not be read twice");
    }

    /**
     * AGENTS.md is the cross-tool standard; CLAUDE.md is another agent's file, and a project keeping both puts
     * overrides addressed to that agent in the second. Concatenating them made those look like instructions to pijota.
     */
    @Test
    void agentsMdWinsAndClaudeMdIsNotAlsoRead() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("AGENTS.md"), "SHARED RULES");
        Files.writeString(dir.resolve("CLAUDE.md"), "CLAUDE ONLY");
        var trust = newTrust();
        grantTrust(trust, dir);
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);

        String injected = injected(api);
        assertTrue(injected.contains("SHARED RULES"), injected);
        assertFalse(injected.contains("CLAUDE ONLY"), "another agent's overrides are not pijota's: " + injected);
    }

    /**
     * The fallback is per directory, not global: a monorepo with AGENTS.md at the root and a CLAUDE.md in one
     * subproject gets both, each from the level that has it. A global rule would drop the subproject's entirely.
     */
    @Test
    void eachDirectoryFallsBackOnItsOwn() throws Exception {
        Path parent = Files.createDirectories(tempDir.resolve("mono"));
        Files.writeString(parent.resolve("AGENTS.md"), "ROOT RULES");
        Path child = Files.createDirectories(parent.resolve("subproject"));
        Files.writeString(child.resolve("CLAUDE.md"), "SUBPROJECT RULES");
        var trust = newTrust();
        grantTrust(trust, child);
        var ext = new ContextFilesExtension(child.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);

        String injected = injected(api);
        assertTrue(injected.contains("ROOT RULES"), injected);
        assertTrue(injected.contains("SUBPROJECT RULES"), "the subproject's own file must still load: " + injected);
    }

    /** The many repositories that only ever had CLAUDE.md still work; it is a fallback, not a snub. */
    @Test
    void claudeMdIsReadWhenThereIsNoAgentsMd() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(dir.resolve("CLAUDE.md"), "ONLY CLAUDE FILE");
        var trust = newTrust();
        grantTrust(trust, dir);
        var ext = new ContextFilesExtension(dir.toString(), trust);
        var api = new FakeExtensionAPI();
        ext.init(api);

        assertTrue(injected(api).contains("ONLY CLAUDE FILE"));
    }

    /**
     * The pair {@code /trust} performs: the store remembers the decision for next time, and {@link ProjectTrust}
     * carries it for this run. Tests grant trust the way production does, because granting it only in the store is
     * exactly the state {@code -na} produces and must not load anything.
     */
    private static void grantTrust(TrustStore trust, Path dir) {
        trust.trust(dir.toString());
        ProjectTrust.resolve(dir.toString(), true);
    }

    @Test
    void loadedContextFilesTracksActiveFilesOnlyWhenTrusted() throws Exception {
        Path parent = Files.createDirectories(tempDir.resolve("workspace"));
        Files.writeString(parent.resolve("AGENTS.md"), "ROOT RULES");
        Path child = Files.createDirectories(parent.resolve("app"));
        Files.writeString(child.resolve("AGENTS.md"), "APP RULES");

        var trust = newTrust();
        var ext = new ContextFilesExtension(child.toString(), trust);
        ext.init(new FakeExtensionAPI());

        assertTrue(ext.loadedContextFiles().isEmpty(), "untrusted folder must report no active context files");

        grantTrust(trust, child);
        assertEquals(List.of("workspace/AGENTS.md", "AGENTS.md"), ext.loadedContextFiles());
    }

    @Test
    void loadedContextFilesDoesNotDuplicateSymlinkedAncestorFile() throws Exception {
        Path parent = Files.createDirectories(tempDir.resolve("workspace"));
        Path rootFile = Files.writeString(parent.resolve("AGENTS.md"), "ROOT RULES");
        Path child = Files.createDirectories(parent.resolve("app"));
        Files.createSymbolicLink(child.resolve("AGENTS.md"), rootFile);

        var trust = newTrust();
        grantTrust(trust, child);
        var ext = new ContextFilesExtension(child.toString(), trust);
        ext.init(new FakeExtensionAPI());

        assertEquals(List.of("workspace/AGENTS.md"), ext.loadedContextFiles());
    }

    private TrustStore newTrust() throws Exception {
        return new TrustStore(Files.createDirectories(tempDir.resolve("trust")).resolve("trust.json"));
    }

    private static SlashCommand trustCommand(FakeExtensionAPI api) {
        return api.slashCommands().stream().filter(c -> c.name().equals("trust")).findFirst().orElseThrow();
    }

    private static String injected(FakeExtensionAPI api) {
        var sb = new StringBuilder("BASE");
        api.fire(new ExtensionEvent.BeforeAgentStart(List.of(), sb, List.of()));
        return sb.toString();
    }
}
