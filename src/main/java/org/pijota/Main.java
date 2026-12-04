package org.pijota;

import org.pijota.acp.AcpFileTool;
import org.pijota.acp.AcpFrontend;
import org.pijota.acp.AcpPermissionExtension;
import org.pijota.agent.FileReferenceResolver;
import org.pijota.agent.HeadlessAgentRunner;
import org.pijota.agent.SessionExporter;
import org.pijota.agent.SessionManager;
import org.pijota.cli.ArgParser;
import org.pijota.cli.Args;
import org.pijota.cli.AuthCommand;
import org.pijota.cli.LicenseCommand;
import org.pijota.config.OAuthLogin;
import org.pijota.config.OAuthTokenStore;
import org.pijota.config.ProjectTrust;
import org.pijota.config.ProviderCatalog;
import org.pijota.config.SettingsManager;
import org.pijota.extensions.jobs.JobRegistry;
import org.pijota.extensions.prompts.PromptTemplateLoader;
import org.pijota.llm.ModelDisplay;
import org.pijota.llm.ModelInfo;
import org.pijota.llm.ModelRefresher;
import org.pijota.llm.ModelRegistry;
import org.pijota.llm.SetupRequiredException;
import org.pijota.messages.Message;
import org.pijota.modes.PrintMode;
import org.pijota.modes.RpcMode;
import org.pijota.modes.SlashCommand;
import org.pijota.telegram.TelegramChat;
import org.pijota.telegram.TelegramClient;
import org.pijota.telegram.TelegramFrontend;
import org.pijota.tui.AppendOnlyTui;
import org.pijota.util.Cli;
import org.pijota.util.CliErrorReporter;
import org.pijota.util.ParentWatch;
import org.pijota.util.PijotaHome;
import org.pijota.util.Platform;
import org.pijota.util.SelfRespawn;
import org.pijota.util.StartupTimer;
import org.pijota.util.Util;
import org.pijota.web.WebServer;
import org.pijota.worktree.WorktreeCommand;

import ch.qos.logback.classic.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

public final class Main {
    static {
        // Silence logback's startup status BEFORE the first logger (below) initializes the context. The console
        // belongs to the TUI / CliErrorReporter (see logback.xml). Set as a system property, not a <statusListener> in
        // logback.xml, because these messages are emitted during logback's bootstrap, before it parses the config: a
        // native image built from a shaded jar can't read logback's version from the merged manifest, WARNs about it,
        // and then dumps its whole status trail to stdout. This installs a no-op listener first, so nothing prints.
        if (System.getProperty("logback.statusListenerClass") == null)
            System.setProperty("logback.statusListenerClass", "ch.qos.logback.core.status.NopStatusListener");

        // Same window, same reason: logback substitutes ${...} when it parses the config, which is the first time a
        // logger is used. It only knows ${user.home}, so --verbose wrote to the real ~/.pijota/logs even when
        // PIJOTA_HOME pointed somewhere else, and the help text that named the log's location was wrong there.
        if (System.getProperty("pijota.logDir") == null)
            System.setProperty("pijota.logDir", PijotaHome.resolve("logs").toString());
    }

    private static final Logger logger = LoggerFactory.getLogger(Main.class);

    // SIGHUP is deliberately left at its default (terminate): closing a terminal ends the session it was running,
    // which is what every other terminal program does. Surviving the hangup is a job for nohup/setsid/tmux, and
    // ignoring it stranded `pijota web` holding its port with no way left to Ctrl-C it.

    public static void main(String[] args) {
        if (isAscii(System.getProperty("stdout.encoding")))
            useUtf8Streams();
        int exitCode = run(args);
        System.exit(exitCode);
    }

    /**
     * Whether Java took the terminal for ASCII, which it does whenever the locale is unset, {@code C} or {@code POSIX}:
     * a Docker image, cron, an ssh session that dropped {@code LANG}. Then every character past ASCII went out as
     * {@code ?}: the frame's rules and {@code ❯}, {@code pj -p}'s answer, and a typed {@code é} on its way to the
     * model. pijota's frame is drawn in characters ASCII has not got, so it is never the right answer; any other
     * charset is a locale someone chose and is left alone. The native binary settles its encodings at build time and
     * never asks.
     */
    static boolean isAscii(String encoding) {
        return encoding != null && Charset.isSupported(encoding)
                                        && Charset.forName(encoding).equals(StandardCharsets.US_ASCII);
    }

    /**
     * UTF-8 for {@code System.out}/{@code err}, and for the terminal JLine builds later, which reads these properties.
     */
    private static void useUtf8Streams() {
        for (String property : List.of("stdin.encoding", "stdout.encoding", "stderr.encoding"))
            System.setProperty(property, "UTF-8");
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
    }

