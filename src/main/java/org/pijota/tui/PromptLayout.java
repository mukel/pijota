package org.pijota.tui;

import org.pijota.theme.AnsiTheme;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Composes and emits the prompt frame (stream tail, divider, regions) as a flat list of physical rows.
 *
 * <p>
 * The frame's height is <em>defined</em> as the number of composed rows. There is no separate measurement that could
 * disagree with what was drawn. Every row is clamped to the terminal width before emission and the renderer disables
 * terminal auto-wrap around the frame, so the terminal can never materialise more rows than were composed. Together
 * with the {@link Stamp} below this makes redraw drift structurally impossible: at worst a single frame is misdrawn
 * (e.g. the terminal reflowed the previous frame on resize), and the very next frame re-anchors from fresh truth.
 */
public final class PromptLayout {

    private final List<PromptRegion> regions;
    private final boolean topDivider;
    private final Reflow reflow;
    private final boolean anchorBottom;

    /**
     * Where the previous frame left the terminal: the visible width of every row drawn above the one the cursor was
     * parked on. The way back to the frame top is computed from these at the width the terminal has <em>now</em>, so
     * erase distance and park position are one value written by one method and cannot diverge (the eaten-scrollback
     * regression fixed here was exactly these two numbers being maintained independently).
     */
    private record Stamp(int[] widthsAbove, int width) {
        static final Stamp NONE = new Stamp(new int[0], 0);
    }

    private Stamp stamp = Stamp.NONE;
    private int committedRows;
    private int floorHeight;

    /** Forget the old frame after an external screen reset (resize recovery or shutdown). */
    void reset() {
        stamp = Stamp.NONE;
        floorHeight = 0;
    }

    void recordCommittedRows(int count) {
        if (count <= 0)
            return;
        committedRows = Math.min(1_000_000, committedRows + count);
        floorHeight = Math.max(0, floorHeight - count);
    }

    public PromptLayout(List<PromptRegion> regions) {
        this(regions, true, Reflow.KEEPS, false);
    }

    public PromptLayout(List<PromptRegion> regions, boolean topDivider, Reflow reflow) {
        this(regions, topDivider, reflow, false);
    }

    public PromptLayout(List<PromptRegion> regions, boolean topDivider, Reflow reflow, boolean anchorBottom) {
        this.regions = List.copyOf(regions);
        this.topDivider = topDivider;
        this.reflow = reflow;
        this.anchorBottom = anchorBottom;
    }

    /** What the terminal does with the rows already on screen when its window is resized. */
    enum Reflow {
        /** Leaves them as drawn, cut off at the new width: xterm, urxvt, st, the Linux console, GNU screen. */
        KEEPS,
        /**
         * Re-wraps each to the new width and keeps the cursor on the cell it was on: Konsole, VTE, kitty, iTerm2,
         * Windows Terminal, Alacritty, WezTerm... nearly every terminal, and the one assumed when nothing says
         * otherwise.
         */
        REWRAPS,
        /**
         * Re-wraps them too, but keeps the bottom row of its grid fixed: rows below the cursor that grow push the
         * cursor up, nothing pushes it back, and over a drag the frame creeps to the top, where the next resize pushes
         * its top rows into history, beyond the reach of any cursor move. No walk back can be counted there, so the
         * resize starts over at the top of the screen instead.
         */
        TMUX;

        /**
         * Nothing reports it, so this names the terminals known to differ. Inside tmux the outer terminal never sees
         * pijota's rows. Taking a terminal that keeps its rows for one that re-wraps them would walk into the
         * conversation and overwrite it; the other way round leaves a stray rule, so only a terminal known to keep its
         * rows is taken at its word.
         */
        static Reflow of(Map<String, String> env) {
            if (env.get("TMUX") != null)
                return TMUX;
            String term = env.getOrDefault("TERM", "");
            boolean keeps = env.get("XTERM_VERSION") != null || env.get("STY") != null || term.equals("linux")
                                            || term.startsWith("rxvt") || term.equals("st") || term.startsWith("st-");
            return keeps ? KEEPS : REWRAPS;
        }
    }

    /**
     * Total rows every region of a type <em>other</em> than {@code excluded} would occupy for {@code snapshot}, plus
     * the one-row top separator. Used to budget a resizable region (the log viewer) so the whole frame fits on screen.
     */
    public int measuredHeightExcluding(Class<? extends PromptRegion> excluded, int width, AnsiTheme theme,
                                    PromptSnapshot snapshot) {
        int height = topDivider ? 2 : 0; // top separator (optional), and the blank row above it
        for (var region : regions) {
            if (excluded.isInstance(region))
                continue;
            height += region.compose(width, theme, snapshot).rows().size();
        }
        return height;
    }

    private boolean widthChanged(int width) {
        return stamp != Stamp.NONE && stamp.width() != width;
    }

