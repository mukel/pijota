package org.pijota.tui;

import org.pijota.extensions.skills.SkillLoader;
import org.pijota.util.Util;

/**
 * A row of {@code /skills}. Everything shown comes out of a {@code SKILL.md} that pijota did not write, a project's
 * included, so it is made printable here, once, before any of it reaches the terminal.
 */
record SkillItem(String name, String description, String path) implements SelectorItem {
    static SkillItem of(SkillLoader.Skill skill) {
        String description = skill.description() == null ? "" : skill.description().strip().replaceAll("\\s+", " ");
        var source = skill.source();
        String path = source == null || !source.isAbsolute() ? "built-in" : Util.shortenCwd(source.toString());
        return new SkillItem(TerminalText.printable(skill.name()), TerminalText.printable(description),
                                        TerminalText.printable(path));
    }

    @Override
    public String searchText() {
        return name + " " + description;
    }

    @Override
    public String titleText() {
        return name;
    }

    /**
     * The description's first sentence. A skill's description is written for the model, to say when to load it, and
     * runs on for a paragraph of triggers; its first sentence says what the skill is.
     */
    @Override
    public String detailText() {
        return description.split("(?<=\\.)\\s", 2)[0];
    }

    /** In the slash menu after {@code /skill:}, so a skill's name never has to be remembered. */
    CompletionItem completion() {
        return new CompletionItem("/skill:" + name, detailText());
    }

    @Override
    public Details details() {
        return new Details(description, path);
    }
}