    /**
     * {@code --verbose}: the same thing {@code PIJOTA_LOG_LEVEL=DEBUG} does, which is the only meaning "verbose" can
     * carry here -- the log file is the sole sink by design (see logback.xml), so there is no second, chattier console
     * to turn on. Set through logback's API rather than the property the config reads, because logback has already
     * configured itself by the time argv is parsed: this class's own logger is a static field.
     *
     * <p>
     * The flag was parsed and stored and nothing ever read it, so {@code --verbose} was advertised in {@code --help}
     * and did nothing at all.
     */
    private static void enableDebugLogging() {
        try {
            var root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
            // Qualified on purpose: this is logback's Logger, and the file already speaks SLF4J's.
            if (root instanceof ch.qos.logback.classic.Logger logbackRoot)
                logbackRoot.setLevel(Level.DEBUG);
        } catch (Throwable ignored) {
            // Another SLF4J binding, or none: --verbose is a diagnostic aid, never a reason to fail to start.
        }
    }

    static int run(String[] args) {
        try {
            SelfRespawn.storeArgs(args);
            if (args.length > 0 && "login".equals(args[0]))
                return login(args);
            if (args.length > 0 && "logout".equals(args[0]))
                return logout(args);
            if (args.length > 0 && "worktree".equals(args[0]))
                return WorktreeCommand.run(args);
            // Before ArgParser: `auth` has its own grammar and must work without resolving a model or building an LLM.
            if (args.length > 0 && AuthCommand.NAME.equals(args[0]))
                return AuthCommand.run(List.of(args).subList(1, args.length), new SettingsManager());

            var parsedArgs = ArgParser.parse(args);
            if (parsedArgs.verbose())
                enableDebugLogging();
            if (parsedArgs.help()) {
                ArgParser.printHelp();
                return 0;
            }
            if (parsedArgs.license())
                return LicenseCommand.run();
            if (parsedArgs.version()) {
                System.out.println("pijota v" + PijotaVersion.current());
                return 0;
            }
            if (parsedArgs.refreshModels())
                return refreshModels(parsedArgs.listModelsFilter());
            if (parsedArgs.listModels()) {
                listModels(parsedArgs.listModelsFilter());
                return 0;
            }
            if (parsedArgs.exportPath() != null)
                return exportSession(parsedArgs);

            if (!parsedArgs.worker() && shouldSupervise(parsedArgs))
                return Supervisor.run(args);

            // A worker outlives its supervisor only when the supervisor was killed outright, which no hook over there
            // can catch. See ParentWatch: this is the half that closes it.
            ParentWatch.arm(parsedArgs.worker());
            return runFrontend(parsedArgs);
        } catch (SetupRequiredException e) {
            // Not a crash: nothing is configured yet. Print the guidance plainly, without the failure framing.
            System.err.println(e.getMessage());
            return 1;
        } catch (ArgParser.ParseException e) {
            System.err.println(Cli.name() + ": " + e.getMessage());
            return 2;
        } catch (IllegalArgumentException | IllegalStateException e) {
            // Mostly a user's mistake (a model or provider that does not exist, a key that is not set), whose message
            // says what to do; "Pijota failed / Cause:" read as a crash. The log keeps the stack either way.
            return CliErrorReporter.fatal(e, null);
        } catch (Throwable e) {
            return CliErrorReporter.fatal("Pijota failed", e);
        }
    }

    /** Which frontend a set of args selects, in the order {@link #runFrontend} decides it. */
    enum Frontend {
        AGENT, TELEGRAM, WEB, ACP, RPC, PRINT, TUI
    }

    /**
     * The routing decision on its own, so the order can be asserted without a bootstrap.
     *
     * <p>
     * The order is the whole content of this method, and it was wrong: {@code RPC} sat below {@code PRINT}, which
     * claims any redirected stdin. Since JSON-RPC arrives on stdin by definition, {@code --mode rpc} was unreachable in
     * the only way it can be driven -- the request lines were concatenated into a prompt and answered in prose -- and
     * reachable only from a terminal, where nothing can speak to it.
     */
    static Frontend frontendFor(Args args, boolean stdinRedirected) {
        if (args.agent())
            return Frontend.AGENT;
        if (args.extensionFlags().containsKey("telegram"))
            return Frontend.TELEGRAM;
        if (args.extensionFlags().containsKey("web"))
            return Frontend.WEB;
        if (args.extensionFlags().containsKey("acp"))
            return Frontend.ACP;
        if (args.outputMode() == Args.OutputMode.RPC)
            return Frontend.RPC;
        if (args.print() || !args.promptArgs().isEmpty() || stdinRedirected)
            return Frontend.PRINT;
        return Frontend.TUI;
    }

