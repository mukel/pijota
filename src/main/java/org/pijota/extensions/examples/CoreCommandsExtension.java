package org.pijota.extensions.examples;

import org.pijota.agent.PijotaSession;
import org.pijota.agent.SessionDescriptor;
import org.pijota.config.SettingsManager;
import org.pijota.extensions.Extension;
import org.pijota.extensions.ExtensionAPI;
import org.pijota.extensions.UiContext;
import org.pijota.extensions.jobs.JobRegistry;
import org.pijota.extensions.jobs.JobsExtension;
import org.pijota.llm.ModelInfo;
import org.pijota.llm.ModelRegistry;
import org.pijota.llm.ThinkingLevel;
import org.pijota.messages.Message;
import org.pijota.modes.SlashCommand;
import org.pijota.util.ErrorUtil;
import org.pijota.util.Util;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Built-in commands that work on every frontend. Each operates purely on {@link PijotaSession} and the active
 * {@link UiContext} (select/confirm/alert), so it renders natively wherever it runs: a terminal selector, a Telegram
 * inline keyboard, or a web dialog, with no per-UI code. Registered once in {@code AppBootstrap} for all frontends;
 * this is the generic home for feature access that previously had to be re-solved per UI.
 *
 * <p>
 * The TUI currently still intercepts some of these (e.g. {@code /model}) with a richer terminal-native handler; that is
 * a display-state optimization, not a second implementation of the feature; the logic of record lives here.
 */
public final class CoreCommandsExtension implements Extension {

    private static final int MAX_SESSION_CHOICES = 20;

    private final PijotaSession session;
    private final SettingsManager settings;
    private final JobRegistry jobs;
    private ExtensionAPI api;

    public CoreCommandsExtension(PijotaSession session, SettingsManager settings) {
        this(session, settings, null);
    }

    /**
     * The running-process surface lives here, not in the jobs extension, because {@code --no-jobs} is a capability
     * flag: its own help text names four tools, and taking the model's ability to launch background shell commands is
     * no reason to stop showing the user what is running or to take away their way to stop it. Ctrl+B is a user gesture
     * for the same reason.
     */
    public CoreCommandsExtension(PijotaSession session, SettingsManager settings, JobRegistry jobs) {
        this.session = session;
        this.settings = settings;
        this.jobs = jobs;
    }

    @Override
    public String name() {
        return "core-commands";
    }

    @Override
    public String description() {
        return "Built-in commands shared across all frontends";
    }

    @Override
    public void init(ExtensionAPI api) {
        this.api = api;
        if (jobs != null) {
            jobs.onCompletion(completion -> JobsExtension.notifyCompletion(api, completion));
            api.registerStatusLines(() -> JobsExtension.renderPanel(jobs.list()));
            // Direct user control (no model round-trip): mechanical actions get commands, language stays for intent.
            api.registerSlashCommand(new SlashCommand("jobs", "List background jobs (id, status, command)", List.of(),
                                            a -> showJobs()));
            api.registerSlashCommand(new SlashCommand("kill", "Stop a background job", "<id> [SIGTERM]", List.of(),
                                            this::killCommand));
        }
        api.registerSlashCommand(new SlashCommand("model", "Switch the active model (optionally: /model <query>)",
                                        List.of("models"), this::cmdModel));
        api.registerSlashCommand(new SlashCommand("new", "Start a new conversation", List.of("clear", "reset"),
                                        arg -> cmdNew()));
        api.registerSlashCommand(new SlashCommand("undo", "Undo the last user turn", List.of(), arg -> cmdUndo()));
        api.registerSlashCommand(new SlashCommand("compact", "Compact the conversation context", "[instructions]",
                                        List.of(), this::cmdCompact));
        api.registerSlashCommand(new SlashCommand("sessions", "Resume a previous session", List.of("resume"),
                                        arg -> cmdSessions()));
        api.registerSlashCommand(new SlashCommand("think", "Set reasoning effort", "[level]", List.of("thinking"),
                                        arg -> selectThinking(session, api.runtime().ui(), arg)));
        api.registerSlashCommand(new SlashCommand("usage", "Show token usage, cost & context", List.of(),
                                        arg -> api.runtime().ui().setStatus(usageSummary(session))));
        api.registerSlashCommand(new SlashCommand("status", "Show model, session and state", List.of(),
                                        arg -> api.runtime().ui().setStatus(statusSummary(session))));
        api.registerSlashCommand(new SlashCommand("name", "Set or show conversation name", "[text]", List.of(),
                                        arg -> nameSession(session, api.runtime().ui(), arg)));
    }

    private void cmdNew() {
        UiContext ui = api.runtime().ui();
        if (session.isBusy()) {
            ui.alert("/new is unavailable while a turn is running");
            return;
        }
        try {
            session.newSession(); // fires HistoryChanged → frontends re-render the (now empty) transcript
            ui.setStatus("started a new conversation");
        } catch (IOException e) {
            ui.alert("could not start a new session: " + e.getMessage());
        }
    }

