package org.pijota.extensions.mcp;

import org.pijota.extensions.Extension;
import org.pijota.extensions.ExtensionAPI;
import org.pijota.extensions.ExtensionRuntime;
import org.pijota.messages.Message;
import org.pijota.modes.SlashCommand;
import org.pijota.tools.ToolRegistry;
import org.pijota.util.PijotaHome;
import org.pijota.util.Util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Bridges external MCP (Model Context Protocol) servers into pijota as tools. On {@link #onReady} it reads
 * {@code ~/.pijota/mcp.json} (+ project overrides), launches each configured server, performs the MCP handshake,
 * discovers its tools, and registers them in the live {@link ToolRegistry} (namespaced {@code mcp__<server>__<tool>}).
 * Tools are available to the model from the next turn. The extension is opt-in: with no config file it registers no
 * tools and spawns nothing.
 *
 * <p>
 * Servers are connected in parallel with a short bounded wait so fast servers are usable on the first turn while slow
 * ones (e.g. a cold {@code npx} download) register late without blocking startup. {@link #onShutdown} kills every
 * server process.
 *
 * <p>
 * The {@code /mcp} command manages the live set without restarting pijota: {@code list} (default),
 * {@code connect <name>}, {@code disconnect <name>} (kills the process and removes its tools),
 * {@code reconnect <name>}, and {@code reload} (re-reads the config and reconciles: connecting added servers,
 * disconnecting removed ones, restarting changed ones).
 */
public final class McpExtension implements Extension {

    private static final Logger log = LoggerFactory.getLogger(McpExtension.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration LIST_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(120);
    /** How long startup blocks for connections; stragglers register late (honored next turn). */
    private static final Duration STARTUP_WAIT = Duration.ofMillis(2500);

    private final Function<Path, List<McpServerConfig>> configLoader;
    private final McpTransport.Factory transports;
    private final Map<String, ServerState> servers = new ConcurrentHashMap<>();

    private ExtensionAPI api;
    private ExtensionRuntime runtime;
    // Two pools with distinct roles. lifecycle: serializes /mcp commands (connect/disconnect/reconnect/reload).
    // completion: cached pool used for parallel startup connects and McpClient async responses; per-server
    // synchronization on ServerState prevents a late startup connect from racing with /mcp commands on that server.
    private volatile ExecutorService lifecycle;
    private volatile ExecutorService completion;

    public McpExtension() {
        this(McpConfig::load, StdioTransport::open);
    }

    /** Test seam: inject the server list and a fake transport so no real process is spawned. */
    McpExtension(Function<Path, List<McpServerConfig>> configLoader, McpTransport.Factory transports) {
        this.configLoader = configLoader;
        this.transports = transports;
    }

    @Override
    public String name() {
        return "mcp";
    }

    @Override
    public Set<String> additionalFlagNames() {
        return Set.of("mcp-defer");
    }

    @Override
    public String description() {
        return "Bridges external MCP servers' tools into the session";
    }

    @Override
    public void init(ExtensionAPI api) {
        this.api = api;
        api.registerSlashCommand(new SlashCommand("mcp",
                                        "Manage MCP servers: list | connect | disconnect | reconnect <name> | reload",
                                        List.of("servers"), this::handleCommand));
        api.registerStatusLines(this::statusLines);
        api.registerSystemPrompt(() -> serversSection(configLoader.apply(api.runtime().cwd()),
                                        cfg -> deferred(cfg, api.runtime())));
    }

    /**
     * Whether a server's tools wait for {@code tool_search}: what its config says, else {@code --mcp-defer}, which is
     * on unless {@code --no-mcp-defer}. On by default, as pi keeps MCP tools out of the model's declarations: every
     * tool's schema rode along on every request, for servers most turns never touch.
     */
    static boolean deferred(McpServerConfig cfg, ExtensionRuntime runtime) {
        return cfg.deferred() != null ? cfg.deferred() : runtime.getFlag("mcp-defer", true);
    }

    /** Characters of a server's summary in {@link #serversSection}, and of the whole section, as pi allows. */
    static final int MAX_SUMMARY_CHARS = 250, MAX_SECTION_CHARS = 4096;

    /**
     * The {@code mcp_servers} system prompt section, as pi's: every enabled server whose tools are deferred, with its
     * one-line description, so the model knows what there is to search for; {@code tool_search} itself lists nothing
     * until asked. Built from the config, not the connections, so it is the same from the first request on and keeps
     * the cached prefix stable. Null when no server is deferred.
     */
    static String serversSection(List<McpServerConfig> configs,
                                    java.util.function.Predicate<McpServerConfig> deferred) {
        var listed = configs.stream().filter(c -> c.enabled() && deferred.test(c))
                                        .sorted(java.util.Comparator.comparing(McpServerConfig::name)).toList();
        if (listed.isEmpty())
            return null;
        var lines = new ArrayList<String>();
        lines.add("MCP servers whose tools are not declared to you. Load the tools of `tool_search` servers with "
                                        + "`tool_search`.");
        int size = lines.get(0).length();
        for (int i = 0; i < listed.size(); i++) {
            var cfg = listed.get(i);
            String summary = cfg.description() == null ? "" : cfg.description().strip().lines().findFirst().orElse("");
            if (summary.length() > MAX_SUMMARY_CHARS)
                summary = summary.substring(0, MAX_SUMMARY_CHARS - 1).stripTrailing() + "…";
            String line = "- mcp__" + McpToolBridge.sanitize(cfg.name()) + " (tool_search)"
                                            + (summary.isEmpty() ? "" : ": " + summary);
            String more = "- … " + (listed.size() - i) + " more server" + (listed.size() - i == 1 ? "" : "s")
                                            + "; find their tools with `tool_search`";
            if (size + 1 + line.length() + 1 + more.length() > MAX_SECTION_CHARS && i < listed.size() - 1) {
                lines.add(more);
                break;
            }
            lines.add(line);
            size += 1 + line.length();
        }
        return String.join("\n", lines);
    }

    @Override
    public void onReady(ExtensionRuntime runtime) {
        this.runtime = runtime;
        var configs = configLoader.apply(runtime.cwd());
        if (configs.isEmpty())
            return;
        var registry = runtime.tools();
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (var cfg : configs) {
            var state = new ServerState(cfg.name());
            state.config = cfg;
            servers.put(cfg.name(), state);
            // Disabled servers are tracked (visible in /mcp, startable via /mcp connect) but never auto-started.
            if (cfg.enabled())
                futures.add(CompletableFuture.runAsync(() -> connect(cfg, state, registry), completion()));
        }
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(STARTUP_WAIT.toMillis(),
                                            TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // Slow/failed servers either register late or show as offline; never block startup on them.
        }
    }

    @Override
    public void onShutdown(ExtensionRuntime runtime) {
        if (lifecycle != null)
            lifecycle.shutdownNow(); // stop accepting new lifecycle work first
        for (var state : servers.values()) {
            McpClient client = state.client;
            if (client != null) {
                try {
                    client.close(); // kills the process; fails any pending calls (on the completion pool)
                } catch (Exception e) {
                    log.debug("MCP {} close failed: {}", state.name, e.getMessage());
                }
            }
        }
        if (completion != null)
            completion.shutdownNow();
    }

    private void connect(McpServerConfig cfg, ServerState state, ToolRegistry registry) {
        synchronized (state) {
            state.config = cfg;
            if (state.connected())
                return;
            McpClient client = null;
            McpTransport transport = null;
            try {
                transport = transports.open(cfg, runtime.cwd());
                client = new McpClient(cfg.name(), transport, completion());
                client.connect(CONNECT_TIMEOUT);
                List<McpToolDescriptor> tools = client.listTools(LIST_TIMEOUT);
                boolean defer = deferred(cfg, runtime);
                for (var descriptor : tools) {
                    var def = McpToolBridge.toDefinition(cfg.name(), descriptor, client, CALL_TIMEOUT);
                    registry.register(defer ? def.withDeferred(true).toTool() : def.toTool());
                    state.toolNames.add(def.name());
                }
                state.client = client;
                state.error = null;
                log.info("MCP server {} connected: {} tool(s)", cfg.name(), tools.size());
            } catch (Exception e) {
                if (client != null)
                    client.close(); // don't leak the process + reader thread when the handshake/listing fails
                // The server's stderr usually names the actual cause (npm 404, missing binary, bad flag); without it
                // the only visible symptom is an undebuggable "disconnected".
                String tail = transport == null ? "" : transport.stderrTail();
                state.error = e.getMessage() + (tail.isBlank() ? "" : " · stderr: " + Util.ellipsize(tail, 220));
                log.warn("MCP server {} failed: {}", cfg.name(), state.error);
            } finally {
                // Connects finish asynchronously (startup, /mcp commands): repaint so the status lines reflect reality.
                runtime.refresh();
            }
        }
    }

    private void handleCommand(String input) {
        String[] parts = (input == null ? "" : input.trim()).split("\\s+", 2);
        String verb = parts[0];
        String target = parts.length > 1 ? parts[1].trim() : "";
        switch (verb) {
            case "" -> list();
            case "connect" -> lifecycle().execute(() -> connectCommand(target));
            case "disconnect" -> lifecycle().execute(() -> disconnectCommand(target));
            case "reconnect" -> lifecycle().execute(() -> reconnectCommand(target));
            case "reload" -> lifecycle().execute(this::reloadCommand);
            default -> runtime.setStatus("MCP: usage · /mcp [connect|disconnect|reconnect <name>|reload]");
        }
    }

    private void list() {
        if (servers.isEmpty()) {
            runtime.setStatus("No MCP servers configured (" + PijotaHome.resolve("mcp.json") + ")");
            return;
        }
        var sb = new StringBuilder("MCP servers\n");
        for (var state : servers.values()) {
            boolean up = state.connected();
            sb.append(up ? "  ✓ " : "  ✗ ").append(state.name);
            if (up)
                sb.append("  ").append(Util.plural(state.toolNames.size(), "tool"));
            else if (state.error != null)
                sb.append("  offline: ").append(state.error); // failed to connect
            else if (state.config != null && !state.config.enabled())
                sb.append("  disabled (enable in mcp.json, or /mcp connect ").append(state.name).append(")");
            else if (state.client != null)
                sb.append("  offline (died)"); // connected, then the process exited
            else
                sb.append("  idle"); // never started, or user-disconnected
            sb.append('\n');
        }
        sb.append("\n  /mcp connect|disconnect|reconnect <name> · /mcp reload");
        api.sendMessage(new Message.Custom("mcp", sb.toString()));
    }

    private void connectCommand(String name) {
        var state = require(name);
        if (state == null)
            return;
        if (state.connected()) {
            runtime.setStatus("MCP: " + name + " already connected");
            return;
        }
        runtime.setStatus("MCP: connecting " + name + "…");
        connectAndReport(state);
    }

    private void disconnectCommand(String name) {
        var state = require(name);
        if (state == null)
            return;
        closeAndUnregister(state);
        runtime.setStatus("MCP: disconnected " + name);
    }

    private void reconnectCommand(String name) {
        var state = require(name);
        if (state == null)
            return;
        runtime.setStatus("MCP: reconnecting " + name + "…");
        closeAndUnregister(state);
        connectAndReport(state);
    }

    /** Looks up a server by name, reporting "unknown server" to the status line (and returning null) if absent. */
    private ServerState require(String name) {
        var state = servers.get(name);
        if (state == null)
            runtime.setStatus("MCP: unknown server '" + name + "' (try /mcp reload)");
        return state;
    }

    /** (Re)connects an existing server using its last config and reports the resulting state. */
    private void connectAndReport(ServerState state) {
        connect(state.config, state, runtime.tools());
        runtime.setStatus("MCP: " + state.name + (state.connected() ? " connected" : " failed"));
    }

    /** Re-reads the config and reconciles the live set with it (add new, drop removed, restart changed). */
    private void reloadCommand() {
        var registry = runtime.tools();
        var desired = new LinkedHashMap<String, McpServerConfig>();
        for (var cfg : configLoader.apply(runtime.cwd()))
            desired.put(cfg.name(), cfg);
        int added = 0, removed = 0, updated = 0;
        for (var name : List.copyOf(servers.keySet())) {
            if (!desired.containsKey(name)) {
                closeAndUnregister(servers.remove(name));
                removed++;
            }
        }
        for (var cfg : desired.values()) {
            var state = servers.get(cfg.name());
            if (state == null) {
                state = new ServerState(cfg.name());
                state.config = cfg;
                servers.put(cfg.name(), state);
                if (cfg.enabled())
                    connect(cfg, state, registry);
                added++;
            } else if (!cfg.equals(state.config)) {
                closeAndUnregister(state);
                state.config = cfg;
                if (cfg.enabled())
                    connect(cfg, state, registry);
                updated++;
            }
        }
        runtime.setStatus("MCP reload: +" + added + " -" + removed + " ~" + updated);
    }

    /** Stops a server's process (failing in-flight calls) and removes its tools from the registry. */
    private void closeAndUnregister(ServerState state) {
        synchronized (state) {
            var registry = runtime.tools();
            McpClient client = state.client;
            if (client != null)
                client.close();
            for (String toolName : state.toolNames)
                registry.unregister(toolName);
            state.toolNames.clear();
            state.client = null;
        }
    }

    /** Single thread that serializes /mcp commands (connect/disconnect/reconnect/reload). */
    private synchronized ExecutorService lifecycle() {
        if (lifecycle == null)
            lifecycle = Executors.newSingleThreadExecutor(daemonThreads("mcp-lifecycle"));
        return lifecycle;
    }

    /** Concurrent pool where clients resolve request futures (handshake responses + tool-call results). */
    private synchronized ExecutorService completion() {
        if (completion == null)
            completion = Executors.newCachedThreadPool(daemonThreads("mcp"));
        return completion;
    }

    private List<String> statusLines() {
        if (servers.isEmpty())
            return List.of();
        var lines = new ArrayList<String>();
        for (var state : servers.values()) {
            if (state.connected())
                lines.add("🔌 mcp:" + state.name + "  ✓ " + state.toolNames.size() + " tools");
            else if (state.config == null || state.config.enabled())
                lines.add("🔌 mcp:" + state.name + "  ✗ offline"); // deliberately-disabled servers are not noise
        }
        return lines;
    }

    private static ThreadFactory daemonThreads(String prefix) {
        var counter = new AtomicInteger();
        return r -> {
            var t = new Thread(r, prefix + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** Mutable per-server connection state (visibility via volatile; tool list is a concurrent collection). */
    private static final class ServerState {
        final String name;
        final List<String> toolNames = new CopyOnWriteArrayList<>();
        volatile McpServerConfig config; // the config last used to connect (for reconnect + reload diffing)
        volatile McpClient client;
        volatile String error;

        ServerState(String name) {
            this.name = name;
        }

        /** Live connection state, derived from the client, so a server that died mid-session reads as offline. */
        boolean connected() {
            return client != null && client.alive();
        }
    }
}
