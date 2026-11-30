package org.pijota.agent;

import org.pijota.messages.Message;
import org.pijota.messages.Usage;
import org.pijota.util.Util;

import java.util.List;
import java.util.function.Supplier;

/**
 * What a turn is doing, as it happens.
 *
 * <p>
 * Every frontend renders the same stream, so the terminal, the web UI and Telegram never drift on what a turn did.
 * Sealed: adding a case makes each frontend's switch fail to compile rather than quietly ignore it.
 */
public sealed interface AgentEvent {

    record TurnStart(int turn) implements AgentEvent {
    }
    record TurnEnd(int turn) implements AgentEvent {
    }

    record AssistantMessage(Message.Assistant message, Usage usage) implements AgentEvent {
    }

    /**
     * A tool call still being emitted by the model, with how many characters of arguments have arrived.
     *
     * <p>
     * Text and thinking stream to the screen, so a long answer visibly grows. A long tool call did not, and a write big
     * enough to take minutes was indistinguishable from a hang: the spinner turned and the seconds counted, which says
     * the process is alive, not that the model is still producing.
     */
    record ToolCallProgress(String toolName, int argumentChars) implements AgentEvent {
    }

    record ToolStart(String toolName, String toolCallId, Supplier<String> argumentsSupplier) implements AgentEvent {
    }
    record BashExecutionUpdate(String toolCallId, String delta) implements AgentEvent {
    }
    record ToolResult(Message.ToolResult message) implements AgentEvent {
    }

    record MessageStreamStart(String messageType) implements AgentEvent {
    }
    record MessageStreamDelta(String delta) implements AgentEvent {
    }
    record MessageStreamEnd(String messageType) implements AgentEvent {
    }
    record CompactionStream(String content, String thinking) implements AgentEvent {
    }
    record CompactionStreamEnd() implements AgentEvent {
    }

    record Compaction(List<Message> compactedMessages, int oldCount, int estimatedChars, int estimatedTokens,
                                    String summary, String reason) implements AgentEvent {
        /**
         * The compaction in one line, as every frontend reports it -- manual or automatic alike, since this event is
         * the one report of a compaction: "120 → 14 messages · ~31k tokens · auto".
         */
        public String line() {
            return oldCount + " → " + compactedMessages.size() + " messages · ~" + Util.fmtCount(estimatedTokens)
                                            + " tokens" + (reason == null || reason.isBlank() ? "" : " · " + reason);
        }
    }

    /**
     * A message the user queued while a turn ran has just been sent, as typed. Frontends show it here rather than when
     * it was queued: until now it could still be withdrawn or dropped by a stop, and shown early it would sit in the
     * transcript above the end of the answer it was queued behind.
     */
    record FollowUpSent(String text) implements AgentEvent {
    }

    /**
     * The conversation history was replaced wholesale (new session, load/resume, undo, fork), not an incremental
     * append. Frontends that mirror the transcript should re-render it from {@code session.messages()}. {@code reason}
     * is a short tag (e.g. {@code "new"}, {@code "load"}, {@code "undo"}, {@code "fork"}).
     */
    record HistoryChanged(String reason) implements AgentEvent {
    }
    record CustomMessage(Message.Custom message) implements AgentEvent {
    }
    record Error(Throwable throwable) implements AgentEvent {
    }
    /**
     * A request failed with something worth retrying, and the next attempt is {@code delayMs} away.
     *
     * <p>
     * The retry loop knew this all along and only wrote it to the log, so a down server bought 62 seconds of silence in
     * print mode and 62 seconds of a working animation in the TUI -- which reads as the model thinking, not as nothing
     * being listening. The same silence covers rate limits, 5xx and dropped streams.
     */
    record Retry(int attempt, int maxAttempts, long delayMs, String message) implements AgentEvent {
    }
}
