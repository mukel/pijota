package org.pijota.tui;

import org.pijota.agent.SessionDescriptor;
import org.pijota.theme.AnsiTheme;
import org.pijota.util.Util;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The lines pijota opens with: the wordmark, the model it is about to use, and the last few sessions you could pick up
 * again.
 *
 * <p>
 * A pure function wearing a method before this: everything it needs arrives as an argument and the only side effect,
 * committing the lines, belongs to the caller. Out of {@link AppendOnlyTui} for that reason -- and because the column
 * arithmetic underneath is the part that has actually gone wrong (a meta built at full length while only the title was
 * cut to fit), which is worth being able to test at a width without a terminal.
 */
final class StartupBanner {

    /** Columns a session title keeps whatever else wants room; below this a title says nothing at all. */
    private static final int MIN_TITLE = 8;

    private static final String[][] STARTUP_HINTS = {{"Esc", "interrupt"}, {"Ctrl+C", "clear/exit"}, {"/", "commands"},
            {"!", "bash"}, {"Ctrl+P", "palette"}, {"Shift+Tab", "thinking"}};

    /**
     * The pj of pijota.org in pixels, drawn two to a cell with half blocks: the dot of the j, the x-height, the
     * descenders of both. Each {@code #} is a pixel.
     */
    private static final String[] MARK = {".........##", "...........", "#####....##", "##..##...##", "##..##...##",
            "##..##...##", "#####....##", "##.......##", "##.....###."};

    /** Between the mark and the text beside it. */
    private static final String GAP = "   ";

    /** Narrower than this, the text beside the mark would have too little room: the banner is text alone. */
    private static final int MARK_MIN_WIDTH = 60;

    private StartupBanner() {}

    /**
     * The mark in the theme's own colours, so it belongs to whichever theme is on: the letters fade from the wordmark's
     * quiet root to its accent ({@code bannerRoot} to {@code bannerName}), and the shadow, one pixel down and right, is
     * that colour sunk into the background ({@code userBg}). Empty when the theme is off or names none of the three.
     */
    static List<String> mark(AnsiTheme theme) {
        String root = theme.color("bannerRoot");
        String accent = theme.color("bannerName");
        String background = theme.color("userBg");
        if (!theme.enabled || root == null || accent == null || background == null)
            return List.of();
        var rows = new ArrayList<String>();
        for (int r = 0; r <= MARK.length; r += 2) { // one row past the pixels, and one column, for the shadow
            var row = new StringBuilder();
            for (int c = 0; c <= MARK[0].length(); c++) {
                String top = pixel(r, c, root, accent, background);
                String bottom = pixel(r + 1, c, root, accent, background);
                if (top == null && bottom == null)
                    row.append(' ');
                else if (top == null)
                    row.append(AnsiTheme.specToAnsi(bottom)).append('▄').append(theme.reset());
                else
                    row.append(AnsiTheme.specToAnsi(bottom == null ? top : top + ";bg:" + bottom)).append('▀')
                                                    .append(theme.reset());
            }
            rows.add(row.toString());
        }
        return rows;
    }

    /** A pixel's colour: a letter's place along the gradient, or the shadow of the one up and left; null for none. */
    private static String pixel(int r, int c, String root, String accent, String background) {
        if (lit(r, c))
            return AnsiTheme.blendHex(accent, root, c / (MARK[0].length() - 1.0));
        if (lit(r - 1, c - 1))
            return AnsiTheme.blendHex(pixel(r - 1, c - 1, root, accent, background), background, 0.35);
        return null;
    }

    private static boolean lit(int r, int c) {
        return r >= 0 && r < MARK.length && c >= 0 && c < MARK[r].length() && MARK[r].charAt(c) == '#';
    }

    /**
     * The wordmark, split the way the web UI splits it: {@code pi} plain, {@code jota} in the accent. The shared root
     * stays quiet and the part that is pijota's carries the colour, which reads as a name rather than as a version
     * string and tells the lineage without a sentence about it.
     */
    static String wordmark(AnsiTheme theme) {
        return theme.styled("bannerRoot", "pi") + theme.styled("bannerName", "jota");
    }

    static List<String> lines(AnsiTheme theme, String version, String provider, String model, boolean quiet, int width,
                                    Supplier<List<Path>> resumableSessions) {
        return lines(theme, version, provider, model, quiet, width, resumableSessions, List.of());
    }