    private void cmdUndo() {
        UiContext ui = api.runtime().ui();
        if (session.isBusy()) {
            ui.alert("/undo is unavailable while a turn is running");
            return;
        }
        if (session.undoLastUserTurn().isPresent()) // fires HistoryChanged on success
            ui.setStatus("undid the last turn");
        else
            ui.alert("nothing to undo");
    }

    /**
     * {@code /compact [instructions]}. The TUI and Telegram intercept it first with frontend-native rendering; this is
     * the handler of record the web and ACP frontends reach through the extension command list.
     */
    private void cmdCompact(String instructions) {
        UiContext ui = api.runtime().ui();
        if (session.isBusy()) {
            ui.alert("/compact is unavailable while a turn is running");
            return;
        }
        ui.setStatus("compacting the conversation\u2026"); // an LLM summarization can take a while; say it started
        try {
            // A compaction that happened reports itself, through the event every frontend shows; only "nothing to do"
            // is this command's to say. Compaction sheds only what the keep-recent budget doesn't.
            if (!session.compact(instructions == null ? "" : instructions))
                ui.setStatus("nothing to compact yet; compaction kicks in near the context limit");
        } catch (RuntimeException e) {
            ui.alert("compact failed: " + ErrorUtil.message(e));
        }
        // What the web queued while compacting has no turn end to carry it; a failed turn reports through its events.
        session.takeQueuedFollowUps().ifPresent(queued -> session.prompt(queued).exceptionally(err -> List.of()));
    }

    private void cmdSessions() {
        UiContext ui = api.runtime().ui();
        if (session.isBusy()) {
            ui.alert("/sessions is unavailable while a turn is running");
            return;
        }
        // resumableSessions() is sorted most-recent-first; cap the picker to a manageable, recent slice and label
        // each with the shared SessionDescriptor (name or first message + age): same labels every frontend shows.
        var recent = session.resumableSessions().stream().limit(MAX_SESSION_CHOICES).toList();
        var sessions = SessionDescriptor.describeResumable(recent); // skip empty/abandoned sessions, nothing to resume
        if (sessions.isEmpty()) {
            ui.alert("no previous sessions to resume");
            return;
        }
        ui.select("Resume session", sessions, SessionDescriptor::label, d -> resume(d.path()));
    }

    /** {@code /jobs}, the same listing jobs_list produces, shown to the user (not sent to the model). */
    private void showJobs() {
        api.sendMessage(new Message.Custom("jobs", JobsExtension.renderList(jobs.list())));
    }

    /** {@code /kill <id> [signal]}: terminate a job directly; reuses the jobs_kill body. */
    private void killCommand(String args) {
        String[] parts = args == null ? new String[0] : args.strip().split("\\s+");
        if (parts.length == 0 || parts[0].isBlank()) {
            api.sendMessage(new Message.Custom("jobs", "Usage: /kill <id> [SIGTERM]"));
            return;
        }
        String signal = parts.length > 1 ? parts[1] : "SIGKILL";
        api.sendMessage(new Message.Custom("jobs", JobsExtension.killJob(jobs, parts[0], signal).content()));
    }

    private void resume(Path file) {
        UiContext ui = api.runtime().ui();
        try {
            session.load(file); // fires HistoryChanged → frontends re-render the restored transcript
            ui.setStatus("resumed " + file.getFileName());
        } catch (IOException e) {
            ui.alert("could not load session: " + e.getMessage());
        }
    }

    /** {@code /model [query]}: switch the active model via the frontend's native selector (or directly on a match). */
    private void cmdModel(String arg) {
        UiContext ui = api.runtime().ui();
        if (session.isBusy()) {
            ui.alert("/model is unavailable while a turn is running");
            return;
        }
        var models = availableModels();
        if (models.isEmpty()) {
            ui.alert("no models available. Configure an API key first (pijota login)");
            return;
        }
        var matches = arg == null || arg.isBlank() ? models : models.stream().filter(m -> matches(m, arg)).toList();
        if (matches.isEmpty())
            ui.alert("no models match \"" + arg + "\"");
        else if (matches.size() == 1)
            switchTo(matches.getFirst());
        else
            ui.select("Switch model", matches, CoreCommandsExtension::label, this::switchTo);
    }

    private List<ModelInfo> availableModels() {
        return ModelRegistry.availableModels(settings);
    }

    private void switchTo(ModelInfo m) {
        UiContext ui = api.runtime().ui();
        String key = settings != null ? settings.resolveApiKey(m.provider()) : null;
        if (key == null || (key.isBlank() && SettingsManager.requiresApiKey(m.provider()))) {
            ui.alert("no API key for " + m.provider());
            return;
        }
        session.switchModel(m.provider(), m.id(), key, m.contextWindow());
        ui.setStatus("model: " + m.provider() + "/" + m.id());
    }

