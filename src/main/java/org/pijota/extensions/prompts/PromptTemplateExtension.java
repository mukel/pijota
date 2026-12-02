package org.pijota.extensions.prompts;

import org.pijota.config.ProjectTrust;
import org.pijota.extensions.Extension;
import org.pijota.extensions.ExtensionAPI;
import org.pijota.modes.SlashCommand;
import org.pijota.util.PijotaHome;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Turns the prompt templates found on disk into slash commands. */
public final class PromptTemplateExtension implements Extension {
    private final List<String> explicitPaths;
    private final List<PromptTemplate> templates;
    private ExtensionAPI api;

    public PromptTemplateExtension(List<String> explicitPaths) {
        this.explicitPaths = explicitPaths == null ? List.of() : List.copyOf(explicitPaths);
        this.templates = new CopyOnWriteArrayList<>();
    }

    @Override
    public String name() {
        return "prompt-templates";
    }

    @Override
    public String description() {
        return "Prompt template expansion via /<name> <args>";
    }

    @Override
    public void init(ExtensionAPI api) {
        this.api = api;
        reloadTemplates();
    }

    private void reloadTemplates() {
        String cwd = api.runtime().cwd().toString();
        var loaded = PromptTemplateLoader.load(cwd, explicitPaths, ProjectTrust.isTrusted(cwd));
        templates.clear();
        templates.addAll(loaded);

        // Registered whether or not there are any: /prompts is in the command list docs/commands.md documents, and
        // without this it answered "unknown command /prompts" -- which reads as a bug, not as "you have none".
        api.registerSlashCommand(new SlashCommand("prompts", "List available prompt templates", List.of(), _args -> {
            if (templates.isEmpty()) {
                api.runtime().setStatus("No prompt templates yet. Add <name>.md to .pijota/prompts/ in this project, or "
                                                + PijotaHome.resolve("prompts") + ", and it becomes /<name>.");
                return;
            }
            var sb = new StringBuilder();
            templates.stream().sorted(Comparator.comparing(PromptTemplate::name)).forEach(t -> {
                sb.append("\n  /").append(t.name());
                if (t.argumentHint() != null)
                    sb.append(' ').append(t.argumentHint());
                sb.append(" · ").append(t.description());
            });
            api.runtime().setStatus(sb.toString().stripLeading());
        }));

        if (templates.isEmpty())
            return;

        // register each template as a slash command
        for (var t : templates) {
            api.registerSlashCommand(new SlashCommand(t.name(), t.description(), t.argumentHint(), List.of(), args -> {
                String expanded = PromptTemplateLoader.expand(t.content(), PromptTemplateLoader.parseArgs(args));
                api.sendUserMessage(expanded);
            }));
        }

        // contribute to system prompt so LLM knows about available templates
        api.registerSystemPrompt(() -> PromptTemplateLoader.buildPrompt(templates));
    }
}
