package org.pijota.tui;

import java.util.ArrayList;
import java.util.List;

/**
 * One committed line of the transcript, wrapped to the terminal only when drawn. {@code hanging} prefixes every row
 * after the first: a list item's continuation sits under its text and a quote keeps its bar, where a plain wrap left
 * both at column zero and the item or quote visibly broke apart.
 */
record StyledLine(String text, String hanging) {
    public StyledLine {
        if (text == null)
            text = "";
        if (hanging == null)
            hanging = "";
    }

    public static StyledLine of(String text) {
        return new StyledLine(text, "");
    }

    /** The physical rows this line takes at {@code width}. */
    List<String> rows(int width) {
        int indent = AnsiWidth.visibleWidth(hanging);
        // Too narrow to indent and still say anything: wrap plainly rather than one word per row.
        if (indent == 0 || width - indent < 12)
            return AnsiWidth.wrapPreservingAnsi(text, width);
        var rows = new ArrayList<>(AnsiWidth.wrapPreservingAnsi(text, width - indent));
        for (int i = 1; i < rows.size(); i++)
            rows.set(i, hanging + rows.get(i));
        return rows;
    }
}