    /**
     * {@code @file} goes with a one-shot prompt, and each must be attachable; both are checked before anything is
     * started, so a typo costs no turn. The terminal UI cannot start with text in its prompt, and dropping the file in
     * silence was what it did.
     */
    static void checkFileArgs(Args args, boolean stdinRedirected) {
        if (args.fileArgs().isEmpty())
            return;
        if (frontendFor(args, stdinRedirected) != Frontend.PRINT)
            throw new ArgParser.ParseException(
                                            "@file goes with a prompt: " + Cli.name() + " @shot.png \"what is this?\"");
        var resolver = new FileReferenceResolver(Path.of("").toAbsolutePath());
        for (String ref : args.fileArgs()) {
            String problem = resolver.unattachable(ref);
            if (problem != null)
                throw new ArgParser.ParseException(problem);
        }
    }

    private static int runFrontend(Args parsedArgs) throws Exception {
        checkFileArgs(parsedArgs, stdinRedirected());
        Warmup.start(); // overlap tool class-loading with the Jackson cold-start during bootstrap
        StartupTimer.mark("warmup started");
        try (var b = AppBootstrap.bootstrap(parsedArgs)) {
            StartupTimer.mark("bootstrap returned");

            // The interactive frontends ready their extensions in the background (MCP connects take seconds); the
            // headless ones send a prompt at once, so they wait for them first. Without it they had no MCP tools at
            // all, and neither did any sub-agent (--agent).
            if (parsedArgs.agent()) {
                b.extensions().ready();
                return HeadlessAgentRunner.run(b.llm(), b.extensions());
            }

            if (parsedArgs.extensionFlags().containsKey("telegram"))
                return runTelegram(b);

            if (parsedArgs.extensionFlags().containsKey("web"))
                return runWeb(b, parsedArgs.extensionFlags().get("web"));

            if (parsedArgs.extensionFlags().containsKey("acp"))
                return runAcp(b);

            // Before the print branch, not after it. RPC speaks JSON-RPC on stdin, so stdin is always a pipe when the
            // mode is used at all -- and the print branch claims any redirected stdin. That ordering made `--mode rpc`
            // unreachable in the only way it can be driven: the request lines were concatenated into a prompt and sent
            // to the model, which answered them in prose. The mode was only reachable from a terminal, where nothing
            // can
            // speak to it.
            if (parsedArgs.outputMode() == Args.OutputMode.RPC) {
                b.extensions().ready();
                RpcMode.run(b.session()::prompt);
                return 0;
            }

            if (parsedArgs.print() || !parsedArgs.promptArgs().isEmpty() || stdinRedirected()) {
                // Piped stdin and a prompt argument compose: the pipe carries the data, the argument the instruction
                // (`cat error.log | pj -p "what broke?"`). Reading stdin only when no prompt argument was given would
                // silently drop the piped content.
                String argPrompt = String.join(" ", parsedArgs.promptArgs());
                // A command is what was typed, never piped data. A prompt template expands, as in every frontend; any
                // other command has no UI to answer through here, and sent on, the model made one up (`pj -p
                // "/usage"`).
                argPrompt = expandTemplate(argPrompt, b.extensions().slashCommands(), parsedArgs.promptTemplatePaths(),
                                                b.session().cwd());
                String refusal = commandRefusal(argPrompt);
                if (refusal != null)
                    return CliErrorReporter.fatal(refusal);
                String piped = pipedInput(argPrompt);
                String raw = piped.isBlank() ? argPrompt : argPrompt.isBlank() ? piped : piped + "\n\n" + argPrompt;
                // Only the @file arguments go through the resolver, never the prompt: piped text mentioning a path
                // must stay text. Images, PDFs and audio come back as attachments, anything else inlined.
                var files = new FileReferenceResolver(Path.of(b.session().cwd())).expand(
                                                parsedArgs.fileArgs().stream().map(FileReferenceResolver::reference)
                                                                                .collect(Collectors.joining(" ")));
                String prompt = raw.isBlank() ? files.text() : files.text().isEmpty() ? raw : raw + "\n" + files.text();
                if (prompt.isBlank())
                    return CliErrorReporter.fatal("No prompt provided");
                b.extensions().ready();
                try {
                    return PrintMode.run(prompt, files.attachments(), b.session(), parsedArgs.outputMode());
                } finally {
                    // Warn before b.close() stops them: a background job outlives a turn, not a one-shot run.
                    warnRunningJobsAtExit(b.jobs());
                }
            }

            return runTui(parsedArgs, b);
        }
    }

