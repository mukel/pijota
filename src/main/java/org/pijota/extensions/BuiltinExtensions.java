package org.pijota.extensions;

import java.util.List;

/**
 * Catalog of the user-toggleable built-in extensions; the single source for rendering the extension section of
 * {@code --help}, so it can't drift from reality. Each is flipped uniformly with {@code --<name>} / {@code --no-<name>}
 * (or persisted in {@code settings.json} {@code "extensions"}), resolved by {@link ExtensionRegistry#isEnabled}. The
 * always-on core extensions (task, goal, schedule, mcp, inline-bash, btw, whimsical) aren't listed; they're not meant
 * to be toggled.
 */
public final class BuiltinExtensions {
    private BuiltinExtensions() {}

    public record Spec(String name, boolean enabledByDefault, String summary) {
    }

    public static final List<Spec> TOGGLEABLE = List.of(new Spec("auto-title", true,
                                    "Auto-generate a title for untitled sessions after the first turn"),
                                    new Spec("browse", false, "Web browsing via a real browser (--browse=chrome|firefox|safari)"),
                                    new Spec("jobs", true, "Background shell jobs (jobs_run / jobs_output / jobs_list / jobs_kill)"),
                                    new Spec("plan", false, "Read-only plan mode for safe code exploration"),
                                    new Spec("suggest", false, "Suggest the next message after a turn; Tab accepts (--suggest=<text|file> to customise)"),
                                    new Spec("tmux", false, "Supervise long-lived processes via tmux"),
                                    new Spec("todo", false, "Structured todo list with a live panel"),
                                    new Spec("token-speed", false, "Tokens/sec in the status bar"), new Spec(
                                                                    "transcendence", false,
                                                                    "Self-modification: edit/build/test/respawn pijota (JVM only)"),
                                    new Spec("whoami", false, "Model/provider info tool"),
                                    new Spec("skills", true, "Skill auto-discovery"),
                                    new Spec("prompt-templates", true, "Prompt-template slash commands"),
                                    new Spec("context-files", true, "AGENTS.md / CLAUDE.md context"));

    /**
     * Where an extension's description starts. The same column {@code --help} gives its OPTIONS descriptions: both
     * sections are flag lists in one document, and two flag columns four apart read as two documents.
     */
    private static final int DESCRIPTION_COLUMN = 28;

    /**
     * The {@code --help} block: one line per extension showing the flag that flips it from its default state. Not
     * wrapped here: {@code --help} folds every option row to the reader's width, this one included.
     */
    public static String helpSection() {
        var sb = new StringBuilder("EXTENSIONS (--<name> enables, --no-<name> disables; persist in settings.json \"extensions\"):\n");
        for (var s : TOGGLEABLE) {
            String flag = s.enabledByDefault() ? "--no-" + s.name() : "--" + s.name();
            String state = s.enabledByDefault() ? "on" : "off";
            sb.append(String.format("  %-" + (DESCRIPTION_COLUMN - 2) + "s%s [default: %s]%n", flag, s.summary(),
                                            state));
        }
        return sb.toString().stripTrailing();
    }
}
