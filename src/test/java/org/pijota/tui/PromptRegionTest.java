package org.pijota.tui;

import org.pijota.testkit.AnsiStripper;
import org.pijota.theme.AnsiTheme;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PromptRegionTest {
    private static final AnsiTheme THEME = AnsiTheme.dark();

    @Test
    void editorRendersSuggestionWhenCursorAtEnd() {
        var region = new PromptRegion.Editor();
        var snapshot = new PromptSnapshot(List.of("/se"), 0, 3, List.of()).withSuggestion("/sessions");

        String rendered = String.join("\n", region.compose(80, THEME, snapshot).rows());

        assertTrue(rendered.contains("/se"));
        assertTrue(rendered.contains("/sessions"));
    }

    @Test
    void editorDoesNotRenderSuggestionWhenCursorNotAtEnd() {
        var region = new PromptRegion.Editor();
        var snapshot = new PromptSnapshot(List.of("/se"), 0, 2, List.of()).withSuggestion("/sessions");

        String rendered = String.join("\n", region.compose(80, THEME, snapshot).rows());

        assertTrue(rendered.contains("/se"));
        assertFalse(rendered.contains("/sessions"));
    }

    @Test
    void completionRowsNeverExceedWidthSoFrameHeightStaysAccurate() {
        // A row wider than the terminal auto-wraps to 2 physical rows the frame never composed; that mismatch desyncs
        // PromptLayout and stacks stale separators. Every composed row must stay within width.
        var region = new PromptRegion.Completions();
        int width = 40;
        var items = List.of(new CompletionItem("/a-very-long-command-name-that-overflows-the-line-by-a-lot",
                                        "and a description that is itself far longer than the terminal is wide"),
                                        new CompletionItem("/short", "brief"));
        var snapshot = new PromptSnapshot(List.of("/a"), 0, 2, items, 0);

        var rows = region.compose(width, THEME, snapshot).rows();

        for (String row : rows)
            assertTrue(AnsiWidth.visibleWidth(row) <= width, "row exceeds width " + width + " ("
                                            + AnsiWidth.visibleWidth(row) + "): " + row);
        assertEquals(1 + items.size() + 1, rows.size(), "header + one row per item + footer");
    }

    @Test
    void anUnselectedCommandIsContentAndOnlyItsDescriptionIsDim() {
        var items = List.of(new CompletionItem("/model", "Switch model"), new CompletionItem("/skills", "List skills"));
        var rows = new PromptRegion.Completions().compose(80, THEME, new PromptSnapshot(List.of("/"), 0, 1, items, 0))
                                        .rows();
        String idle = rows.stream().filter(r -> AnsiStripper.strip(r).contains("/skills")).findFirst().orElseThrow();
        assertTrue(idle.startsWith("  " + THEME.styled("text", "/skills")), idle);
    }

    @Test
    void theSlashMenuFooterReadsLikeEveryPickers() {
        var items = List.of(new CompletionItem("/model", "Switch model"), new CompletionItem("/skills", "List skills"));
        var rows = new PromptRegion.Completions().compose(100, THEME, new PromptSnapshot(List.of("/"), 0, 1, items, 0))
                                        .rows();
        assertEquals("  1/2  ↑/↓ navigate · Enter select · Esc cancel", AnsiStripper.strip(rows.getLast()));
    }

    @Test
    void editorGhostSuggestionNeverExceedsWidth() {
        // A long history suggestion, left unclipped, wraps the dim ghost onto a 2nd physical row and corrupts the
        // prompt's cursor/layout bookkeeping. Every composed row must stay within width.
        var region = new PromptRegion.Editor();
        int width = 20;
        var snapshot = new PromptSnapshot(List.of("hi"), 0, 2, List.of()).withSuggestion("x".repeat(200));

        for (String row : region.compose(width, THEME, snapshot).rows())
            assertTrue(AnsiWidth.visibleWidth(row) <= width, "prompt row exceeds width " + width + " ("
                                            + AnsiWidth.visibleWidth(row) + "): " + row);
    }

    @Test
    void editorWrapsWideGlyphsByColumnsNotChars() {
        // 20 CJK chars are 40 visible columns. A char-counted wrap would put up to 2× the terminal width on one row
        // and the terminal would auto-wrap it, an extra physical row the frame's bookkeeping never sees, shifting the
        // redraw by one on every keystroke. Column-accurate wrapping must keep every row within width.
        var region = new PromptRegion.Editor();
        int width = 24;
        String cjk = "漢".repeat(20);
        var snapshot = new PromptSnapshot(List.of(cjk), 0, cjk.length(), List.of());

        var body = region.compose(width, THEME, snapshot);

        for (String row : body.rows())
            assertTrue(AnsiWidth.visibleWidth(row) <= width, "wide-glyph row exceeds width " + width + " ("
                                            + AnsiWidth.visibleWidth(row) + "): " + row);
        assertTrue(body.rows().size() >= 3, "40 columns of text at width 24 must wrap to multiple rows");
    }

    @Test
    void editorCaretColumnCountsWideGlyphsAsTwoCells() {
        var region = new PromptRegion.Editor();
        var snapshot = new PromptSnapshot(List.of("漢漢ab"), 0, 3, List.of()); // caret after 漢漢a

        var body = region.compose(80, THEME, snapshot);

        // Caret column is measured in visible cells: prefix + 2+2+1. A char-counted caret would sit 2 cells short.
        int prefixW = AnsiWidth.visibleWidth(body.rows().get(0)) - AnsiWidth.visibleWidth("漢漢ab");
        assertEquals(prefixW + 5, body.cursorCol());
    }

    @Test
    void ghostTextClipsToFirstLineAndWidth() {
        assertEquals("llo world", PromptRegion.ghostText("llo world", 20)); // fits → unchanged
        String clipped = PromptRegion.ghostText("llo world", 3);
        assertTrue(clipped.startsWith("ll"), clipped);
        assertTrue(clipped.endsWith("…"), "a clipped ghost says so, even when the room is tiny: " + clipped);
        assertTrue(AnsiWidth.visibleWidth(clipped) <= 3);
        assertEquals("abc", PromptRegion.ghostText("abc\ndef", 10)); // first line only, fits → unchanged
        assertEquals("", PromptRegion.ghostText("anything", 0)); // no room
        assertEquals("", PromptRegion.ghostText(null, 5));
    }

    @Test
    void aGhostThatFitsIsShownWhole() {
        assertEquals("run the tests", PromptRegion.ghostText("run the tests", 20));
        assertEquals("run the tests", PromptRegion.ghostText("run the tests", 13), "exactly fitting is not clipped");
    }

    /**
     * Without a cue, a clipped suggestion reads as a finished one. Tab still accepts the full text -- the clip is
     * display only -- so the ellipsis is what tells the user the rest exists.
     */
    @Test
    void aClippedGhostSaysThereIsMore() {
        String ghost = PromptRegion.ghostText("explain what divide does in one short sentence", 20);
        assertEquals(20, AnsiWidth.visibleWidth(ghost), "never wider than the room it was given");
        assertTrue(ghost.endsWith("…"), "the cue that there is more: " + ghost);
    }

    @Test
    void aGhostWithNoRoomDegradesRatherThanOverflowing() {
        assertEquals("", PromptRegion.ghostText("anything", 0));
        assertEquals("…", PromptRegion.ghostText("anything", 1));
    }

    @Test
    void onlyTheFirstLineOfAGhostIsEverDrawn() {
        assertEquals("first", PromptRegion.ghostText("first\nsecond", 20), "a newline would break the frame");
    }

    /** Ctrl+R's list of earlier prompts is titled as what it is, not as suggestions. */
    @Test
    void historySearchIsTitledHistory() {
        var region = new PromptRegion.Completions();
        var history = List.of(new CompletionItem("fix the tests", "history"), new CompletionItem("ship it", "history"));
        var commands = List.of(new CompletionItem("/help", "Show commands"));
        assertTrue(AnsiStripper.strip(region.compose(40, THEME, new PromptSnapshot(List.of(""), 0, 0, history, 0))
                                        .rows().get(0)).startsWith("history"));
        assertTrue(AnsiStripper.strip(region.compose(40, THEME, new PromptSnapshot(List.of("/"), 0, 1, commands, 0))
                                        .rows().get(0)).startsWith("suggestions"));
    }

    @Test
    void completionSelectedRowCarriesSelectionBgBarAndHairlineHeader() {
        var region = new PromptRegion.Completions();
        var items = List.of(new CompletionItem("/help", "Show help"), new CompletionItem("/model", "Switch model"));
        var rows = region.compose(60, THEME, new PromptSnapshot(List.of("/"), 0, 1, items, 0)).rows();
        String bg = THEME.style("selectionBg");
        assertFalse(bg.isEmpty());
        assertTrue(AnsiStripper.strip(rows.get(0)).contains("─"));
        assertTrue(rows.get(1).contains(bg));
        assertEquals(59, AnsiWidth.visibleWidth(rows.get(1)));
        assertFalse(rows.get(2).contains(bg));
    }

    @Test
    void statusBarRendersTwoLinesForCwdAndStatusWithBranchTruncationAndFittedHint() {
        var region = new PromptRegion.StatusBar();
        var snapshot = new PromptSnapshot(List.of(""), 0, 0, List.of()).withCwd("/proj").withStatus("1K/1M · gpt");

        var twoLine = region.compose(60, THEME, snapshot).rows();
        assertEquals(2, twoLine.size(), "cwd on row 1, status on row 2: " + twoLine);
        assertEquals("/proj", AnsiStripper.strip(twoLine.get(0)));
        assertEquals("1K/1M · gpt", AnsiStripper.strip(twoLine.get(1)));

        var longCwd = new PromptSnapshot(List.of(""), 0, 0, List.of())
                                        .withCwd("~/Desktop/very-deep/workspace/project/subpackage (feat/speed)")
                                        .withStatus("1K/1M · gpt");
        var fitted = region.compose(32, THEME, longCwd).rows();
        assertEquals(2, fitted.size());
        assertTrue(AnsiWidth.visibleWidth(fitted.get(0)) <= 31, fitted.get(0));
        String fittedCwd = AnsiStripper.strip(fitted.get(0));
        assertTrue(fittedCwd.contains("…"), fittedCwd);
        assertTrue(fittedCwd.contains("(feat/speed)"), "branch stays intact without orphaned parens: " + fittedCwd);

        var narrow = region.compose(16, THEME, snapshot).rows();
        for (String row : narrow)
            assertTrue(AnsiWidth.visibleWidth(row) <= 16, "narrow row exceeds width 16: " + row);

        assertEquals("hr", PromptRegion.ruleSlot(snapshot));
        assertEquals("toolError", PromptRegion.ruleSlot(snapshot.withPromptState(PromptSnapshot.PromptState.ERROR)));

        var split = snapshot.withStatus("4.27K/1M (0%)").withStatusRight("deepseek/flash · medium").withWarning("warn")
                                        .withExtensionLines(List.of("🔒 untrusted"));
        var rows = region.compose(80, THEME, split).rows();
        assertEquals(4, rows.size(), rows.toString());
        assertEquals(79, AnsiWidth.visibleWidth(rows.get(1)), "row 2 fills to width - 1: " + rows.get(1));
        assertTrue(AnsiStripper.strip(rows.get(1)).startsWith("4.27K/1M (0%)"));
        assertTrue(AnsiStripper.strip(rows.get(1)).endsWith("deepseek/flash · medium"));
        assertEquals("warn", AnsiStripper.strip(rows.get(2)), "warning is flush-left");
        assertEquals("🔒 untrusted", AnsiStripper.strip(rows.get(3)), "extension line is flush-left");
    }
}