    private static int runTui(Args parsedArgs, AppBootstrap.Result b) throws Exception {
        var theme = ThemeLoader.load(b.settings(), parsedArgs, b.cwd());
        var session = b.session();
        var tui = new AppendOnlyTui(session, theme, b.llm().provider(), b.llm().model(), b.extensions().slashCommands(),
                                        b.settings(), b.extensions().skills(), b.extensions()::statusLines,
                                        b.extensions().keybindings());
        b.extensions().setTui(tui);
        tui.setJobRegistry(b.jobs()); // enables ctrl+b ctrl+b; always present, --no-jobs only takes the model's tools
        tui.syncThinkingLevel(b.llm().thinkingLevel());
        if (parsedArgs.resume())
            tui.requestSessionPicker();
        SelfRespawn.markStartupHealthy(); // TUI constructed → a healthy startup (extensions ready in the background)
        // Defer extension readiness off the first-paint path: MCP server connections alone block up to ~2.5s, and no
        // onReady work is needed to draw the prompt. MCP registers its tools late (honored on the next turn) by design,
        // so the prompt appears immediately while servers connect in the background.
        Thread.ofPlatform().name("pijota-extensions-ready").daemon(true).start(b.extensions()::ready);
        StartupTimer.mark("tui ready");
        try {
            tui.run(PijotaVersion.current(), b.cwd());
            return 0;
        } finally {
            b.close();
            tui.close();
            // Read after tui.close() restores the terminal, once nothing else writes to stdout. A self-rebuild comes
            // back on its own, so it is not told how to come back.
            String hint = SelfRespawn.isPending() ? null : resumeHint(session.sessionFile(), session.messages());
            if (hint != null)
                System.out.println(hint);
        }
    }

    /**
     * Warns when a non-interactive run ends with background jobs still running before teardown stops them.
     */
    static void warnRunningJobsAtExit(JobRegistry jobs) {
        if (jobs == null)
            return;
        long running = jobs.list().stream().filter(JobRegistry.Status::running).count();
        if (running > 0)
            System.err.println("pijota: stopped " + running + " background job" + (running == 1 ? "" : "s")
                                            + " still running when the run ended (a job outlives a turn, not a run;"
                                            + " use the TUI, or read it before the last turn ends)");
    }

    /** The typed prompt with a prompt template it names expanded, as the terminal expands it; otherwise as typed. */
    static String expandTemplate(String typed, List<SlashCommand> commands, List<String> templatePaths, String cwd) {
        var command = typed.stripLeading().startsWith("/") ? SlashCommand.find(commands, typed) : null;
        if (command == null)
            return typed;
        String[] parts = typed.strip().split("\\s+", 2);
        for (var template : PromptTemplateLoader.load(cwd, templatePaths, ProjectTrust.isTrusted(cwd)))
            if (template.name().equals(command.name()))
                return PromptTemplateLoader.expand(template.content(),
                                                PromptTemplateLoader.parseArgs(parts.length > 1 ? parts[1] : ""));
        return typed;
    }

    /**
     * Why print mode will not run a typed {@code /command}, or null for a prompt. Decided by shape, not by a list: the
     * terminal's own commands (/usage, /context, ...) are registered nowhere a list could read. A second slash makes a
     * path ({@code /usr/bin is broken}), which is the model's.
     */
    static String commandRefusal(String typed) {
        String token = typed.strip().split("\\s+", 2)[0];
        if (!token.startsWith("/") || token.indexOf('/', 1) >= 0)
            return null;
        return token + " is a command, and print mode only talks to the model: run it in the TUI, the web UI, "
                                        + "Telegram or an editor (ACP).";
    }

    /**
     * How to come back to the conversation just left, or null when there is none to come back to: no session file
     * ({@code --no-session}), or one nothing was said in. The id is whole, so it can never be ambiguous.
     */
    static String resumeHint(Path sessionFile, List<Message> messages) {
        if (sessionFile == null || messages.stream().noneMatch(m -> m instanceof Message.User))
            return null;
        String id = sessionFile.getFileName().toString().replaceFirst("\\.jsonl$", "");
        return "Resume this session with: pj --session " + id;
    }

