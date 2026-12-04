package org.pijota.tui;

import java.util.ArrayList;
import java.util.List;

/**
 * One committed line of the transcript, wrapped to the terminal only when drawn. {@code hanging} prefixes every row
 * after the first: a list item's continuation sits under its text and a quote keeps its bar, where a plain wrap left
 * both at column zero and the item or quote visibly broke apart.
 */
record StyledLine(String text, String hanging, int maxWidth) {
    /** Comfortable prose measure on wide screens; tables, code, and diffs keep full terminal width. */
    static final int PROSE_MEASURE = 104;

    public StyledLine {
        if (text == null)
            text = "";
        if (hanging == null)
            hanging = "";
    }

    StyledLine(String text, String hanging) {
        this(text, hanging, 0);
    }

    public static StyledLine of(String text) {
        return new StyledLine(text, "", 0);
    }

    static StyledLine prose(String text) {
        return new StyledLine(text, "", PROSE_MEASURE);
    }

    static StyledLine prose(String text, String hanging) {
        return new StyledLine(text, hanging, PROSE_MEASURE);
    }

    /**
     * A line whose wrapped rows continue under its own indent: an indented listing ({@code /skills}, {@code /context})
     * that wraps reads as one entry, where continuing at column zero read as the next.
     */
    public static StyledLine indented(String text) {
        int spaces = 0;
        for (int i = 0; text != null && i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u001B') { // a style code before the text: skip to its final letter
                while (i + 1 < text.length() && !Character.isLetter(text.charAt(++i)))
                    ;
                continue;
            }
            if (c != ' ')
                break;
            spaces++;
        }
        return new StyledLine(text, " ".repeat(spaces));
    }

    /** The physical rows this line takes at {@code width}, capped by {@link #maxWidth} when set. */
    List<String> rows(int width) {
        int effective = maxWidth > 0 ? Math.min(width, maxWidth) : width;
        int indent = AnsiWidth.visibleWidth(hanging);
        // Too narrow to indent and still say anything: wrap plainly rather than one word per row. And a line that fits
        // is one row: the budget below is a continuation's, and charged to the first row as well it broke a line that
        // fitted to the column, a word short of the edge.
        if (indent == 0 || effective - indent < 12 || AnsiWidth.visibleWidth(text) <= effective)
            return AnsiWidth.wrapPreservingAnsi(text, effective);
        var rows = new ArrayList<>(AnsiWidth.wrapPreservingAnsi(text, effective - indent));
        for (int i = 1; i < rows.size(); i++)
            rows.set(i, hanging + rows.get(i));
        return rows;
    }
}
