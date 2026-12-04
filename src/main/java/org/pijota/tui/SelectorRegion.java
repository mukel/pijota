package org.pijota.tui;

import org.pijota.theme.AnsiTheme;

import java.util.ArrayList;

public final class SelectorRegion<T extends SelectorItem> implements PromptRegion.Custom {
    private final Selector<T> selector;

    public SelectorRegion(Selector<T> selector) {
        this.selector = selector;
    }

    @Override
    public Body compose(int width, AnsiTheme theme, PromptSnapshot ctx) {
        if (!selector.active())
            return Body.EMPTY;

        int sel = selector.selectionIndex();
        int total = selector.total();
        int start = selector.visibleStart();
        int end = start + selector.visibleCount();

        int maxTitle = Math.min(maxVisibleTitle(), titleBudget(width));
        int detailStart = 2 + maxTitle + 4;
        int detailWidth = Math.max(8, width - detailStart);

        var rows = new ArrayList<String>();
        rows.add(PromptRegion.sectionHeader(theme, width, selector.title(), total > 0 ? String.valueOf(total) : ""));
        String hint = TuiCopy.selectorHint(selector.extraHint());

        if (total == 0) {
            rows.add(theme.styled("statusText", selector.itemCount() == 0 ? "  nothing to show" : "  no matches"));
            rows.add(TuiCopy.footer(theme, width, "", hint));
            return Body.of(rows);
        }

        if (start > 0)
            rows.add(theme.styled("dim", "  ↑ " + start + " more above"));

        for (int i = start; i < end; i++) {
            var item = selector.visibleItem(i - start);
            // Truncated before the match positions are computed, so the highlight lands on the characters actually
            // drawn rather than on the ones a full-length title would have had.
            String title = AnsiWidth.truncateMiddle(item.titleText(), maxTitle);
            int[] match = SlashCommandRegistry.matchPositions(selector.query(), title);
            // The "this is the active one" marker gets its own fixed column, so a marked row's detail still starts
            // where every other row's does. Each selector used to bake its own marker into its text (three different
            // glyphs across models, themes and the tree), and the model one pushed that row's provider out of line.
            String marker = item.selected() ? theme.styled("prompt", "● ") : "  ";
            String tail = " ".repeat(Math.max(0, maxTitle - AnsiWidth.visibleWidth(title) + 2)) + marker
                                            + TuiCopy.fit(item.detailText(), detailWidth);
            if (i == sel) {
                String row = theme.styled("prompt", "› ") + highlight(theme, title, "heading", match)
                                                + theme.styled("statusText", tail);
                rows.add(PromptRegion.highlightRow(row, theme, width));
            } else {
                // The name is content and takes the normal weight; only what follows it is dim. All of a row in the
                // dim used to make every list one grey block, with nothing to read down.
                rows.add("  " + highlight(theme, title, "text", match) + theme.styled("statusText", tail));
            }
        }

        if (end < total)
            rows.add(theme.styled("dim", "  ↓ " + (total - end) + " more below"));

        rows.add(TuiCopy.footer(theme, width, (sel + 1) + "/" + total, hint));
        return Body.of(rows);
    }

    /**
     * The most columns the title column may claim, whatever the longest title wants.
     *
     * <p>
     * The column used to be sized purely by the widest visible title, so one long id set the layout for every row. At
     * 60 columns {@code accounts/fireworks/models/deepseek-v4-pro} took 41 of them and every model in the list read
     * {@code [deepseek]  …} -- a picker showing nothing to pick by. Past this budget the titles give way instead,
     * truncated in the middle, which keeps both the provider prefix and the model name that distinguishes them.
     */
    private static int titleBudget(int width) {
        return Math.max(12, width * 55 / 100);
    }

    private int maxVisibleTitle() {
        int start = selector.visibleStart();
        int end = start + selector.visibleCount();
        int max = 0;
        for (int i = start; i < end; i++)
            max = Math.max(max, AnsiWidth.visibleWidth(selector.visibleItem(i - start).titleText()));
        return max;
    }

    /**
     * {@code text} in {@code baseSlot}, with the matched characters at {@code match} bolded (kept in the base colour).
     */
    static String highlight(AnsiTheme theme, String text, String baseSlot, int[] match) {
        if (match.length == 0)
            return theme.styled(baseSlot, text);
        var hit = new boolean[text.length()];
        for (int p : match)
            if (p >= 0 && p < hit.length)
                hit[p] = true;
        var sb = new StringBuilder();
        int i = 0;
        while (i < text.length()) { // coalesce consecutive same-class runs so each emits one style + reset
            boolean h = hit[i];
            int j = i;
            while (j < text.length() && hit[j] == h)
                j++;
            String run = text.substring(i, j);
            // Matched chars keep the row's own style and get the marker PREFIXED (styled() ends with a full reset, so
            // the marker clears with the run). The marker is an attribute, not a colour, so it reads the same on a
            // muted row and on the selected one; the previous "pure bold" dropped the selected row's accent colour,
            // which made matches read DULLER than the text around them.
            String styled = theme.styled(baseSlot, run);
            sb.append(h ? theme.style("selectorMatch") + styled : styled);
            i = j;
        }
        return sb.toString();
    }
}