    private static int runTelegram(AppBootstrap.Result b) {
        String token = System.getenv("TELEGRAM_BOT_TOKEN");
        if (token == null || token.isBlank())
            return CliErrorReporter.fatal("Set TELEGRAM_BOT_TOKEN to run the Telegram bot (--telegram)");

        String chatIdEnv = System.getenv("TELEGRAM_CHAT_ID");
        if (chatIdEnv == null || chatIdEnv.isBlank())
            return CliErrorReporter.fatal("Set TELEGRAM_CHAT_ID to the chat this bot serves (this build is single-chat)");

        long allowedChat = Long.parseLong(chatIdEnv.trim());
        var client = new TelegramClient(token);
        var session = b.session();
        var chat = new TelegramChat(allowedChat, session, client, b.settings());
        b.extensions().setTui(chat.ui());
        // Defer extension readiness (MCP connects block up to ~2.5s) so the bot starts polling immediately.
        Thread.ofPlatform().name("pijota-extensions-ready").daemon(true).start(b.extensions()::ready);

        try {
            client.setMyCommands(TelegramChat.menuCommands(b.extensions().slashCommands()));
            client.setMyShortDescription("Your pijota coding agent, in chat.");
            client.setMyDescription("Pijota coding agent. Just type to chat; use /help for commands. "
                                            + "Long answers arrive as file attachments.");
        } catch (RuntimeException e) {
            logger.warn("Could not register Telegram bot metadata: {}", e.getMessage());
        }
        System.out.println("[telegram] bot started for chat " + allowedChat + "; polling…");
        var frontend = new TelegramFrontend(client, chatId -> chat, chatId -> chatId == allowedChat);
        SelfRespawn.markStartupHealthy();
        try {
            frontend.run();
            return 0;
        } finally {
            chat.close();
        }
    }

    private static int runWeb(AppBootstrap.Result b, String flagValue) {
        var addr = WebServer.parseAddress(flagValue);
        var session = b.session();
        // Secure by default on the network: a non-loopback bind is token-gated (the agent runs shell + edits files, so
        // an open LAN endpoint is dangerous). Loopback stays open; only the local user can reach it.
        String token = addr.isLoopback() ? null : WebServer.newPairingToken();
        var server = new WebServer(session, addr.host(), addr.port(), b.llm(), b.extensions()::statusLines,
                                        b.extensions().slashCommands(), token);
        b.extensions().setTui(server.ui());
        // Defer extension readiness (MCP connects block up to ~2.5s) so the server starts serving immediately.
        Thread.ofPlatform().name("pijota-extensions-ready").daemon(true).start(b.extensions()::ready);
        try {
            server.start();
            SelfRespawn.markStartupHealthy();
            System.out.println("[web] pijota web ui on http://" + addr.host() + ":" + addr.port()
                                            + " (Ctrl-C to stop)");
            if (token != null)
                System.out.println("[web] non-loopback bind, token-gated; scan to pair:");
            WebServer.accessBanner(addr.host(), addr.port(), token).forEach(System.out::println);
            Thread.currentThread().join();
            return 0;
        } catch (Exception e) {
            throw new RuntimeException("web server failed", e);
        } finally {
            server.close();
        }
    }

    private static int runAcp(AppBootstrap.Result b) throws Exception {
        var session = b.session();
        // No interactive selector over the wire in v1; the /question tool would block with no UI to answer it.
        b.tools().unregister("question");
        var frontend = new AcpFrontend(session, b.extensions().slashCommands(), b.llm().thinkingLevel());
        b.extensions().setTui(frontend.ui());
        // Gate mutating tools (write/edit/apply_patch/bash) behind the client's approval prompt.
        b.extensions().register(new AcpPermissionExtension(frontend::requestToolPermission));
        // Route read/write through the client's filesystem when it advertises the capability (editor buffers).
        b.tools().get("read").ifPresent(t -> b.tools().register(AcpFileTool.readOverride(t, frontend)));
        b.tools().get("write").ifPresent(t -> b.tools().register(AcpFileTool.writeOverride(t, frontend)));
        // Defer extension readiness (MCP connects block up to ~2.5s) so the agent answers the handshake immediately.
        Thread.ofPlatform().name("pijota-extensions-ready").daemon(true).start(b.extensions()::ready);
        SelfRespawn.markStartupHealthy();
        System.err.println("[acp] Pijota ACP mode active on stdio. Waiting for an editor client...");
        frontend.run(); // blocks reading stdin until the client disconnects (EOF)
        return 0;
    }

    private static int exportSession(Args args) throws Exception {
        var sm = new SessionManager(PijotaHome.resolve("sessions"));
        var cwd = System.getProperty("user.dir");
        boolean chosenForYou = args.sessionPath() == null;
        Path sessionFile;
        if (chosenForYou) {
            sessionFile = sm.latestSession(cwd, null);
        } else {
            // The resolution /resume and the session picker already share: a path when it is one, otherwise an id or a
            // unique prefix of it. Export alone did Path.of, so the one name a session normally goes by -- the id the
            // picker and /tree both print -- was the one thing it would not accept.
            try {
                sessionFile = sm.resolveSession(cwd, args.sessionPath());
            } catch (IOException e) {
                return CliErrorReporter.fatal(e.getMessage());
            }
        }
        if (!Files.exists(sessionFile))
            return CliErrorReporter.fatal("Session file not found: " + sessionFile);

        Path output = Path.of(args.exportPath());
        String content = SessionExporter.forFile(sessionFile, output.getFileName().toString());
        Files.writeString(output, content);
        // Name what was read, not only where it landed. Without --session this takes the newest session in the
        // directory, which for anyone working there is the conversation they are in the middle of -- and "Exported to
        // out.md" looked identical whether that was a finished session or the live one, copied out whole.
        System.out.println("Exported " + sessionFile.getFileName() + (chosenForYou ? " (newest in this directory)" : "")
                                        + " to " + output + " -- " + Util.fmtCount(content.length()) + " chars");
        return 0;
    }

