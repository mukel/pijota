package org.pijota.tui;

import org.pijota.testkit.AnsiStripper;
import org.pijota.theme.AnsiTheme;

import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class PromptLayoutTest {

    /** A region of fixed height used to make the budget arithmetic explicit. */
    private record FixedRegion(int rows) implements PromptRegion.Custom {
        @Override
        public Body compose(int width, AnsiTheme theme, PromptSnapshot ctx) {
            return Body.of(Collections.nCopies(rows, ""));
        }
    }

    private static PromptSnapshot snapshot() {
        return new PromptSnapshot(List.of(""), 0, 0, List.of());
    }

    @Test
    void measuredHeightExcludingSumsEveryOtherRegionPlusSeparator() {
        var viewer = new LogViewerRegion(new LogViewer());
        var layout = new PromptLayout(List.of(new PromptRegion.Editor(), new FixedRegion(4), viewer));

        // Editor is 2 rows (empty input line + bottom rule) + FixedRegion 4 + the separator and the gap above it = 8.
        // Viewer excluded.
        assertEquals(2 + 2 + 4, layout.measuredHeightExcluding(LogViewerRegion.class, 80, AnsiTheme.dark(),
                                        snapshot()));
    }

    /**
     * A rule stops one column short of the terminal, and that single column is load-bearing.
     *
     * <p>
     * A row that fills the last column is flagged "wrapped" by the terminal, and a wrapped row is re-flowed when the
     * window narrows: the rule comes back as a full row plus a stub, everything below it shifts, and the frame's
     * re-anchor lands on the wrong line. Dragging a window edge by one column used to leave two rules stacked above the
     * prompt and blank rows threaded through output already on screen -- scrollback damage the frame cannot repair,
     * because it sits behind the anchor. Reproducible without pijota: print 100 ─ in a 100-column tmux pane and resize
     * to 99; it returns as 99 + 1. Print 99 and it survives.
     */
    @Test
    void promptRulesStopOneColumnShortSoAResizeCannotSplitThem() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        String rendered = render(layout, 20, snapshot());

        var lines = rendered.lines().filter(line -> line.indexOf('─') >= 0).toList();
        assertEquals(2, lines.size(), rendered);
        assertTrue(lines.stream().allMatch(line -> AnsiWidth.visibleWidth(line) == 19), rendered);
    }

    @Test
    void promptRulesNeverReachTheLastColumnEvenWhenAbsurdlyNarrow() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        String rendered = render(layout, 4, snapshot());

        // A rule wider than the terminal would auto-wrap onto an extra physical row the frame never composed, the
        // classic source of a one-row drift on every redraw. The floor is one column, never zero.
        var lines = rendered.lines().filter(line -> line.indexOf('─') >= 0).toList();
        assertEquals(2, lines.size(), rendered);
        assertTrue(lines.stream().allMatch(line -> AnsiWidth.visibleWidth(line) == 3), rendered);
    }

    /** The invariant the two tests above protect, stated once over the whole composed frame. */
    @Test
    void noComposedRowEverFillsTheLastColumn() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        for (int width : new int[] {4, 20, 80, 100, 213}) {
            String rendered = render(layout, width, snapshot());
            for (String line : rendered.lines().toList())
                assertTrue(AnsiWidth.visibleWidth(line) < width,
                                                "row fills the last column at width " + width + ": " + line);
        }
    }

    @Test
    void excludedRegionDoesNotCountEvenWhenActive() {
        var lv = new LogViewer();
        lv.show("t", List.of("a", "b", "c"));
        lv.setViewport(20);
        var viewer = new LogViewerRegion(lv);
        var layout = new PromptLayout(List.of(new FixedRegion(2), viewer));

        // Only the FixedRegion (2) + separator and gap (2) are counted; the active viewer is skipped entirely.
        assertEquals(4, layout.measuredHeightExcluding(LogViewerRegion.class, 80, AnsiTheme.dark(), snapshot()));
    }

    private static final Pattern CURSOR_UP = Pattern.compile("\\u001B\\[(\\d+)A");

    private static final int TALL = 100; // a terminal tall enough that the tail budget never truncates

    private static String render(PromptLayout layout, int width, PromptSnapshot snap) {
        return render(layout, width, TALL, snap);
    }

    private static String render(PromptLayout layout, int width, int height, PromptSnapshot snap) {
        var sw = new StringWriter();
        layout.renderAfterErase(new PrintWriter(sw), width, height, AnsiTheme.dark(), snap);
        return AnsiStripper.strip(sw.toString());
    }

    /** Rows {@link PromptLayout#eraseCurrent} walks up, i.e. how far above the parked cursor the frame top sits. */
    private static int eraseUpRows(PromptLayout layout) {
        return eraseUpRows(layout, 80);
    }

    private static int eraseUpRows(PromptLayout layout, int widthNow) {
        var sw = new StringWriter();
        layout.eraseCurrent(new PrintWriter(sw), widthNow, TALL);
        var m = CURSOR_UP.matcher(sw.toString());
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /**
     * A resize re-wraps the rows already drawn: at 100 columns the rule is 99 wide, so narrowing to 60 splits it in two
     * and to 40 in three, and widening leaves it one row. The walk back to the frame top counts that, or it lands
     * inside the old frame and leaves a stray rule per resize (and dragging a window edge is a resize per column).
     */
    @Test
    void theWalkBackCountsTheRowsAResizeReWrappedTheFrameInto() {
        var reflowing = new PromptLayout(List.of(new PromptRegion.Editor()), true, PromptLayout.Reflow.REWRAPS);
        render(reflowing, 100, snapshot());

        int asDrawn = eraseUpRows(reflowing, 100); // the blank row and the rule above the caret
        assertEquals(2, asDrawn);
        assertEquals(1 + 2, eraseUpRows(reflowing, 60));
        assertEquals(1 + 3, eraseUpRows(reflowing, 40));
        assertEquals(asDrawn, eraseUpRows(reflowing, 160));

        // A terminal that keeps its rows (xterm) truncates instead: the same walk would climb into the conversation.
        var keeping = new PromptLayout(List.of(new PromptRegion.Editor()), true, PromptLayout.Reflow.KEEPS);
        render(keeping, 100, snapshot());
        assertEquals(asDrawn, eraseUpRows(keeping, 40));
    }

    /**
     * The first frame at a new width overwrites rows the terminal re-wrapped, which carry a soft-wrap flag that only an
     * erase from column 0 clears; left set, the next resize joins the new rule and prompt into one line. Later frames
     * keep write-then-trim.
     */
    @Test
    void theFirstFrameAtANewWidthErasesEachRowBeforeWritingIt() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()), true, PromptLayout.Reflow.REWRAPS);
        render(layout, 100, snapshot());

        var resized = new StringWriter();
        layout.renderAfterErase(new PrintWriter(resized), 60, TALL, AnsiTheme.dark(), snapshot());
        var again = new StringWriter();
        layout.renderAfterErase(new PrintWriter(again), 60, TALL, AnsiTheme.dark(), snapshot());

        // Every row of the resized frame starts with the erase; in the next one the rule is written over in place.
        assertTrue(Pattern.compile("\r\n").splitAsStream(resized.toString()).allMatch(r -> r.startsWith("\r\033[K")),
                                        resized.toString());
        assertTrue(Pattern.compile("\r\n").splitAsStream(again.toString())
                                        .anyMatch(r -> r.contains("─") && !r.startsWith("\r\033[K")), again.toString());
    }

    /**
     * A frame the window resized under on its way out reached the terminal cut off at the new width, not re-wrapped:
     * the walk counts its rows at most that wide, or it climbs past the frame into the conversation.
     */
    @Test
    void aFrameResizedUnderInFlightIsCountedAsCutOff() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()), true, PromptLayout.Reflow.REWRAPS);
        render(layout, 100, snapshot());

        layout.clipTo(60);

        assertEquals(2, eraseUpRows(layout, 60), "the 99-wide rule arrived as one 60-wide row");
    }

    @Test
    void onlyTerminalsKnownToKeepTheirRowsAreTakenAsNotReflowing() {
        assertEquals(PromptLayout.Reflow.REWRAPS, PromptLayout.Reflow
                                        .of(Map.of("TERM", "xterm-256color", "KONSOLE_VERSION", "1")));
        assertEquals(PromptLayout.Reflow.REWRAPS, PromptLayout.Reflow.of(Map.of()));
        for (var env : List.of(Map.of("TERM", "xterm", "XTERM_VERSION", "XTerm(400)"),
                                        Map.of("TERM", "rxvt-unicode-256color"), Map.of("TERM", "st-256color"),
                                        Map.of("TERM", "linux"), Map.of("TERM", "screen", "STY", "1234.pts-0")))
            assertEquals(PromptLayout.Reflow.KEEPS, PromptLayout.Reflow.of(env), env.toString());
        // tmux owns its panes' rows whatever it runs in, even an xterm.
        assertEquals(PromptLayout.Reflow.TMUX, PromptLayout.Reflow
                                        .of(Map.of("TMUX", "/tmp/tmux-1000/default,1,0", "XTERM_VERSION", "x")));
    }

    /**
     * Under tmux a resize erases the frame from the caret down and scrolls the rows above into history instead of
     * walking back: no count reaches rows tmux has pushed into its history. Only the first frame at a new width.
     */
    @Test
    void underTmuxAResizedFrameStartsOverAtTheTopInsteadOfWalkingBack() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()), true, PromptLayout.Reflow.TMUX);
        render(layout, 100, snapshot());

        var sw = new StringWriter();
        layout.eraseCurrent(new PrintWriter(sw), 60, 5);
        assertEquals("\r\033[J" + "\r\n".repeat(5) + "\033[H", sw.toString());
        assertEquals(2, eraseUpRows(layout, 100), "same width: walked back as drawn");
    }

    @Test
    void streamTailRendersAboveSeparatorAndGrowsEraseHeight() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        String plain = render(layout, 80, snapshot());
        int erasePlain = eraseUpRows(layout);
        assertFalse(plain.contains("streaming tail"), plain);

        String tailed = render(layout, 80, snapshot().withStreamTail("streaming tail"));
        int eraseTailed = eraseUpRows(layout);
        assertTrue(tailed.contains("streaming tail"), tailed);
        assertEquals(erasePlain + 1, eraseTailed, "the live tail adds exactly one controlled row");
    }

    @Test
    void nullTailHasNoRowButReservedEmptyTailKeepsOne() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        render(layout, 80, snapshot()); // null tail = idle, no live row
        int noTail = eraseUpRows(layout);
        render(layout, 80, snapshot().withStreamTail("")); // reserved (non-null) row during streaming, even when empty
        int reserved = eraseUpRows(layout);
        assertEquals(noTail + 1, reserved, "a reserved tail adds exactly one row, even when empty");
    }

    @Test
    void longStreamTailWrapsToManyRowsWhenScreenAllows() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        render(layout, 40, TALL, snapshot());
        int plainRows = eraseUpRows(layout);
        render(layout, 40, TALL, snapshot().withStreamTail("x".repeat(500)));
        int longRows = eraseUpRows(layout);
        // 500 cols at width 40 wraps to 13 rows; the tall screen has room, so the whole in-progress block is shown.
        assertEquals(plainRows + 13, longRows, "a long in-progress line streams in full when the screen has room");
    }

    @Test
    void longStreamTailCappedToAvailableScreenRowsKeepingNewest() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));

        // height 10: gap and separator (2) + editor (2: input + bottom rule) + one spare row leaves a 5-row budget for
        // the tail.
        render(layout, 40, 10, snapshot());
        int plainRows = eraseUpRows(layout);
        render(layout, 40, 10, snapshot().withStreamTail("x".repeat(500)));
        int longRows = eraseUpRows(layout);
        // 13 wrapped rows can't fit; capped to the newest 5 so it never pushes the prompt off the bottom.
        assertEquals(plainRows + 5, longRows, "a tail taller than the screen is capped to the newest rows");
    }

    @Test
    void eraseNeverBlanksTheRegionUpFront() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));
        render(layout, 80, snapshot());

        var sw = new StringWriter();
        layout.eraseCurrent(new PrintWriter(sw), 80, TALL);
        // No \033[J before the redraw: the region is overwritten line-by-line, never blanked first (no strobe).
        assertFalse(sw.toString().contains("\033[J"), sw.toString());
    }

    @Test
    void renderTrimsTrailingRowsAtTheEnd() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor()));
        var sw = new StringWriter();
        layout.renderAfterErase(new PrintWriter(sw), 80, TALL, AnsiTheme.dark(), snapshot());
        assertTrue(sw.toString().contains("\033[J"), "redraw trims leftover rows of a shrunk frame at the end");
    }

    @Test
    void eraseWalksUpExactlyFromTheParkedCaretRowNeverTheWholeFrame() {
        var layout = new PromptLayout(List.of(new PromptRegion.Editor(), new PromptRegion.StatusBar()));
        var snap = snapshot().withCwd("/workspace").withStatus("tokens and model");

        render(layout, 80, snap);

        // Frame rows: the gap, top rule, editor input, editor bottom rule, cwd, status, and the cursor parks on the
        // editor input (row 2). Erase must walk up exactly that far: walking the whole frame height instead would climb
        // past
        // the frame top into committed scrollback and overwrite it on EVERY redraw (the eaten-lines regression).
        assertEquals(2, eraseUpRows(layout));
    }

    @Test
    void frameTallerThanTheScreenIsClampedKeepingThePromptRows() {
        var layout = new PromptLayout(List.of(new FixedRegion(30), new PromptRegion.Editor()));

        var sw = new StringWriter();
        layout.renderAfterErase(new PrintWriter(sw), 80, 10, AnsiTheme.dark(), snapshot());
        String rendered = AnsiStripper.strip(sw.toString());
        int erase = eraseUpRows(layout);

        // 30 filler rows + separator + editor can't fit a 10-row screen: the frame keeps its BOTTOM 10 rows (the
        // prompt), because rows above the screen top are unreachable by relative cursor moves; an unclamped frame
        // loses its anchor and drifts on every redraw. Rows are separated by \r\n, so 10 rows = 9 separators.
        assertTrue(sw.toString().split("\r\n", -1).length <= 10, rendered);
        assertTrue(erase <= 9, "parked cursor must stay within the on-screen frame, was " + erase + " rows up");
        assertTrue(rendered.contains("─"), "the prompt (bottom of the frame) survives the clamp");
    }

    @Test
    void customRegionRowsWithLineBreaksAreSanitizedNotEmittedRaw() {
        PromptRegion.Custom hostile = (width, theme, ctx) -> PromptRegion.Body.of(List.of("bad\r\nrow"));
        var layout = new PromptLayout(List.of(hostile), false, PromptLayout.Reflow.KEEPS);

        var sw = new StringWriter();
        layout.renderAfterErase(new PrintWriter(sw), 80, TALL, AnsiTheme.dark(), snapshot());

        // One composed row must occupy exactly one physical row: a raw \n would create an extra row the frame's
        // bookkeeping never saw. The layout's emission choke point flattens it.
        assertEquals(0, eraseUpRows(layout), "a single-row frame parks its cursor on its only row");
        assertFalse(AnsiStripper.strip(sw.toString()).contains("bad\r\nrow"), sw.toString());
    }

    @Test
    void bottomAnchoredFramePinsStatusBarToBottomRowOnStartupAndShrinksGapAsTranscriptGrows() {
        int width = 60, height = 16;
        var layout = new PromptLayout(List.of(new PromptRegion.Editor(), new PromptRegion.StatusBar()), true,
                                        PromptLayout.Reflow.REWRAPS, true);
        var renderer = new TerminalFrameRenderer(layout);
        var vt = new VtEmulator(width, height);
        var snap = snapshot().withCwd("/repo").withStatus("1K/1M");

        vt.feed(renderer.renderFrame(width, height, snap, List.of(StyledLine.of("banner")), true, true,
                                        AnsiTheme.dark()));
        var screen = vt.screenLines();
        assertEquals("banner", screen.get(0), "banner starts at top: " + screen);
        assertEquals("/repo", screen.get(height - 2), "cwd sits above bottom status row: " + screen);
        assertEquals("1K/1M", screen.get(height - 1),
                                        "status bar sits flush on bottom row (row " + (height - 1) + "): " + screen);

        // Appending transcript lines writes them right under the banner and shrinks the gap without leaving blanks.
        vt.feed(renderer.renderFrame(width, height, snap, List.of(StyledLine.of("line 1"), StyledLine.of("line 2"),
                                        StyledLine.of("line 3"), StyledLine.of("line 4")), true, true,
                                        AnsiTheme.dark()));
        screen = vt.screenLines();
        assertEquals("banner", screen.get(0));
        assertEquals("line 1", screen.get(1), "transcript grows contiguously under banner: " + screen);
        assertEquals("line 4", screen.get(4));
        assertEquals("/repo", screen.get(height - 2));
        assertEquals("1K/1M", screen.get(height - 1), "status bar stays pinned on bottom row: " + screen);
    }

    @Test
    void bottomAnchoredFrameLeavesZeroBlankRowsBelowStatusBarWhenOverlayCloses() {
        int width = 60, height = 16;
        var layout = new PromptLayout(List.of(new PromptRegion.Editor(), new PromptRegion.Completions(),
                                        new PromptRegion.StatusBar()), true, PromptLayout.Reflow.REWRAPS, true);
        var renderer = new TerminalFrameRenderer(layout);
        var vt = new VtEmulator(width, height);

        // Fill screen past height so viewportFloor is 0.
        var initial = java.util.stream.IntStream.range(0, 20).mapToObj(i -> StyledLine.of("msg " + i)).toList();
        var baseSnap = snapshot().withCwd("/repo").withStatus("1K/1M");
        vt.feed(renderer.renderFrame(width, height, baseSnap, initial, true, true, AnsiTheme.dark()));

        // Open completions (grows frame taller), then close them (frame shrinks back).
        var openSnap = baseSnap.withCwd("/repo").withStatus("1K/1M");
        var items = List.of(new CompletionItem("/help", "help"), new CompletionItem("/model", "model"),
                                        new CompletionItem("/quit", "quit"));
        var openCompletions = new PromptSnapshot(List.of("/"), 0, 1, items, 0).withCwd("/repo").withStatus("1K/1M");
        vt.feed(renderer.renderFrame(width, height, openCompletions, List.of(), true, true, AnsiTheme.dark()));
        vt.feed(renderer.renderFrame(width, height, openSnap, List.of(), true, true, AnsiTheme.dark()));

        var screen = vt.screenLines();
        assertEquals("/repo", screen.get(height - 2));
        assertEquals("1K/1M", screen.get(height - 1),
                                        "closing overlay leaves zero empty rows below status bar: " + screen);

        // Next committed lines consume the floor slack cleanly without a blank gap in scrollback.
        vt.feed(renderer.renderFrame(width, height, openSnap, List.of(StyledLine.of("after 1"),
                                        StyledLine.of("after 2"), StyledLine.of("after 3"), StyledLine.of("after 4"),
                                        StyledLine.of("after 5")), true, true, AnsiTheme.dark()));
        screen = vt.screenLines();
        assertEquals("/repo", screen.get(height - 2));
        assertEquals("1K/1M", screen.get(height - 1), screen.toString());
        assertFalse(screen.contains("") && screen.indexOf("after 1") > 0
                                        && screen.get(screen.indexOf("after 1") - 1).isEmpty(),
                                        "no blank canyon before after 1: " + screen);
    }
}
