package org.pijota.extensions.mcp;

import java.util.List;
import java.util.Map;

/**
 * A resolved MCP server definition: how to launch it (stdio transport) and the environment it needs. Produced by
 * {@link McpConfig} from {@code mcp.json}, with {@code ${VAR}} placeholders already expanded.
 *
 * @param name
 *            logical server name (the JSON key); used to namespace its tools as {@code mcp__<name>__<tool>}
 * @param deferred
 *            whether its tools wait for {@code tool_search}; null when the config does not say, which defers them
 *            unless {@code --no-mcp-defer}
 * @param description
 *            what the server is for, in a line: the model reads it in the {@code mcp_servers} section to know what to
 *            search for; null when not given
 */
public record McpServerConfig(String name, String command, List<String> args, Map<String, String> env, boolean enabled,
                                Boolean deferred, String description) {

    public McpServerConfig(String name, String command, List<String> args, Map<String, String> env, boolean enabled) {
        this(name, command, args, env, enabled, null, null);
    }

    public McpServerConfig {
        args = args == null ? List.of() : List.copyOf(args);
        env = env == null ? Map.of() : Map.copyOf(env);
    }
}