    /**
     * {@code --help} is universal, and every other subcommand honours it -- {@code login} took it as a provider name
     * and opened an interactive API-key prompt for a provider called "--help", synthesising {@code __HELP_API_KEY}.
     */
    private static boolean wantsHelp(String[] args) {
        return args.length > 1 && (args[1].equals("--help") || args[1].equals("-h"));
    }

    private static void printAuthUsage() {
        System.out.println("USAGE: " + Cli.name() + " login [provider] [model]");
        System.out.println("       " + Cli.name() + " logout [provider]");
        System.out.println();
        System.out.println("With no provider, both act on \"kimi-coding\".");
        System.out.println("A provider with OAuth starts a device login; otherwise you are asked for an API key.");
        System.out.println("`" + Cli.name() + " --list-models` shows the providers with a usable credential.");
    }

    private static int login(String[] args) throws Exception {
        if (wantsHelp(args)) {
            printAuthUsage();
            return 0;
        }
        String provider = args.length > 1 ? args[1] : "kimi-coding";
        String model = args.length > 2 ? args[2] : ModelRegistry.defaultModelForProvider(provider);
        var settings = new SettingsManager();

        var oauth = ProviderCatalog.oauth(provider);
        if (oauth.isPresent()) {
            var o = oauth.get();
            System.out.println("Starting OAuth login for " + provider + "...");
            OAuthLogin.TokenResult result;
            if (o.oauthTokenEndpoint() != null && !o.oauthTokenEndpoint().isBlank()) {
                result = OAuthLogin.loginOpenAI(o.deviceEndpoint(), o.tokenEndpoint(), o.oauthTokenEndpoint(),
                                                o.clientId(), System.out::println);
            } else {
                result = OAuthLogin.login(o.deviceEndpoint(), o.tokenEndpoint(), o.clientId(), o.scope(),
                                                System.out::println);
            }
            String tokenUrl = o.oauthTokenEndpoint() != null && !o.oauthTokenEndpoint().isBlank()
                                            ? o.oauthTokenEndpoint()
                                            : o.tokenEndpoint();
            var store = new OAuthTokenStore();
            store.save(provider, result.accessToken(), result.refreshToken(), result.expiresAt(), result.accountId(),
                                            tokenUrl, o.clientId());
            settings.setDefaultModelForProvider(provider, model);
            System.out.println("Logged in to " + provider + " using default model " + model + ".");
            reportDiscoveredModels(settings);
            return 0;
        }

        String key = readSecret("API key for " + provider + " (" + settings.apiKeyHint(provider) + "): ");
        if (key == null || key.isBlank())
            return CliErrorReporter.fatal("No API key entered");

        settings.saveApiKey(provider, key.strip(), model);
        System.out.println("Logged in to " + provider + " using default model " + model + ".");
        reportDiscoveredModels(settings);
        return 0;
    }

    private static int logout(String[] args) throws Exception {
        if (wantsHelp(args)) {
            printAuthUsage();
            return 0;
        }
        String provider = args.length > 1 ? args[1] : "kimi-coding";
        var settings = new SettingsManager();
        var oauthStore = new OAuthTokenStore();
        // It reported a removal either way, so `pijota logout typo` cheerfully confirmed deleting a credential that
        // never existed -- and left the real one in place under its correct name.
        boolean hadKey = settings.config().apiKeys() != null && settings.config().apiKeys().containsKey(provider);
        boolean hadOAuth = oauthStore.hasToken(provider);
        if (hadKey)
            settings.removeApiKey(provider);
        if (hadOAuth)
            oauthStore.remove(provider);
        if (hadKey || hadOAuth) {
            String what = hadKey && hadOAuth ? "credentials" : hadOAuth ? "OAuth token" : "API key";
            System.out.println("Removed stored " + what + " for " + provider + ".");
            ModelRefresher.afterCredentialChange(settings);
        } else {
            System.out.println("No stored credentials for " + provider + "; nothing to remove.");
        }
        return 0;
    }

    /**
     * Asks the newly-reachable providers what they serve, and says what came back.
     *
     * <p>
     * Logging in is the moment the answer changes, so it is the moment to ask; the discovered list is remembered, so no
     * later session has to ask again. Saying nothing here would leave the user to guess whether their new provider
     * brought anything with it.
     */
    private static void reportDiscoveredModels(SettingsManager settings) {
        ModelRefresher.afterCredentialChange(settings);
        System.out.println("`" + Cli.name() + " --list-models` now shows "
                                        + ModelRegistry.availableModels(settings).size() + " models you can reach.");
    }