    private static boolean matches(ModelInfo m, String query) {
        String q = query.toLowerCase();
        return m.id().toLowerCase().contains(q) || m.displayName().toLowerCase().contains(q)
                                        || m.provider().toLowerCase().contains(q);
    }

    /** One-line token spend plus optional context window fill and budget summary. */
    public static String usageSummary(PijotaSession session) {
        double cost = session.totalCost();
        String spend = cost > 0 ? " · " + spendLabel(cost) : "";
        String base = "%s in · %s out%s".formatted(Util.fmtCount(session.totalInputTokens()),
                                        Util.fmtCount(session.totalOutputTokens()), spend);
        return base + contextLine(session.estimatedContextTokens(), contextWindow(session)) + budgetLine(session);
    }

    private static String spendLabel(double cost) {
        if (cost <= 0)
            return "$0";
        if (cost < 0.01)
            return "<$0.01";
        return String.format(Locale.ROOT, "$%.2f", cost);
    }

    /** A {@code "context X/Y (Z%)"} line for {@code /usage}, or {@code ""} when the window is unknown. */
    public static String contextLine(long used, long window) {
        if (window <= 0)
            return "";
        int pct = (int) Math.min(100, used * 100 / window);
        return "\ncontext %s/%s (%d%%)".formatted(Util.fmtCount(used), Util.fmtCount(window), pct);
    }

    /** Multi-line summary of session state, model, name, cwd, and token usage. */
    public static String statusSummary(PijotaSession session) {
        String state = session.isBusy() ? "busy" : "idle";
        ThinkingLevel effort = currentThinkingLevel(session);
        String model = session.llm().provider() + "/" + session.llm().model()
                                        + (effort != null ? " · " + effort.label() : "");
        String name;
        try {
            name = session.sessionName();
        } catch (Exception e) {
            name = null;
        }
        String label = name == null || name.isBlank() ? "unnamed" : name;
        return "status: " + state + "\nmodel: " + model + "\nsession: " + label + "\ncwd: " + session.cwd() + "\n"
                                        + usageSummary(session);
    }

    /** {@code /think [level]}: sets reasoning effort directly or opens a native effort picker. */
    public static void selectThinking(PijotaSession session, UiContext ui, String arg) {
        if (session.isBusy()) {
            ui.alert("/think is unavailable while a turn is running");
            return;
        }
        String query = arg == null ? "" : arg.strip();
        if (!query.isEmpty()) {
            if (!ThinkingLevel.isKnown(query)) {
                ui.alert("unknown thinking level \"" + query + "\". Try: " + String.join(", ", ThinkingLevel.names()));
                return;
            }
            ThinkingLevel level = ThinkingLevel.fromString(query);
            session.setThinkingLevel(level);
            ui.setStatus("thinking: " + level.label());
            ui.refresh();
            return;
        }
        ThinkingLevel current = currentThinkingLevel(session);
        ui.select("Reasoning effort", List.of(ThinkingLevel.values()), l -> l == current ? "✓ " + l.label() : l.label(),
                                        l -> {
                                            session.setThinkingLevel(l);
                                            ui.setStatus("thinking: " + l.label());
                                            ui.refresh();
                                        });
    }

    /** {@code /name [text]} sets the conversation's display name, or prints the current name when blank. */
    public static void nameSession(PijotaSession session, UiContext ui, String arg) {
        String text = arg == null ? "" : arg.strip();
        try {
            if (text.isEmpty()) {
                String name = session.sessionName();
                ui.setStatus(name == null || name.isBlank()
                                                ? "This conversation has no name yet. /name <text>."
                                                : name);
            } else {
                session.setSessionName(text);
                ui.setStatus("named: " + text);
            }
        } catch (IOException e) {
            ui.alert(ErrorUtil.message(e));
        }
    }

    private static ThinkingLevel currentThinkingLevel(PijotaSession session) {
        if (session.llm() != null && session.llm().thinkingLevel() != null)
            return session.llm().thinkingLevel();
        try {
            return session.latestThinkingLevel();
        } catch (Exception e) {
            return null;
        }
    }

    private static long contextWindow(PijotaSession session) {
        try {
            var m = session.latestModelSelection();
            return m == null ? 0 : m.contextWindow();
        } catch (Exception e) {
            return 0;
        }
    }

    private static String budgetLine(PijotaSession session) {
        Double budget = session.costBudget();
        return budget == null ? "" : "\nbudget $%.2f (%s spent)".formatted(budget, spendLabel(session.totalCost()));
    }

    private static String label(ModelInfo m) {
        return m.provider() + "/" + m.id() + "  (" + (int) (m.contextWindow() / 1024) + "K)";
    }
}
