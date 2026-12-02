package org.pijota.tools;

import org.pijota.llm.ModelRegistry;
import org.pijota.llm.ToolSchema;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Answers which model is running, and how much context it has, so the model can size its own work. */
public final class WhoamiTool implements Tool {

    /** Read when asked: state pushed by a frontend reached it only from the terminal, so every other one had none. */
    private final Supplier<String> currentProvider;
    private final Supplier<String> currentModel;

    public WhoamiTool(Supplier<String> currentProvider, Supplier<String> currentModel) {
        this.currentProvider = currentProvider;
        this.currentModel = currentModel;
    }

    @Override
    public String name() {
        return "whoami";
    }

    @Override
    public String description() {
        return "Get information about the current model being used: its id, provider, display name, and context window size. "
                                        + "Use this tool when you need to know which model is currently active, e.g. to verify capabilities or context limits.";
    }

    @Override
    public Map<String, Object> schema() {
        return ToolSchema.object().build();
    }

    @Override
    public CompletableFuture<ToolResult> execute(String toolCallId, Args args, String sessionCwd) {
        return CompletableFuture.supplyAsync(() -> {
            String model = currentModel.get();
            String provider = currentProvider.get();

            if (model == null || provider == null) {
                return ToolResult.error("Model information not available");
            }

            var info = ModelRegistry.byId(model).orElse(null);

            var sb = new StringBuilder();
            sb.append("id: ").append(model).append('\n');
            sb.append("provider: ").append(provider).append('\n');
            if (info != null) {
                sb.append("name: ").append(info.displayName()).append('\n');
                sb.append("context: ").append(info.contextWindow()).append(" tokens").append('\n');
            }

            return ToolResult.success(sb.toString().trim());
        });
    }
}