    static List<String> lines(AnsiTheme theme, String version, String provider, String model, boolean quiet, int width,
                                    Supplier<List<Path>> resumableSessions, List<String> loadedContext) {
        if (quiet) {
            return List.of(wordmark(theme) + theme.styled("bannerMeta", " " + version));
        }
        var mark = width >= MARK_MIN_WIDTH ? mark(theme) : List.<String>of();
        int room = mark.isEmpty() ? width : width - AnsiWidth.visibleWidth(mark.get(0)) - GAP.length();
        var head = new ArrayList<String>();
        // Model identity lives on row 2 of the persistent footer, so the launch header stays compact: wordmark +
        // version above a single two-tone shortcut strip that scrolls away with history.
        head.add(wordmark(theme) + theme.styled("bannerMeta", " " + version));
        head.add(hintLine(theme, room));
        if (loadedContext != null && !loadedContext.isEmpty()) {
            String joined = TuiCopy.fit(String.join(TuiCopy.CHIP, loadedContext), Math.max(1, room - 1 - 9));
            head.add(theme.styled("dim", "context") + TuiCopy.GROUP + theme.styled("commandMeta", joined));
        }
        var lines = new ArrayList<String>();
        if (mark.isEmpty())
            lines.addAll(head);
        // Beside the mark, starting on its second row: level with the letters rather than the dot of the j above them.
        for (int i = 0; i < mark.size(); i++) {
            String text = i >= 1 && i - 1 < head.size() ? head.get(i - 1) : "";
            lines.add(text.isEmpty() ? mark.get(i) : mark.get(i) + GAP + text);
        }

        // recent sessions
        try {
            var items = SessionItem.fromPaths(resumableSessions.get(), 3);
            if (!items.isEmpty()) {
                lines.add("");
                lines.add(theme.styled("toolLabel", "recent sessions"));
                // The row is GROUP + title + GROUP + meta, so the two separators cost 4 columns and the title is
                // promised MIN_TITLE of what remains. The meta is built to that budget rather than measured after
                // the fact: it used to be built at full length and only the title was cut to fit, so once the meta
                // alone was wider than the terminal the floor below guaranteed the overflow it was meant to prevent.
                var metas = items.stream().map(it -> bannerSessionMeta(it, width - 4 - MIN_TITLE)).toList();
                // Metadata in one column so ages and counts can be compared straight down the list; trailing each
                // title, it landed somewhere different on every row. The column sits just past the longest title
                // rather than against the right margin, which would leave a canyon of blank the eye has to cross.
                int metaWidth = metas.stream().mapToInt(AnsiWidth::visibleWidth).max().orElse(0);
                int titleRoom = Math.max(MIN_TITLE, width - metaWidth - 4); // 2 leading + one GROUP gap
                // Columns, not characters: a CJK title cut to N characters is 2N columns wide, and the row wrapped.
                var titles = items.stream().map(it -> AnsiWidth.ellipsize(it.description(), titleRoom)).toList();
                int titleColumn = titles.stream().mapToInt(AnsiWidth::visibleWidth).max().orElse(0);
                // Titles carry crisp primary contrast while metadata drops to dim so the eye scans names first.
                for (int i = 0; i < titles.size(); i++)
                    lines.add(theme.styled("text", TuiCopy.GROUP + AppendOnlyTui.padRight(titles.get(i), titleColumn))
                                                    + TuiCopy.GROUP + theme.styled("dim", metas.get(i)));
            }
        } catch (Exception ignored) {}
        return lines;
    }

    /** Two-tone shortcut strip fitted cleanly inside {@code width - 1} columns by dropping trailing items. */
    static String hintLine(AnsiTheme theme, int width) {
        int maxCols = Math.max(1, width - 1);
        var plain = new StringBuilder();
        var styled = new StringBuilder();
        String sep = TuiCopy.CHIP;
        String styledSep = theme.styled("dim", sep);
        for (var pair : STARTUP_HINTS) {
            String itemPlain = Keys.label(pair[0]) + " " + pair[1];
            int added = (plain.isEmpty() ? 0 : AnsiWidth.visibleWidth(sep)) + AnsiWidth.visibleWidth(itemPlain);
            if (!plain.isEmpty() && AnsiWidth.visibleWidth(plain.toString()) + added > maxCols)
                break;
            if (!plain.isEmpty()) {
                plain.append(sep);
                styled.append(styledSep);
            }
            plain.append(itemPlain);
            styled.append(theme.styled("dim", Keys.label(pair[0]))).append(' ')
                                            .append(theme.styled("commandMeta", pair[1]));
        }
        if (AnsiWidth.visibleWidth(plain.toString()) > maxCols)
            return theme.styled("dim", AnsiWidth.truncateVisual(plain.toString(), maxCols));
        return styled.toString();
    }

    /**
     * The banner's one-glance metadata for a session. Built from the item's own fields rather than by cutting up the
     * selector's detail string, which also carried an absolute timestamp and the session id: at three rows the question
     * is "which one was I just in", and a relative age answers it without a second time format competing.
     */
    static String bannerSessionMeta(SessionItem item, int budget) {
        var parts = new ArrayList<String>();
        String age = SessionDescriptor.relativeAge(item.mtime());
        if (age != null && !age.isBlank())
            parts.add(age);
        if (item.messageCount() > 0) {
            parts.add(Util.plural(item.messageCount(), "msg"));
            if (item.estTokens() > 0)
                parts.add("~" + SessionDescriptor.formatTokens(item.estTokens()));
        }
        // Built most-telling-first, so a narrow terminal gives up the tail: at three rows the question is "which
        // session was I just in", which the age answers and the token estimate does not. Saying less on one row
        // beats saying everything across two, which is what wrapping actually costs.
        while (!parts.isEmpty() && AnsiWidth.visibleWidth(String.join(" · ", parts)) > budget)
            parts.remove(parts.size() - 1);
        return String.join(" · ", parts);
    }
}