    private static String readSecret(String prompt) {
        Console console = System.console();
        if (console != null) {
            char[] chars = console.readPassword(prompt);
            return chars == null ? null : new String(chars);
        }
        System.err.print(prompt);
        try {
            return new String(System.in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The width to lay {@code --list-models} out for.
     *
     * <p>
     * {@code COLUMNS} when the shell exports it, else 80, which is the one width every terminal has and the number
     * {@code --help} already commits to. Asking the terminal itself would mean building a JLine terminal for a command
     * that prints and exits: it reports {@code dumb} whenever the output is piped, which is much of this command's use,
     * and on a recent JDK it writes native-access warnings to stderr that a script does not want.
     */

    /**
     * One row per model, stacked onto a second line when a single line would not fit.
     *
     * <p>
     * The facts were laid out in fixed columns, so a row ran to 113 characters and wrapped mid-word on any normal
     * terminal, taking the alignment of everything below it with it. Ids are never truncated: the id is the thing you
     * have to type back. A gateway's ids ({@code fireworks/accounts/fireworks/models/...}) reach 51 characters on their
     * own, so on a narrow terminal the name gets its line and the facts get the next.
     */
    static List<String> modelRows(List<ModelInfo> models, int width) {
        var names = models.stream().map(m -> m.provider() + "/" + m.id()).toList();
        int factsColumn = models.stream().mapToInt(m -> ModelDisplay.summary(m).length()).max().orElse(0);
        int room = width - 2 - 2 - factsColumn; // indent, gap, and the facts the row has to end with

        // The column is the longest name that still leaves room, not the longest name there is: one gateway id at 51
        // characters would otherwise stack all fifteen rows, and the table is what makes them comparable.
        int nameColumn = names.stream().mapToInt(String::length).filter(len -> len <= room).max().orElse(0);

        var rows = new ArrayList<String>(models.size());
        for (int i = 0; i < models.size(); i++) {
            boolean sideBySide = names.get(i).length() <= nameColumn;
            // Even on its own line the facts can outrun a very narrow terminal, so they shed from the end at the
            // separator: summary() is ordered so the modality goes first and the price last, and a shorter row that
            // is entirely true beats a full one cut through the middle of a number.
            int factsRoom = width - (sideBySide ? 2 + nameColumn + 2 : 6);
            rows.add(sideBySide
                                            ? "  " + padRight(names.get(i), nameColumn) + "  "
                                                                            + ModelDisplay.summary(models.get(i),
                                                                                                            factsRoom)
                                            : "  " + names.get(i) + System.lineSeparator() + "      " + ModelDisplay
                                                                            .summary(models.get(i), factsRoom));
        }
        return rows;
    }

    private static String padRight(String s, int width) {
        return s.length() >= width ? s : s + " ".repeat(width - s.length());
    }

    /**
     * Asks every configured provider what it serves, remembers the answer, and shows the result.
     *
     * <p>
     * The automatic refresh follows a credential change, which covers logging in and out but not the two cases that
     * have no login at all: a keyless local provider, and any headless run, where {@code /refresh} cannot be reached.
     * Those are exactly the setups whose models nothing else can know about.
     *
     * <p>
     * It prints the list afterwards because the question behind the command is "what can I run now", and answering with
     * a count alone would send the user straight to {@code --list-models}.
     */
    private static int refreshModels(String filter) {
        var settings = new SettingsManager();
        AppBootstrap.prepareModelCatalog(settings);
        var result = ModelRefresher.refresh(settings);

        System.out.println(result.summary());
        if (result.providersChecked() == 0)
            return 1;
        // Each failure on its own line, and never fatal: one unreachable provider must not discard what the others
        // answered, which has already been saved by this point.
        for (String error : result.errors())
            System.out.println("  could not ask " + error);
        System.out.println();
        listModels(filter);
        return result.errors().isEmpty() ? 0 : 1;
    }

    /**
     * What to say when {@code --list-models} matched nothing. Four dead ends with four different fixes, and naming the
     * wrong one sends someone to repair a setting that was never broken. When the filter is a provider we know, the
     * answer is about that provider: a catalogue with nothing in it for it yet is waiting on {@code --refresh-models}
     * (a provider whose models are not bundled looks broken otherwise), and a catalogue that has them is waiting on a
     * key. Otherwise it is an ordinary filter miss, or there is nothing usable at all.
     */
    static String noModelsMessage(String filter, int usableCount) {
        boolean filtered = filter != null && !filter.isBlank();
        var provider = filtered
                                        ? ProviderCatalog.find(filter.strip().toLowerCase(Locale.ROOT))
                                        : Optional.<ProviderCatalog.Provider>empty();
        if (provider.isPresent()) {
            var p = provider.get();
            var known = ModelRegistry.forProvider(p.id());
            if (known.isEmpty())
                return "No models known for " + p.displayName() + " yet. Run `" + Cli.name() + " --refresh-models "
                                                + p.id() + "` to ask it what it serves.";
            return Util.plural(known.size(), "model") + " known for " + p.displayName() + ", but none reachable. Set "
                                            + String.join(" or ", p.env()) + " (or run `" + Cli.name() + " login "
                                            + p.id() + "`).";
        }
        if (usableCount > 0 && filtered)
            return "No model matching \"" + filter + "\" among the " + usableCount + " you can reach. `" + Cli.name()
                                            + " --list-models` lists them all.";
        // Name the filter here too: both dead ends have to say which one you hit, or "no usable models" reads as a
        // verdict on what you typed rather than on the keys you have.
        return "No usable models" + (filtered ? " matching \"" + filter + "\"" : "")
                                        + ". Set a provider API key (env or " + PijotaHome.resolve("settings.json")
                                        + ") or run `" + Cli.name() + " login`.";
    }

    private static void listModels(String filter) {
        // Only models you can actually run: their provider has a key/OAuth token (or is keyless), matching every
        // frontend's /model picker. The catalog is far larger; the footer notes how many more need a key.
        var settings = new SettingsManager();
        AppBootstrap.prepareModelCatalog(settings);
        var usable = ModelRegistry.availableModels(settings);
        var models = ModelRegistry.search(usable, filter);
        boolean filtered = filter != null && !filter.isBlank();
        if (models.isEmpty()) {
            System.out.println(noModelsMessage(filter, usable.size()));
            return;
        }
        System.out.println("Available models:");
        for (String row : modelRows(models, Util.terminalWidth()))
            System.out.println(row);

        int known = ModelRegistry.search(ModelRegistry.KNOWN_MODELS, filter).size();
        int needKey = known - models.size();
        System.out.printf("%n%s%s%n", Util.plural(models.size(), "model"),
                                        needKey > 0 ? ", " + needKey + " more need a provider API key" : "");
    }

    /** What was piped to pijota, or "" when stdin is a terminal or says nothing. */
    private static String pipedInput(String argPrompt) {
        if (!stdinRedirected())
            return "";
        String piped = !argPrompt.isBlank() && stdinIsSocket()
                                        ? Util.readStdinIfItSpeaks(Duration.ofSeconds(1))
                                        : Util.readStdin();
        return piped != null ? piped : "";
    }

    /**
     * A socket on stdin is how Node and Bun spawn a child: the parent leaves it open and may never write to it. With a
     * prompt argument that is no input at all, and waiting for its end hung {@code pj -p "…"} forever. A pipe or a file
     * is input someone sent on purpose, and is read to the end however long its writer takes.
     */
    private static boolean stdinIsSocket() {
        return isSocket(Path.of("/dev/fd/0"));
    }

    /**
     * Whether {@code path} is a socket, by its file type. Asked of {@code /dev/fd/0}, it describes stdin itself on
     * Linux and macOS alike; {@code /proc}, which this used to read, exists only on Linux. False where the OS cannot
     * say.
     */
    static boolean isSocket(Path path) {
        try {
            return ((int) Files.getAttribute(path, "unix:mode") & 0170000) == 0140000; // S_IFMT, S_IFSOCK
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean stdinRedirected() {
        // Ask what stdin IS, not whether bytes have arrived: the native binary starts in ~10ms and can beat the
        // pipe's writer, so available()==0 races on `echo x | pj`. On Linux /proc names the fd's target; a pipe or
        // file means redirected (readStdin then blocks until EOF and gets everything), a tty means interactive.
        try {
            var fd0 = Path.of("/proc/self/fd/0");
            if (Files.exists(fd0)) {
                String target = Files.readSymbolicLink(fd0).toString();
                return !target.startsWith("/dev/pts") && !target.startsWith("/dev/tty");
            }
        } catch (Exception ignored) {
            // fall through to the console probes on platforms without /proc
        }
        Console console = System.console();
        if (console == null) {
            try {
                return System.in.available() > 0;
            } catch (Exception e) {
                return true;
            }
        }
        return !Util.consoleIsTerminal();
    }

    private static boolean shouldSupervise(Args args) {
        return !Platform.isNativeImage() && !args.agent() && !args.print() && args.promptArgs().isEmpty()
                                        && args.outputMode() != Args.OutputMode.RPC && !stdinRedirected();
    }

}
