package org.pijota.tui;

import java.util.List;

record PromptSnapshot(List<String> lines, int cursorRow, int cursorCol, List<CompletionItem> completions,
                                int selectedCompletion, String cwd, int contextPct, String status, String statusRight,
                                String warning, List<String> pendingMessages, List<String> extensionLines,
                                PromptState promptState, String suggestion, String streamTail, String borderSlot) {
    /**
     * What posture the input box is in. Two readers derive from it, {@code caretGlyph} and {@code promptPrefixSlot}, so
     * a state added here has to be given to both: one is a switch the compiler checks, the other an if-chain it does
     * not. {@code AWAITING_ANSWER} deliberately covers every kind of dialog -- confirm, prompt, question -- since the
     * caret says the same "answer me" for all three and which keys to press is the affordance's job. Splitting it per
     * kind is what produced a caret and a colour that disagreed.
     */
    enum PromptState {
        IDLE, BUSY, ERROR, CONTINUATION, AWAITING_ANSWER
    }

    public PromptSnapshot(List<String> lines, int cursorRow, int cursorCol, List<CompletionItem> completions,
                                    int selectedCompletion) {
        this(lines, cursorRow, cursorCol, completions, selectedCompletion, null, 0, null, null, null, List.of(),
                                        List.of(), PromptState.IDLE, null, null, null);
    }

    public PromptSnapshot(List<String> lines, int cursorRow, int cursorCol, List<CompletionItem> completions) {
        this(lines, cursorRow, cursorCol, completions, -1, null, 0, null, null, null, List.of(), List.of(),
                                        PromptState.IDLE, null, null, null);
    }

    public PromptSnapshot withCwd(String cwd) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withContextPct(int contextPct) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withStatus(String status) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    /** Right-aligned cluster of the status row (provider/model · thinking). */
    public PromptSnapshot withStatusRight(String statusRight) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withWarning(String warning) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withPendingMessages(List<String> pendingMessages) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withExtensionLines(List<String> extensionLines) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withPromptState(PromptState promptState) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    public PromptSnapshot withSuggestion(String suggestion) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    /** The model's in-progress line, previewed live below the scrollback and above the prompt separator. */
    public PromptSnapshot withStreamTail(String streamTail) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    /** Optional accent slot tinting the top and bottom prompt rules (e.g. active thinking level). */
    public PromptSnapshot withBorderSlot(String borderSlot) {
        return copy(cwd, contextPct, status, statusRight, warning, pendingMessages, extensionLines, promptState,
                                        suggestion, streamTail, borderSlot);
    }

    private PromptSnapshot copy(String cwd, int contextPct, String status, String statusRight, String warning,
                                    List<String> pendingMessages, List<String> extensionLines, PromptState promptState,
                                    String suggestion, String streamTail, String borderSlot) {
        return new PromptSnapshot(lines, cursorRow, cursorCol, completions, selectedCompletion, cwd, contextPct, status,
                                        statusRight, warning, pendingMessages, extensionLines, promptState, suggestion,
                                        streamTail, borderSlot);
    }
}