    /**
     * How each row of a frame at this width begins. The first frame after a resize overwrites rows the terminal
     * re-wrapped, which it flags "soft-wrapped"; writing over one keeps the flag (tmux clears it only when the row is
     * erased from column 0), so the new rule joined the prompt below it as one line, the next resize re-wrapped the
     * pair as one, and the walk back miscounted into the conversation. That frame erases each row first. Every other
     * frame overwrites rows it drew itself, and keeps the write-then-trim that never strobes.
     */
    String rowStart(int width) {
        return widthChanged(width) ? "\r\033[K" : "\r";
    }

    /**
     * The terminal changed width while the last frame was on its way to it, so the rows may have reached it at the new
     * width, where (auto-wrap being off) they were cut off rather than re-wrapped: count each as at most that wide. If
     * they arrived first and were re-wrapped after all, the next walk falls short and leaves a stray row of the old
     * frame, the failure that takes nothing from the conversation.
     */
    void clipTo(int width) {
        stamp = new Stamp(Arrays.stream(stamp.widthsAbove()).map(w -> Math.min(w, width)).toArray(), stamp.width());
    }

    /**
     * Moves to the top of the previously rendered frame WITHOUT clearing it. The frame is then redrawn line by line,
     * each line overwritten then trimmed to its right (write-then-trim), and {@link #renderAfterErase} clears any
     * trailing rows at the very end. The screen is therefore never blanked before the redraw, so nothing strobes, even
     * on terminals that ignore synchronized output. (Callers that append committed lines wrap them to physical rows
     * first, so no terminal auto-wrap can leave stale content that a per-line clear would miss.)
     *
     * <p>
     * The cursor is parked on the caret row, not the frame's last row, so the way back is the rows above it, no more:
     * over-moving would climb into committed scrollback and overwrite it.
     *
     * <p>
     * After a resize those rows are no longer the ones drawn. A terminal that re-wraps ({@link Reflow#REWRAPS}) turns
     * each into ceil(width drawn / width now) rows -- narrowing splits the full-width rule in two -- and keeps the
     * cursor on the caret, so the walk is counted at the current width. (Counted as drawn, it landed inside the old
     * frame and left its top behind: one stray rule per resize. The resize then used to push the whole screen into
     * scrollback to start clean, and a drag filled scrollback with a stale frame and a screenful of blank rows per
     * step.) A walk taller than what is left on screen stops at the top row, which is right: what scrolled off can't be
     * reached anyway. On a terminal that keeps its rows the count stays as drawn
     * ({@code FrameIntegrityTest.widthChangeReanchorsWithoutTouchingScrollback}).
     *
     * <p>
     * Under tmux ({@link Reflow#TMUX}) a resized frame is not walked back at all. The rows from the caret down are the
     * frame's own, so they are erased; the rows above the cursor, conversation and whatever is left of the old frame,
     * scroll into history (newlines from the caret reach the bottom and scroll exactly that many), and the frame starts
     * again at the top. Nothing is overwritten, and what history gains is the old frame's top, once per resize.
     */
    public void eraseCurrent(PrintWriter out, int width, int height) {
        if (reflow == Reflow.TMUX && widthChanged(width)) {
            out.print("\r\033[J" + "\r\n".repeat(height) + "\033[H");
            committedRows = 0;
            floorHeight = 0;
            return;
        }
        int up = 0;
        for (int drawn : stamp.widthsAbove())
            up += reflow == Reflow.REWRAPS ? Math.max(1, Math.ceilDiv(drawn, width)) : 1;
        if (up > 0)
            out.print("\033[" + up + "A");
        out.print("\r");
    }

    public void renderAfterErase(PrintWriter out, int width, int terminalHeight, AnsiTheme theme,
                                    PromptSnapshot snapshot) {
        var frame = composeFrame(width, terminalHeight, theme, snapshot);
        emit(out, width, frame);
    }

    private record Frame(List<String> rows, int cursorRow, int cursorCol) {
    }

