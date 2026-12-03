package org.pijota.tui;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * What is running right now: the model's tool calls, and the user's own {@code !} command, along with a compact rolling
 * window of live stdout for commands that stream chunks.
 *
 * <p>
 * State only. Which of them the live tail line describes is a rendering question and stays with the interface, but
 * "what is in flight, and since when" is not -- it was two fields and a hand-rolled max scan inside a three-thousand
 * line class, reachable only by driving a terminal. The rule that matters is that the newest wins: a tool call fired
 * while a {@code !} command is still running must not leave the tail describing the older of the two.
 *
 * <p>
 * Concurrent by construction. Tool calls are entered and cleared from the agent's turn thread while the repaint reads
 * them from the UI thread.
 */
final class InFlight {

    private static final int MAX_LIVE_LINES = 4;
    private static final int MAX_PARTIAL_CHARS = 512;

    /** A tool call the model has started and whose result has not arrived. {@code args} is re-read when it lands. */
    record Tool(String name, String detail, Supplier<String> args, long startedAtMs) {
    }

    /** The user's own {@code !} command, which runs beside the turn rather than inside it. */
    record Shell(String command, long startedAtMs) {
    }

    /** Rolling tail buffer of recent non-blank lines plus an in-progress line, handling {@code \r} overwrites. */
    private static final class LiveOutput {
        private final ArrayDeque<String> lines = new ArrayDeque<>(MAX_LIVE_LINES);
        private final StringBuilder partial = new StringBuilder();
        private boolean pendingCr;

        synchronized void append(String delta) {
            if (delta == null || delta.isEmpty())
                return;
            for (int i = 0; i < delta.length(); i++) {
                char ch = delta.charAt(i);
                if (pendingCr) {
                    pendingCr = false;
                    if (ch == '\n') {
                        commitPartial();
                        continue;
                    }
                    // Bare \r without \n overwrites the current line (e.g. curl/pytest progress bars).
                    partial.setLength(0);
                }
                if (ch == '\r') {
                    pendingCr = true;
                } else if (ch == '\n') {
                    commitPartial();
                } else if (partial.length() < MAX_PARTIAL_CHARS) {
                    partial.append(ch);
                }
            }
        }

        private void commitPartial() {
            String line = partial.toString();
            partial.setLength(0);
            if (line.isBlank())
                return;
            if (lines.size() >= MAX_LIVE_LINES)
                lines.removeFirst();
            lines.addLast(line);
        }

        synchronized List<String> recentLines(int max) {
            if (max <= 0)
                return List.of();
            var all = new ArrayList<String>(lines.size() + 1);
            all.addAll(lines);
            if (!partial.isEmpty() && !partial.toString().isBlank())
                all.add(partial.toString());
            int from = Math.max(0, all.size() - max);
            return List.copyOf(all.subList(from, all.size()));
        }
    }

    private final Map<String, Tool> tools = new ConcurrentHashMap<>();
    private final Map<String, LiveOutput> toolOutput = new ConcurrentHashMap<>();
    private volatile Shell shell;
    private volatile LiveOutput shellOutput;

    void toolStarted(String callId, String name, String detail, Supplier<String> args, long startedAtMs) {
        tools.put(callId, new Tool(name, detail, args, startedAtMs));
    }

    void appendToolOutput(String callId, String delta) {
        if (callId == null || delta == null || !tools.containsKey(callId))
            return;
        toolOutput.computeIfAbsent(callId, k -> new LiveOutput()).append(delta);
    }

    List<String> toolOutputLines(String callId, int max) {
        LiveOutput out = callId == null ? null : toolOutput.get(callId);
        return out == null ? List.of() : out.recentLines(max);
    }

    /** Removes the call and hands back what was known about it, or null if it was never entered. */
    Tool toolFinished(String callId) {
        if (callId == null)
            return null;
        toolOutput.remove(callId);
        return tools.remove(callId);
    }

    void shellStarted(String command, long startedAtMs) {
        shellOutput = command == null ? null : new LiveOutput();
        shell = command == null ? null : new Shell(command, startedAtMs);
    }

    void appendShellOutput(String delta) {
        LiveOutput out = shellOutput;
        if (out != null && delta != null)
            out.append(delta);
    }

    List<String> shellOutputLines(int max) {
        LiveOutput out = shellOutput;
        return out == null ? List.of() : out.recentLines(max);
    }

    Shell shell() {
        return shell;
    }

    /** Active tool calls ordered oldest-first, non-destructive. */
    List<Map.Entry<String, Tool>> activeTools() {
        return tools.entrySet().stream().sorted(Comparator.comparingLong(e -> e.getValue().startedAtMs())).toList();
    }

    /** The most recently started tool call, or null when none is running. */
    Tool newestTool() {
        Tool newest = null;
        for (var tool : tools.values())
            if (newest == null || tool.startedAtMs() > newest.startedAtMs())
                newest = tool;
        return newest;
    }

    boolean noTools() {
        return tools.isEmpty();
    }

    /** Drops every call and returns them oldest-first, which is the order their headers are committed in. */
    List<Map.Entry<String, Tool>> takeAll() {
        var taken = activeTools();
        tools.clear();
        toolOutput.clear();
        return taken;
    }

    /** Forgets any leftovers from a turn that was interrupted or aborted before its results arrived. */
    void clearTools() {
        tools.clear();
        toolOutput.clear();
    }
}
