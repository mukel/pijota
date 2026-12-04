package org.pijota;

import org.pijota.testkit.StdioCapture;
import org.pijota.util.Cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers {@link Main#run}'s non-frontend entry points, the flags that print and exit without starting a TUI/web/
 * Telegram session (help, version, model listing, and the bad-argument path). The interactive frontends and the
 * login/logout flows (which read stdin / hit the network) are exercised by the opt-in {@code PIJOTA_LIVE} tier.
 */
class MainTest {

    @RegisterExtension
    StdioCapture stdio = new StdioCapture();

    /**
     * {@code --help} is universal and every other subcommand honours it. {@code login} took it as a provider name and
     * opened an interactive API-key prompt for a provider called "--help", synthesising {@code __HELP_API_KEY} -- in a
     * script that is a hang, and at a terminal it is a prompt for a credential nobody asked to enter.
     */
    @Test
    void loginAndLogoutHonourHelpInsteadOfTreatingItAsAProvider() {
        for (String[] argv : new String[][] {{"login", "--help"}, {"login", "-h"}, {"logout", "--help"}}) {
            assertEquals(0, Main.run(argv), String.join(" ", argv));
            String out = stdio.out();
            assertTrue(out.contains("USAGE: " + Cli.name() + " login"), String.join(" ", argv) + " printed: " + out);
            assertFalse(out.contains("API key for --help"), "still treated --help as a provider: " + out);
        }
    }

    /**
     * The help promised "the last interrupted session", which is what a user reaches for after a crash. It only ever
     * recovered a session a self-rebuild interrupted, and said so to the log alone -- so after a crash it looked like
     * it had worked, and the loss surfaced later when the model had no memory of the conversation.
     */
    @Test
    void recoverDescribesWhatItActuallyRecovers() {
        Main.run(new String[] {"--help"});
        String help = stdio.out();

        assertTrue(help.contains("--recover"), help);
        assertFalse(help.contains("Recover the last interrupted session"),
                                        "the help still promises to recover any interrupted session");
        assertTrue(help.contains("self-rebuild"), "the help must name what it recovers: " + help);
    }

    @Test
    void helpFlagPrintsUsageAndReturnsZero() {
        int code = Main.run(new String[] {"--help"});
        assertEquals(0, code);
        assertFalse(stdio.out().isBlank(), "help prints usage");
    }

    @Test
    void missingOptionValueIsAUsageErrorNotACrash() {
        int code = Main.run(new String[] {"--model", "--version"});

        assertEquals(2, code);
        assertEquals("pj: Missing value for --model", stdio.err().strip());
        assertFalse(stdio.out().contains("pijota v"), "the following flag was not consumed as a value");
    }

    @Test
    void versionFlagPrintsTheVersionAndReturnsZero() {
        int code = Main.run(new String[] {"--version"});
        assertEquals(0, code);
        assertEquals("pijota v" + PijotaVersion.current(), stdio.out().strip());
    }

    @Test
    void listModelsFlagPrintsTheCatalogueAndReturnsZero() {
        int code = Main.run(new String[] {"--list-models"});
        assertEquals(0, code);
        assertFalse(stdio.out().isBlank(), "the model catalogue is printed");
    }

    @Test
    void listModelsIncludesCapabilitiesAndPricing() {
        int code = Main.run(new String[] {"--list-models", "gpt"});
        assertEquals(0, code);
        // Only models whose provider has a usable key are listed, so the outcome depends on the machine: a
        // configured one prints rows, a bare CI runner prints guidance. Both are correct; assert whichever
        // happened is well-formed, and never that the machine happens to hold a key. The formatting itself is
        // pinned hermetically in ModelDisplayTest.
        var rows = stdio.out().lines().filter(l -> l.startsWith("  ")).toList();
        if (rows.isEmpty()) {
            // Two dead ends, both correct: no credential anywhere, or credentials but nothing matching the filter.
            assertTrue(stdio.out().contains("No usable models") || stdio.out().contains("No model matching"),
                                            stdio.out());
            return;
        }
        // A row is one line when it fits and two when the id is too long for the terminal, so the facts are asserted
        // on the lines that carry them rather than on every indented line.
        var factLines = rows.stream().filter(l -> l.contains("context ")).toList();
        assertFalse(factLines.isEmpty(), stdio.out());
        assertTrue(factLines.stream().allMatch(l -> l.contains("input ") && l.contains("price ")), stdio.out());
        assertTrue(rows.stream().noneMatch(l -> l.contains("[")), "the provider is already in the id: " + stdio.out());
    }

    @Test
    void listModelsShowsFormattedContextForEveryModelLine() {
        int code = Main.run(new String[] {"--list-models", "gpt-4o"});

        assertEquals(0, code);
        assertTrue(stdio.out().lines().filter(line -> line.startsWith("  ")).allMatch(
                                        line -> line.contains("context:") && line.matches(".*context: +[0-9]+K.*")),
                                        stdio.out());
    }

    @Test
    void listModelsShowsKnownPricingOrUnknownPricing() {
        int code = Main.run(new String[] {"--list-models", "gpt-4o"});

        assertEquals(0, code);
        assertTrue(stdio.out().lines().filter(line -> line.startsWith("  ")).allMatch(line -> line.contains("price: ")
                                        && (line.contains("/MTok") || line.contains("price: unknown"))), stdio.out());
    }

    @Test
    void listModelsShowsInputModalitiesForEveryModelLine() {
        int code = Main.run(new String[] {"--list-models", "gpt-4o"});

        assertEquals(0, code);
        assertTrue(stdio.out().lines().filter(line -> line.startsWith("  ")).allMatch(
                                        line -> line.contains("input: ") && !line.matches(".*input: +price:.*")),
                                        stdio.out());
    }

    @Test
    void listModelsFilterRestrictsPrintedModels() {
        int code = Main.run(new String[] {"--list-models", "deepseek-v4-flash"});

        assertEquals(0, code);
        // Env-independent invariant: whatever is listed matches the filter, and nothing else leaks in. On a machine
        // with no deepseek key nothing is listed, and the guidance names the filter that found nothing.
        var rows = stdio.out().lines().filter(l -> l.startsWith("  ")).toList();
        if (rows.isEmpty()) {
            // Either dead end names the filter, so the user knows which of the two they hit.
            assertTrue(stdio.out().contains("deepseek-v4-flash"), stdio.out());
            return;
        }
        // A row is one line when it fits and two when the id is too long, so the name lines are the ones to check.
        assertTrue(rows.stream().filter(l -> !l.contains("context ")).allMatch(l -> l.contains("deepseek-v4-flash")),
                                        stdio.out());
        assertFalse(stdio.out().contains("openai/gpt-4o"), stdio.out());
    }

    /**
     * Leaving says how to come back, by the session's whole id (a prefix could become ambiguous), and only when there
     * is a conversation to come back to.
     */
    @Test
    void resumeHintNamesTheSessionOnlyWhenSomethingWasSaid() {
        var file = Path.of("/s/home_me_proj/75e45a37-a8b0-4aa3-a16b-a39b3789e58a.jsonl");
        var said = List.<org.pijota.messages.Message>of(new org.pijota.messages.Message.User("hi"));

        assertEquals("Resume this session with: pj --session 75e45a37-a8b0-4aa3-a16b-a39b3789e58a",
                                        Main.resumeHint(file, said));
        assertNull(Main.resumeHint(file, List.of()), "nothing was said");
        assertNull(Main.resumeHint(null, said), "--no-session keeps no file to resume");
    }

    /**
     * A socket is told apart by its file type, which Linux and macOS both report; the old check read {@code /proc},
     * which macOS does not have, so there a Node-spawned {@code pj -p "…"} still hung on its silent stdin.
     */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void aSocketIsToldApartFromAFile(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var socket = dir.resolve("s.sock");
        try (var server = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            server.bind(java.net.UnixDomainSocketAddress.of(socket));
            assertTrue(Main.isSocket(socket));
        }
        var file = java.nio.file.Files.writeString(dir.resolve("f"), "x");
        assertFalse(Main.isSocket(file));
        assertFalse(Main.isSocket(dir.resolve("missing")));
    }

    /**
     * Print mode cannot run a command, and sent on, the model made one up ({@code pj -p "/usage"}). It says where
     * commands run instead, and leaves a prompt that merely starts with a path to the model.
     */
    @Test
    void printModeRefusesACommandAndLeavesSlashProseToTheModel() {
        assertTrue(Main.commandRefusal("/usage").startsWith("/usage is a command"), Main.commandRefusal("/usage"));
        assertNotNull(Main.commandRefusal("  /compact keep the plan"), "leading space, with arguments");
        assertNull(Main.commandRefusal("/usr/bin is broken"), "a path is the model's");
        assertNull(Main.commandRefusal("explain /usage"), "a mention is not an invocation");
    }

    /** A prompt template is a command print mode can run: it expands, as in the terminal, and is not refused. */
    @Test
    void printModeExpandsAPromptTemplate(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var file = java.nio.file.Files.writeString(dir.resolve("review.md"), "Review $1 carefully");
        var commands = List.of(new org.pijota.modes.SlashCommand("review", "", List.of(), ignored -> {}));
        String expanded = Main.expandTemplate("/review src/Main.java", commands, List.of(file.toString()),
                                        dir.toString());
        assertEquals("Review src/Main.java carefully", expanded);
        assertNull(Main.commandRefusal(expanded));
        assertEquals("review this", Main.expandTemplate("review this", commands, List.of(file.toString()),
                                        dir.toString()), "only an invocation, with its slash, expands");
    }

    /** A provider that does not exist is the user's to fix with one flag, so it is said as such, not as a crash. */
    @Test
    void aMistakeOnTheCommandLineIsNotReportedAsACrash() {
        assertEquals(1, Main.run(new String[] {"-p", "--provider", "nope", "hi"}));
        assertTrue(stdio.err().contains("nope"), stdio.err());
        assertFalse(stdio.err().contains("Pijota failed"), stdio.err());
    }

    @Test
    void logoutRemovesStoredOAuthToken() {
        var store = new org.pijota.config.OAuthTokenStore();
        store.save("openai-codex", "acc-tok", "ref-tok", System.currentTimeMillis() + 60_000, null, null, null);
        assertNotNull(new org.pijota.config.OAuthTokenStore().getAccessToken("openai-codex"));

        int code = Main.run(new String[] {"logout", "openai-codex"});
        assertEquals(0, code);
        assertNull(new org.pijota.config.OAuthTokenStore().getAccessToken("openai-codex"));
        assertTrue(stdio.out().contains("Removed stored"), stdio.out());
    }

    /** {@code @file} is checked before anything starts: a typo costs no turn, and the TUI never drops it in silence. */
    @Test
    void fileArgsAreCheckedBeforeAnythingStarts(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path notes = java.nio.file.Files.writeString(dir.resolve("notes.md"), "# notes");

        Main.checkFileArgs(org.pijota.cli.ArgParser.parse(new String[] {"@" + notes, "summarise"}), false);
        Main.checkFileArgs(org.pijota.cli.ArgParser.parse(new String[] {"-p", "@" + notes}), false);

        var missing = assertThrows(org.pijota.cli.ArgParser.ParseException.class,
                                        () -> Main.checkFileArgs(org.pijota.cli.ArgParser.parse(new String[] {
                                                "@" + dir.resolve("nope.md"), "hi"}), false));
        assertTrue(missing.getMessage().startsWith("no such file"), missing.getMessage());
        var alone = assertThrows(org.pijota.cli.ArgParser.ParseException.class, () -> Main.checkFileArgs(
                                        org.pijota.cli.ArgParser.parse(new String[] {"@" + notes}), false));
        assertTrue(alone.getMessage().startsWith("@file goes with a prompt"), alone.getMessage());
    }

    @Test
    void onlyAnAsciiLocaleIsOverruled() {
        assertTrue(Main.isAscii("ANSI_X3.4-1968"), "what Java reports with no locale, or C, or POSIX");
        assertTrue(Main.isAscii("US-ASCII"));
        assertFalse(Main.isAscii("UTF-8"));
        assertFalse(Main.isAscii("ISO-8859-1"), "a locale someone chose");
        assertFalse(Main.isAscii("no-such-charset"));
        assertFalse(Main.isAscii(null));
    }
}
