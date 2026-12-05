package org.pijota.llm;

import org.pijota.messages.Message;
import org.pijota.messages.ToolCall;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rewrites a conversation so another provider will accept it.
 *
 * <p>
 * Switching model mid-session hands the new provider a history shaped for the old one; the wire formats disagree on
 * tool calls, system messages and thinking, and a provider rejects the whole request over any of it.
 */
public final class MessageTransformer {
    private MessageTransformer() {}

    public static List<Message> transform(List<Message> messages, String targetProvider, String targetModel) {
        if (messages == null || messages.isEmpty())
            return List.of();
        var idMap = new LinkedHashMap<String, String>();
        var usedIds = new HashSet<String>();
        var adapted = new ArrayList<Message>(messages.size());

        for (var message : messages) {
            switch (message) {
                case Message.Assistant assistant ->
                    adapted.add(adaptAssistant(assistant, targetProvider, targetModel, idMap, usedIds));
                case Message.ToolResult result -> adapted.add(adaptToolResult(result, idMap));
                default -> adapted.add(message);
            }
        }

        return repairToolSequences(adapted);
    }

    private static Message.Assistant adaptAssistant(Message.Assistant assistant, String targetProvider,
                                    String targetModel, Map<String, String> idMap, Set<String> usedIds) {
        var calls = assistant.toolCalls();
        boolean sameModel = sameModel(assistant, targetProvider, targetModel);
        // Thinking goes back only to the model that wrote it, and to Anthropic only signed: a signature arrives when a
        // thinking block completes, so an Esc mid-thought (or a session saved before signatures were kept) leaves
        // thinking Anthropic rejects outright -- "thinking.signature: Field required", on every request after it.
        boolean unsigned = assistant.thinkingSignature() == null && "anthropic".equals(targetProvider);
        assistant = sameModel && !unsigned ? assistant : assistant.withThinking("");
        if (calls == null || calls.isEmpty() || sameModel) {
            return assistant;
        }

        var normalizedCalls = new ArrayList<ToolCall>(calls.size());
        boolean changed = false;
        for (var call : calls) {
            String oldId = call.id();
            String newId = ToolCallIdNormalizer.unique(oldId, targetProvider, usedIds);
            if (!Objects.equals(oldId, newId)) {
                idMap.put(oldId, newId);
                changed = true;
            }
            normalizedCalls.add(new ToolCall(newId, call.name(), call.arguments()));
        }

        if (!changed)
            return assistant;
        return new Message.Assistant(assistant.id(), assistant.timestamp(), assistant.content(),
                                        List.copyOf(normalizedCalls), assistant.thinking(), assistant.sourceProvider(),
                                        assistant.sourceModel());
    }

    private static boolean sameModel(Message.Assistant assistant, String targetProvider, String targetModel) {
        return assistant.sourceProvider() != null && assistant.sourceModel() != null
                                        && Objects.equals(assistant.sourceProvider(), targetProvider)
                                        && Objects.equals(assistant.sourceModel(), targetModel);
    }

    private static Message.ToolResult adaptToolResult(Message.ToolResult result, Map<String, String> idMap) {
        String mapped = idMap.getOrDefault(result.toolCallId(), result.toolCallId());
        String content = "bash".equals(result.toolName()) ? withoutColour(result.content()) : result.content();
        if (Objects.equals(mapped, result.toolCallId()) && Objects.equals(content, result.content()))
            return result;
        return new Message.ToolResult(result.id(), result.timestamp(), mapped, result.toolName(), content,
                                        result.isError(), result.details());
    }

    /** An SGR sequence: the escapes that only paint. Colons as well as semicolons, for {@code 38:2::r:g:b}. */
    private static final Pattern COLOUR = Pattern.compile("\u001B\\[[0-9;:]*m");

    /**
     * Command output with its colour codes taken out, for the model's copy only: the transcript and the session keep
     * them. A program drawing in truecolour prints some twenty bytes of escape per cell, so a 90 by 20 picture sent the
     * model 25K tokens it can do nothing with. The note says what is true on the other side of the screen: the user saw
     * the colour. Told only that codes were removed, models set out to verify colour they could not see.
     */
    static String withoutColour(String output) {
        if (output == null || output.indexOf('\u001B') < 0)
            return output;
        String plain = COLOUR.matcher(output).replaceAll("");
        return plain.equals(output)
                                        ? output
                                        : plain + "\n[shown to the user in colour; the colour codes are left out here]";
    }

    private static List<Message> repairToolSequences(List<Message> messages) {
        var repaired = new ArrayList<Message>(messages.size());
        var pending = new LinkedHashMap<String, String>();
        var satisfied = new LinkedHashSet<String>();

        for (var message : messages) {
            if (message instanceof Message.ToolResult toolResult) {
                satisfied.add(toolResult.toolCallId());
                repaired.add(message);
                continue;
            }

            flushSyntheticResults(repaired, pending, satisfied);
            if (message instanceof Message.Assistant assistant) {
                var calls = assistant.toolCalls();
                if (calls != null) {
                    for (var call : calls)
                        pending.put(call.id(), call.name());
                }
            }
            repaired.add(message);
        }

        flushSyntheticResults(repaired, pending, satisfied);
        return List.copyOf(repaired);
    }

    private static void flushSyntheticResults(List<Message> result, Map<String, String> pending,
                                    Set<String> satisfied) {
        if (pending.isEmpty())
            return;
        for (var entry : pending.entrySet()) {
            if (!satisfied.contains(entry.getKey())) {
                result.add(new Message.ToolResult(entry.getKey(), entry.getValue(), "No result provided", true));
            }
        }
        pending.clear();
        satisfied.clear();
    }
}
