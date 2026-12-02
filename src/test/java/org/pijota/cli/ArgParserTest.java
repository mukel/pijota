package org.pijota.cli;

import org.pijota.testkit.StdioCapture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ArgParserTest {

    @RegisterExtension
    final StdioCapture stdio = new StdioCapture();

    @Test
    void parseProvider() {
        var args = ArgParser.parse(new String[] {"--provider", "openai"});
        assertEquals("openai", args.provider());
    }

    @Test
    void parseModel() {
        var args = ArgParser.parse(new String[] {"--model", "gpt-4"});
        assertEquals("gpt-4", args.model());
    }

    @Test
    void parseModelWithProviderSlash() {
        var args = ArgParser.parse(new String[] {"-m", "openai/gpt-4"});
        assertEquals("openai", args.provider());
        assertEquals("gpt-4", args.model());
    }

    @Test
    void parseModelShortFlag() {
        var args = ArgParser.parse(new String[] {"-m", "gpt-4"});
        assertEquals("gpt-4", args.model());
    }

    @Test
    void parseApiKey() {
        var args = ArgParser.parse(new String[] {"--api-key", "sk-123"});
        assertEquals("sk-123", args.apiKey());
    }

    @Test
    void parseSystemPrompt() {
        var args = ArgParser.parse(new String[] {"--system-prompt", "You are helpful"});
        assertEquals("You are helpful", args.systemPrompt());
    }

    @Test
    void parseAppendSystemPromptAccumulates() {
        var args = ArgParser.parse(new String[] {"--append-system-prompt", "rule1", "--append-system-prompt", "rule2"});
        assertEquals(2, args.appendSystemPrompts().size());
        assertTrue(args.appendSystemPrompts().contains("rule1"));
        assertTrue(args.appendSystemPrompts().contains("rule2"));
    }

    @Test
    void parseThinkingLevel() {
        var args = ArgParser.parse(new String[] {"--thinking", "high"});
        assertEquals("high", args.thinkingLevel());
    }

    @Test
    void parseMaxTurns() {
        assertNull(ArgParser.parse(new String[] {}).maxTurns(), "unset → null → config default applies");
        assertEquals(12, ArgParser.parse(new String[] {"--max-turns", "12"}).maxTurns());
        assertEquals(0, ArgParser.parse(new String[] {"--max-turns", "0"}).maxTurns(), "0 = unlimited");
        assertNull(ArgParser.parse(new String[] {"--max-turns", "abc"}).maxTurns(), "invalid → null (warned)");
        assertNull(ArgParser.parse(new String[] {"--max-turns", "-3"}).maxTurns(), "negative → null (warned)");
    }

    @Test
    void requiredValueDoesNotConsumeTheNextOption() {
        var error = assertThrows(IllegalArgumentException.class,
                                        () -> ArgParser.parse(new String[] {"--model", "--version"}));

        assertEquals("Missing value for --model", error.getMessage());
    }

    @Test
    void requiredTextValueMayStartWithDashAndWhitespace() {
        var args = ArgParser.parse(new String[] {"--system-prompt", "- rule"});

        assertEquals("- rule", args.systemPrompt());
    }

    @Test
    void loneDashIsARequiredValueNotAnOption() {
        var args = ArgParser.parse(new String[] {"--system-prompt", "-"});

        assertEquals("-", args.systemPrompt());
    }

    @Test
    void parseModeText() {
        var args = ArgParser.parse(new String[] {"--mode", "text"});
        assertEquals(Args.OutputMode.TEXT, args.outputMode());
    }

    @Test
    void parseModeJson() {
        var args = ArgParser.parse(new String[] {"--mode", "json"});
        assertEquals(Args.OutputMode.JSON, args.outputMode());
    }

    @Test
    void thinkingValuePassesThroughVerbatim() {
        assertEquals("high", ArgParser.parse(new String[] {"--thinking", "high"}).thinkingLevel());
        // unknown value still passes through (warned, defaulted downstream); parser doesn't reject it
        assertEquals("hgh", ArgParser.parse(new String[] {"--thinking", "hgh"}).thinkingLevel());
    }

    @Test
    void parseModeRpc() {
        var args = ArgParser.parse(new String[] {"--mode", "rpc"});
        assertEquals(Args.OutputMode.RPC, args.outputMode());
    }

    @Test
    void parseSession() {
        var args = ArgParser.parse(new String[] {"--session", "abc123"});
        assertEquals("abc123", args.sessionPath());
    }

    @Test
    void parseSessionShortFlag() {
        var args = ArgParser.parse(new String[] {"-s", "abc123"});
        assertEquals("abc123", args.sessionPath());
    }

    @Test
    void parseFork() {
        var args = ArgParser.parse(new String[] {"--fork", "entry-id"});
        assertEquals("entry-id", args.forkPath());
    }

    @Test
    void parseExport() {
        var args = ArgParser.parse(new String[] {"--export", "out.md"});
        assertEquals("out.md", args.exportPath());
    }

    @Test
    void parseToolsCsv() {
        var args = ArgParser.parse(new String[] {"--tool", "read,write,edit"});
        assertEquals(3, args.enabledTools().size());
        assertTrue(args.enabledTools().contains("read"));
    }

    @Test
    void parseNoToolCsv() {
        var args = ArgParser.parse(new String[] {"--no-tool", "bash,write"});
        assertEquals(List.of("bash", "write"), args.excludeTools());
    }

    /**
     * The plural pair is primary (matching pi) and the singular pair stays an alias, so an existing script or a habit
     * keeps working. Both spellings of each side must land in the same list.
     */
    @Test
    void pluralAndSingularSpellingsAgree() {
        assertEquals(ArgParser.parse(new String[] {"--tool", "read,grep"}).enabledTools(),
                                        ArgParser.parse(new String[] {"--tools", "read,grep"}).enabledTools());
        assertEquals(ArgParser.parse(new String[] {"--no-tool", "bash,write"}).excludeTools(),
                                        ArgParser.parse(new String[] {"--exclude-tools", "bash,write"}).excludeTools());
    }

    /**
     * The trap the rename exists for: --exclude-tools takes names, --no-tools takes nothing and disables everything.
     */
    @Test
    void excludeToolsIsADenylistWhileNoToolsDisablesEverything() {
        var denied = ArgParser.parse(new String[] {"--exclude-tools", "bash"});
        assertEquals(List.of("bash"), denied.excludeTools());
        assertFalse(denied.noTools(), "a denylist must not disable everything");

        var none = ArgParser.parse(new String[] {"--no-tools"});
        assertTrue(none.noTools());
        assertTrue(none.excludeTools().isEmpty(), "--no-tools names nothing");
    }

    @Test
    void parseToolsShortFlag() {
        var args = ArgParser.parse(new String[] {"-t", "read,write"});
        assertEquals(2, args.enabledTools().size());
    }

    @Test
    void parseExtension() {
        var args = ArgParser.parse(new String[] {"--extension", "/path/to/ext"});
        assertEquals(1, args.extensionPaths().size());
        assertEquals("/path/to/ext", args.extensionPaths().get(0));
    }

    @Test
    void parseSkill() {
        var args = ArgParser.parse(new String[] {"--skill", "/path/to/skill"});
        assertEquals(1, args.skillPaths().size());
    }

    @Test
    void parseTheme() {
        var args = ArgParser.parse(new String[] {"--theme", "dark"});
        assertEquals(1, args.themePaths().size());
    }

    @Test
    void parseFlag_noSession() {
        var args = ArgParser.parse(new String[] {"--no-session"});
        assertTrue(args.noSession());
    }

    @Test
    void parseFlag_noTools() {
        var args = ArgParser.parse(new String[] {"--no-tools"});
        assertTrue(args.noTools());
    }

    @Test
    void parseFlag_noToolsShort() {
        var args = ArgParser.parse(new String[] {"-nt"});
        assertTrue(args.noTools());
    }

    @Test
    void parseFlag_noExtensions() {
        var args = ArgParser.parse(new String[] {"--no-extensions"});
        assertTrue(args.noExtensions());
    }

    @Test
    void parseFlag_noSkills() {
        var args = ArgParser.parse(new String[] {"--no-skills"});
        assertTrue(args.noSkills());
    }

    @Test
    void parseFlag_noThemes() {
        var args = ArgParser.parse(new String[] {"--no-themes"});
        assertTrue(args.noThemes());
    }

    @Test
    void parseFlag_noContextFiles() {
        var args = ArgParser.parse(new String[] {"--no-context-files"});
        assertTrue(args.noContextFiles());
    }

    @Test
    void parseFlag_noPromptTemplates() {
        var args = ArgParser.parse(new String[] {"--no-prompt-templates"});
        assertTrue(args.noPromptTemplates());
    }

    @Test
    void parseFlag_print() {
        var args = ArgParser.parse(new String[] {"--print"});
        assertTrue(args.print());
    }

    @Test
    void parseFlag_resume() {
        var args = ArgParser.parse(new String[] {"--resume"});
        assertTrue(args.resume());
    }

    @Test
    void parseFlag_continue() {
        var args = ArgParser.parse(new String[] {"--continue"});
        assertTrue(args.continueSession());
    }

    @Test
    void parseFlag_recover() {
        var args = ArgParser.parse(new String[] {"--recover"});
        assertTrue(args.recoverSession());
    }

    @Test
    void parseFlag_listModels() {
        var args = ArgParser.parse(new String[] {"--list-models"});
        assertTrue(args.listModels());
    }

    @Test
    void parseFlag_listModelsWithFilter() {
        var args = ArgParser.parse(new String[] {"--list-models", "openai"});
        assertTrue(args.listModels());
        assertEquals("openai", args.listModelsFilter());
    }

    @Test
    void parseFlag_verbose() {
        var args = ArgParser.parse(new String[] {"--verbose"});
        assertTrue(args.verbose());
    }

    @Test
    void parseApproveFlags() {
        assertTrue(ArgParser.parse(new String[] {"--approve"}).approveProject());
        assertTrue(ArgParser.parse(new String[] {"-a"}).approveProject());
        assertTrue(ArgParser.parse(new String[] {"--no-approve"}).noApproveProject());
        assertTrue(ArgParser.parse(new String[] {"-na"}).noApproveProject());
    }

    @Test
    void parseFlag_help() {
        var args = ArgParser.parse(new String[] {"--help"});
        assertTrue(args.help());
    }

    @Test
    void parseFlag_version() {
        var args = ArgParser.parse(new String[] {"--version"});
        assertTrue(args.version());
    }

    @Test
    void parseFlag_agent() {
        var args = ArgParser.parse(new String[] {"--agent"});
        assertTrue(args.agent());
    }

    @Test
    void parseFlag_worker() {
        var args = ArgParser.parse(new String[] {"--worker"});
        assertTrue(args.worker());
    }

    @Test
    void parseFileArgsAtSign() {
        var args = ArgParser.parse(new String[] {"@file.txt"});
        assertEquals(1, args.fileArgs().size());
        assertEquals("file.txt", args.fileArgs().get(0));
    }

    @Test
    void parsePromptArgsPlain() {
        var args = ArgParser.parse(new String[] {"hello", "world"});
        assertEquals(2, args.promptArgs().size());
        assertEquals("hello", args.promptArgs().get(0));
    }

    @Test
    void parsePrintWithPromptArg() {
        var args = ArgParser.parse(new String[] {"--print", "what is java?"});
        assertTrue(args.print());
        assertEquals(1, args.promptArgs().size());
        assertEquals("what is java?", args.promptArgs().get(0));
    }

    /**
     * A value is given as {@code --flag=value}, as documented; a bare flag is a switch, so what follows it is the
     * prompt rather than the flag's value.
     */
    @Test
    void parseExtensionFlags() {
        var args = ArgParser.parse(new String[] {"--myflag=value"});
        assertEquals(1, args.extensionFlags().size());
        assertEquals("value", args.extensionFlags().get("myflag"));
        assertEquals(0, args.promptArgs().size());

        var bare = ArgParser.parse(new String[] {"--myflag", "do the thing"});
        assertEquals("true", bare.extensionFlags().get("myflag"));
        assertEquals(List.of("do the thing"), bare.promptArgs(), "a switch leaves the prompt alone");
    }

    @Test
    void parseExtensionFlagWithoutValue() {
        var args = ArgParser.parse(new String[] {"--flag"});
        assertEquals("true", args.extensionFlags().get("flag"));
    }

    @Test
    void parseExtensionFlagWithEquals() {
        var args = ArgParser.parse(new String[] {"--key=val"});
        assertEquals("val", args.extensionFlags().get("key"));
    }

    @Test
    void emptyArgsDefaultsToEmpty() {
        var args = ArgParser.parse(new String[] {});
        assertNull(args.provider());
        assertNull(args.model());
        assertEquals(Args.OutputMode.TEXT, args.outputMode());
        assertFalse(args.noSession());
    }

    @Test
    void missingValueThrows() {
        assertThrows(IllegalArgumentException.class, () -> {
            ArgParser.parse(new String[] {"--provider"});
        });
    }

    @Test
    void dashFlagsAreIgnored() {
        var args = ArgParser.parse(new String[] {"-x"});
        assertEquals(0, args.promptArgs().size());
        assertEquals(0, args.fileArgs().size());
    }

    @Test
    void promptTemplateArgument() {
        var args = ArgParser.parse(new String[] {"--prompt-template", "/path/tmpl"});
        assertEquals(1, args.promptTemplatePaths().size());
    }

    @Test
    void frontendSubcommandAcp() {
        var args = ArgParser.parse(new String[] {"acp"});
        assertEquals("true", args.extensionFlags().get("acp"));
        assertEquals(0, args.promptArgs().size());
    }

    @Test
    void frontendSubcommandTelegram() {
        var args = ArgParser.parse(new String[] {"telegram"});
        assertEquals("true", args.extensionFlags().get("telegram"));
        assertEquals(0, args.promptArgs().size());
    }

    @Test
    void frontendSubcommandWebTakesAddress() {
        var args = ArgParser.parse(new String[] {"web", "0.0.0.0:8080"});
        assertEquals("0.0.0.0:8080", args.extensionFlags().get("web"));
        assertEquals(0, args.promptArgs().size());
    }

    @Test
    void frontendSubcommandWebWithoutAddress() {
        var args = ArgParser.parse(new String[] {"web"});
        assertEquals("true", args.extensionFlags().get("web"));
    }

    /**
     * Regression: a value-optional flag before the subcommand used to eat it.
     * {@code pijota --suggest web 127.0.0.1:8080} gave "web" to --suggest as its guidance, left no frontend at all, and
     * the address fell through to the prompt, so pijota ran one headless turn asking the model about an address instead
     * of serving anything on it.
     */
    @Test
    void aValueOptionalFlagDoesNotSwallowTheFrontendSubcommand() {
        var args = ArgParser.parse(new String[] {"--suggest", "web", "127.0.0.1:8080"});

        assertEquals("true", args.extensionFlags().get("suggest"), "the bare on-switch, not the word \"web\"");
        assertEquals("127.0.0.1:8080", args.extensionFlags().get("web"), "the frontend still gets its address");
        assertEquals(0, args.promptArgs().size(), "and nothing is left over to be mistaken for a prompt");
    }

    /** The documented way to pass a value still passes any value, including one that names a frontend. */
    @Test
    void anExplicitValueIsStillTakenVerbatim() {
        var args = ArgParser.parse(new String[] {"--suggest=web"});
        assertEquals("web", args.extensionFlags().get("suggest"));
    }

    /**
     * A switch is a switch: the token after it is the prompt. {@code pj --todo fix the bug} filed "fix the bug" as the
     * flag's value, so print mode answered "No prompt provided" and the TUI started blank with the prompt gone.
     */
    @Test
    void aSwitchDoesNotSwallowThePromptAfterIt() {
        for (String flag : new String[] {"--todo", "--tmux", "--token-speed", "--whoami", "--browse-headless",
                "--no-jobs"}) {
            var args = ArgParser.parse(new String[] {flag, "fix", "the", "bug"});
            String name = flag.substring(2);
            assertEquals("true", args.extensionFlags().get(name), name);
            assertEquals(List.of("fix", "the", "bug"), args.promptArgs(), name);
        }
    }

    /** A value is given with {@code =}, for every extension flag; with a space the word is the prompt. */
    @Test
    void anExtensionFlagTakesItsValueOnlyWithEquals() {
        var args = ArgParser.parse(new String[] {"--browse=firefox", "--loop-max-iterations=5", "--browse-port",
                "9000"});
        assertEquals("firefox", args.extensionFlags().get("browse"));
        assertEquals("5", args.extensionFlags().get("loop-max-iterations"));
        assertEquals("true", args.extensionFlags().get("browse-port"));
        assertEquals(List.of("9000"), args.promptArgs());
    }

    @Test
    void consumesNextAgreesWithTheParser() {
        assertTrue(ArgParser.consumesNext("--model", "gpt-4"));
        assertTrue(ArgParser.consumesNext("--list-models", "deepseek"));
        assertFalse(ArgParser.consumesNext("--todo", "fix"));
        assertFalse(ArgParser.consumesNext("--verbose", "fix"));
        assertFalse(ArgParser.consumesNext("--continue", "--verbose"), "a flag is never a value");
    }

    @Test
    void frontendSubcommandTuiIsDefaultNoOp() {
        var args = ArgParser.parse(new String[] {"tui"});
        assertEquals(0, args.extensionFlags().size());
        assertEquals(0, args.promptArgs().size());
    }

    @Test
    void frontendNameIsSubcommandOnlyAsFirstToken() {
        // A frontend name that isn't the first positional is an ordinary prompt word, not a subcommand.
        var args = ArgParser.parse(new String[] {"fix", "the", "web"});
        assertEquals(0, args.extensionFlags().size());
        assertEquals(3, args.promptArgs().size());
    }

    private String help() {
        ArgParser.printHelp();
        return stdio.out();
    }

    /** {@code --help} is read in a terminal, and 80 columns is the one width every terminal has. */
    @Test
    void helpFitsAnEightyColumnTerminal() {
        for (String line : help().split("\n"))
            assertTrue(line.length() <= 80, line.length() + " columns: " + line);
    }

    @Test
    void narrowHelpWrapsWithoutBreakingWords() {
        ArgParser.printHelp(40);
        for (String line : stdio.out().split("\n"))
            assertTrue(line.length() <= 40, line.length() + " columns: " + line);
        assertFalse(stdio.out().contains("T\nUI"), stdio.out());
        assertFalse(stdio.out().contains("PROMPT\n..."), stdio.out());
        // Each flag keeps its description directly under it, indented below the flag rather than as its sibling.
        assertTrue(stdio.out().contains("  --print, -p [prompt]\n      Non-interactive"), stdio.out());
    }

    /**
     * The description column is hand-padded with literal spaces, which is exactly how it drifts: two of these rows sat
     * one column right of the other twenty-seven, and nothing said so.
     */
    @Test
    void theOptionColumnDoesNotDrift() {
        var column = Pattern.compile("^ {2}(\\S.*?)  +(\\S)");
        int rows = 0;
        for (String line : help().split("\n")) {
            var m = column.matcher(line);
            if (!line.startsWith("  -") || !m.find())
                continue;
            rows++;
            // At the column, or two spaces past a flag too long to fit before it.
            int start = m.start(2), flagEnd = m.end(1);
            assertTrue(start == 28 || (flagEnd > 26 && start == flagEnd + 2), "drifted to " + start + ": " + line);
        }
        assertTrue(rows > 20, "no option rows found; the help shape changed");
    }

    /** A description too long for the line hangs under its own column, not under the flag or at the margin. */
    @Test
    void aWrappedDescriptionHangsUnderItsOwnColumn() {
        var row = Pattern.compile("^ {2}\\S.*?  +(\\S)");
        int column = -1;
        int continuations = 0;
        for (String line : help().split("\n")) {
            var m = row.matcher(line);
            if (line.startsWith("  -") && m.find()) {
                column = m.start(1);
            } else if (line.startsWith("   ") && column > 0) {
                continuations++;
                assertEquals(column, line.indexOf(line.strip()), "hangs off its column: " + line);
            } else {
                column = -1;
            }
        }
        assertTrue(continuations > 0, "no wrapped description to check; the help shape changed");
    }

    /** Sections are separated by exactly one blank line; two read as the help having ended. */
    @Test
    void helpHasNoDoubleBlankLines() {
        assertFalse(help().contains("\n\n\n"), help());
    }

    /**
     * A binary is what most people have, and the repository is not part of it. Apache-2.0 §4(d) names three places the
     * attribution notices may live -- a NOTICE file, the documentation, "or, within a display generated by the
     * Derivative Works" -- and this command is the third. It has to carry the full texts, not a list of names, because
     * BSD-3-Clause wants its conditions and disclaimer reproduced and MIT wants its notice included, not cited.
     */
    @Test
    void theLicenseCommandPrintsTextsAndNotJustNames() {
        int code = LicenseCommand.run();
        String out = stdio.out();

        assertEquals(0, code);
        assertTrue(stdio.err().isEmpty(), "nothing on stderr when the texts are present: " + stdio.err());
        assertTrue(out.contains("Apache License"), "pijota's own license text is printed");
        assertTrue(out.contains("Version 2.0, January 2004"), out.substring(0, Math.min(200, out.length())));
        for (String attribution : new String[] {"Arc90", "PDF.js", "marked", "DOMPurify", "highlight.js", "Inter"})
            assertTrue(out.contains(attribution), attribution + " is embedded in the binary and must be attributed");
        assertFalse(out.contains("is missing from this build"), "the texts are packaged, not just referenced: " + out);
    }

    /** It sits beside --version, where people look for it, rather than as a top-level noun. */
    @Test
    void theLicenseFlagIsParsedLikeItsSiblings() {
        assertTrue(ArgParser.parse(new String[] {"--license"}).license());
        assertTrue(ArgParser.parse(new String[] {"--licence"}).license(), "the other spelling too");
        assertFalse(ArgParser.parse(new String[] {"--version"}).license());
        assertFalse(ArgParser.parse(new String[] {}).license());
    }

    /**
     * Discovery was otherwise reachable only from the TUI's /refresh, which leaves out the two setups that need it
     * most: a keyless local provider, which has no login to trigger it, and any headless run.
     */
    @Test
    void refreshModelsIsAFlagOfItsOwnAndTakesTheSameFilter() {
        assertTrue(ArgParser.parse(new String[] {"--refresh-models"}).refreshModels());
        assertFalse(ArgParser.parse(new String[] {"--list-models"}).refreshModels(),
                                        "listing must not ask the network");

        // The documented form. Without its own optionalValue the filter was taken as a prompt and silently ignored,
        // so the command listed everything and looked like it had worked.
        var filtered = ArgParser.parse(new String[] {"--refresh-models", "mylocal"});
        assertTrue(filtered.refreshModels());
        assertEquals("mylocal", filtered.listModelsFilter());
        assertTrue(filtered.promptArgs().isEmpty(), "the filter is not a prompt: " + filtered.promptArgs());

        assertNull(ArgParser.parse(new String[] {"--refresh-models"}).listModelsFilter(), "the filter is optional");
    }

    @Test
    void refreshModelsAppearsInHelpBesideItsTwin() {
        assertTrue(help().contains("--refresh-models"), "a flag nobody can find is a flag nobody uses");
    }

    /** After "--" every word is the prompt, including ones that look like options. */
    @Test
    void doubleDashEndsTheOptions() {
        var args = ArgParser.parse(new String[] {"-p", "--", "-x is broken", "--help", "me"});

        assertEquals(List.of("-x is broken", "--help", "me"), args.promptArgs());
        assertFalse(args.help());
    }

    /** A misspelled mode used to fall back to text: a wrapper expecting JSON events then parsed prose. */
    @Test
    void anUnknownModeIsAnError() {
        var thrown = assertThrows(ArgParser.ParseException.class,
                                        () -> ArgParser.parse(new String[] {"--mode", "jsno"}));
        assertTrue(thrown.getMessage().contains("jsno"));
    }

    /**
     * Every option takes its value either way, as in opencode: {@code --thinking=low} was filed as an unknown extension
     * flag, warned about, and ignored, so the run went on at the default level and exited 0.
     */
    @Test
    void everyOptionTakesItsValueAfterAnEqualsSignToo() {
        var args = ArgParser.parse(new String[] {"--thinking=low", "--max-turns=5",
                "--model=anthropic/claude-haiku-5-5", "--mode=json", "--print=a=b"});
        assertEquals("low", args.thinkingLevel());
        assertEquals(5, args.maxTurns());
        assertEquals("anthropic", args.provider());
        assertEquals("claude-haiku-5-5", args.model());
        assertEquals(Args.OutputMode.JSON, args.outputMode());
        assertEquals(List.of("a=b"), args.promptArgs(), "only the first = splits");
        assertEquals("openai", ArgParser.parse(new String[] {"--list-models=openai"}).listModelsFilter());
    }

    @Test
    void anExtensionFlagKeepsItsValueWhole() {
        var args = ArgParser.parse(new String[] {"--web=127.0.0.1:8080", "--todo"});
        assertEquals("127.0.0.1:8080", args.extensionFlags().get("web"));
        assertEquals("true", args.extensionFlags().get("todo"));
    }

    @Test
    void aValueOnAnOptionThatTakesNoneIsAUsageError() {
        var thrown = assertThrows(ArgParser.ParseException.class,
                                        () -> ArgParser.parse(new String[] {"--no-session=1"}));
        assertEquals("--no-session takes no value", thrown.getMessage());
    }

    @Test
    void anEmptyValueAfterTheEqualsSignIsAMissingValue() {
        var thrown = assertThrows(ArgParser.ParseException.class, () -> ArgParser.parse(new String[] {"--thinking="}));
        assertEquals("Missing value for --thinking", thrown.getMessage());
    }

    @Test
    void afterTheEndOfOptionsAnEqualsSignIsJustText() {
        assertEquals(List.of("--x=y", "z"), ArgParser.parse(new String[] {"--", "--x=y", "z"}).promptArgs());
    }
}
