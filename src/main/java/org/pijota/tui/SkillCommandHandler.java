package org.pijota.tui;

import org.pijota.extensions.skills.SkillLoader;

import java.util.List;

final class SkillCommandHandler {
    interface Host extends TuiHost {
        List<SkillLoader.Skill> skills();

        void submitAgentPrompt(String prompt, Runnable after);

        void showSessionWarning();

        void showSkillPicker(List<SkillItem> items);
    }

    private final Host host;

    SkillCommandHandler(Host host) {
        this.host = host;
    }

    /**
     * {@code /skills} is where you find a skill and use it: a picker whose selected row explains itself, and Enter puts
     * {@code /skill:<name> } on the prompt, to run as it is or with instructions typed after it.
     */
    void showSkills() {
        var skills = host.skills();
        if (skills.isEmpty()) {
            host.appendPlain(List.of(host.styled("statusText", "no skills" + TuiCopy.CHIP
                                            + "add one as .pijota/skills/<name>/SKILL.md or ~/.pijota/skills/<name>/SKILL.md")));
            return;
        }
        host.showSkillPicker(skills.stream().map(SkillItem::of).toList());
        host.clearPrompt();
        host.redrawPrompt();
    }

    void handleSkillCommand(String input) {
        var parsed = parseSkillCommand(input);
        var skill = SkillLoader.findByName(host.skills(), parsed.name());
        if (skill == null) {
            host.appendPlain(List.of(host.styled("toolError", "skill not found: " + parsed.name())));
            return;
        }
        String expanded = expandedPrompt(skill, parsed.instructions());
        host.appendPlain(host.promptEcho(input));
        long gen = host.beginBusy("waiting for model");
        host.redrawPrompt();
        host.submitAgentPrompt(expanded, () -> {
            host.showSessionWarning();
            host.endBusy(gen);
        });
    }

    static ParsedSkillCommand parseSkillCommand(String input) {
        String rest = input.substring("/skill:".length());
        String name = rest;
        String instructions = "";
        int space = rest.indexOf(' ');
        if (space > 0) {
            name = rest.substring(0, space);
            instructions = rest.substring(space + 1).trim();
        }
        return new ParsedSkillCommand(name, instructions);
    }

    static String expandedPrompt(SkillLoader.Skill skill, String instructions) {
        return "# Skill: " + skill.name() + "\n\n" + skill.content()
                                        + (instructions == null || instructions.isEmpty()
                                                                        ? ""
                                                                        : "\n\n# Instructions\n\n" + instructions);
    }

    record ParsedSkillCommand(String name, String instructions) {
    }
}