    private Frame composeFrame(int width, int terminalHeight, AnsiTheme theme, PromptSnapshot snapshot) {
        if (widthChanged(width))
            floorHeight = 0;
        // Regions compose first: their total decides how many rows are left for the live stream tail.
        var bodies = new ArrayList<PromptRegion.Body>(regions.size());
        int regionsTotal = 0;
        for (var region : regions) {
            var body = region.compose(width, theme, snapshot);
            bodies.add(body);
            regionsTotal += body.rows().size();
        }

        var tailRows = new ArrayList<String>();
        // The in-progress line is previewed live above the separator, wrapped to physical rows by the SAME routine that
        // wraps committed lines (wrapPreservingAnsi) and at the same width, so styling, which never changes a glyph's
        // visible width, can't move a wrap point: committing the line changes only colors, never layout (no reflow).
        // The preview is capped to the rows left on screen after the separator + prompt regions, keeping the NEWEST
        // rows, so a long in-progress block streams in full yet can never push the prompt off the bottom. A non-null
        // tail (even "") reserves the row(s) for the streaming turn so the prompt doesn't jitter as lines commit; null
        // means idle (no preview). The tail arrives PRE-STYLED with the base slot only (content normal, thinking
        // dimmed); inline markdown styling and syntax highlighting are deferred to commit.
        String tail = snapshot.streamTail();
        if (tail != null) {
            int tailBudget = Math.max(1, terminalHeight - regionsTotal - 3); // less gap, separator, one spare row
            var wrapped = AnsiWidth.wrapPreservingAnsi(tail, width);
            tailRows.addAll(wrapped.subList(Math.max(0, wrapped.size() - tailBudget), wrapped.size()));
        }

        var bottomRows = new ArrayList<String>();
        int bottomCursorRow = -1;
        int cursorCol = -1;

        // Top rule of the prompt frame (the Editor draws the matching bottom rule): a clean frame without a box; the
        // in-box caret carries state, so the rule stays plain. Tinted by state (red on error). Optional (top_divider).
        if (topDivider) {
            bottomRows.add(""); // the answer above ends before the frame begins, not against its rule
            bottomRows.add(theme.styled(PromptRegion.ruleSlot(snapshot), PromptRegion.rule(width)));
        }

        for (var body : bodies) {
            if (body.cursorRow() >= 0) {
                bottomCursorRow = bottomRows.size() + body.cursorRow();
                cursorCol = body.cursorCol();
            }
            bottomRows.addAll(body.rows());
        }
        if (tailRows.isEmpty() && bottomRows.isEmpty())
            bottomRows.add("");

        int naturalHeight = tailRows.size() + bottomRows.size();
        int pad = 0;
        if (anchorBottom) {
            // Keep slack above the divider instead of leaving dead erased rows below the status bar: on startup
            // (committedRows < terminalHeight) and whenever an overlay/tail/hint shrinks the frame.
            int viewportFloor = Math.max(0, terminalHeight - committedRows);
            int targetHeight = Math.min(terminalHeight, Math.max(naturalHeight, Math.max(floorHeight, viewportFloor)));
            pad = Math.max(0, targetHeight - naturalHeight);
        }

        var rows = new ArrayList<String>(naturalHeight + pad);
        rows.addAll(tailRows);
        for (int i = 0; i < pad; i++)
            rows.add("");
        rows.addAll(bottomRows);
        int cursorRow = bottomCursorRow >= 0 ? tailRows.size() + pad + bottomCursorRow : -1;

        if (anchorBottom)
            floorHeight = Math.min(terminalHeight, rows.size());

        // Clamp the frame to the screen, keeping the BOTTOM rows (the prompt): relative cursor moves can't reach rows
        // that scrolled off the top, so a taller-than-screen frame would lose its anchor and drift on every redraw.
        if (rows.size() > terminalHeight) {
            int drop = rows.size() - terminalHeight;
            rows.subList(0, drop).clear();
            cursorRow -= drop; // may go negative (caret row dropped); the park below falls back to the last row
        }
        return new Frame(rows, cursorRow, cursorCol);
    }

    private void emit(PrintWriter out, int width, Frame frame) {
        var rows = frame.rows();
        var widths = new int[rows.size()];
        String lead = rowStart(width);
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0)
                out.print("\r\n");
            out.print(lead);
            // Single choke point for row hygiene: no row may carry line breaks or exceed the terminal width; an
            // overlong row would auto-wrap into a physical row the frame never composed (auto-wrap is also disabled
            // around the frame as a second line of defence, where a width miscount degrades to a clipped glyph).
            String row = rows.get(i);
            if (row.indexOf('\n') >= 0 || row.indexOf('\r') >= 0)
                row = row.replace('\n', ' ').replace('\r', ' ');
            int vw = AnsiWidth.visibleWidth(row);
            if (vw > width) {
                row = AnsiWidth.truncateVisual(row, width);
                vw = width;
            }
            out.print(row);
            widths[i] = vw;
            // Write-then-trim: clear leftover only after the row's content is drawn. Skipped for exactly-full rows:
            // there is nothing to their right, and on xterm-family terminals the cursor then sits deferred-wrap ON the
            // last column, where EL would erase the glyph just written.
            if (vw < width)
                out.print("\033[K");
        }

        // The cursor sits at the bottom of the freshly drawn frame; clear any rows a taller previous frame left below
        // it. This trims only stale rows beneath the new content (never anything just drawn), replacing the up-front
        // whole-region blank that would otherwise strobe.
        out.print("\033[J");

        int last = rows.size() - 1;
        int park = frame.cursorRow() >= 0 && frame.cursorRow() <= last ? frame.cursorRow() : last;
        if (last - park > 0)
            out.print("\033[" + (last - park) + "A");
        out.print('\r');
        if (park == frame.cursorRow() && frame.cursorCol() > 0)
            out.print("\033[" + frame.cursorCol() + "C");
        out.flush();

        stamp = new Stamp(Arrays.copyOf(widths, park), width);
    }

}
