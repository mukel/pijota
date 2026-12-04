package org.pijota.tui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StyledLineTest {

    @Test
    void storesText() {
        var line = StyledLine.of("hello");
        assertEquals("hello", line.text());
    }

    @Test
    void nullTextCoercedToEmpty() {
        var line = StyledLine.of(null);
        assertEquals("", line.text());
    }

    @Test
    void equalityByText() {
        assertEquals(StyledLine.of("a"), StyledLine.of("a"));
        assertNotEquals(StyledLine.of("a"), StyledLine.of("b"));
    }

    /**
     * An indented listing that wraps continues under its own indent, styled or not, and an unindented line does not.
     */
    @Test
    void anIndentedLineWrapsUnderItsOwnIndent() {
        String long_ = "  /skills-name  a description long enough that it has to wrap at forty columns";
        for (String line : List.of(long_, "\u001B[2m" + long_ + "\u001B[0m")) {
            var rows = StyledLine.indented(line).rows(40);
            assertTrue(rows.size() > 1, String.valueOf(rows));
            for (String row : rows.subList(1, rows.size()))
                assertTrue(org.pijota.testkit.AnsiStripper.strip(row).startsWith("  "), "continuation: [" + row + "]");
        }
        assertEquals("", StyledLine.indented("no indent here").hanging());
    }

    @Test
    void anIndentedLineThatFitsIsOneRow() {
        String line = "  tmux  Use tmux to run and supervise them"; // 42 columns
        assertEquals(List.of(line), StyledLine.indented(line).rows(42));
    }

    @Test
    void proseCapsMeasureOnWideTerminalsWhileCodeStaysFullWidth() {
        String longText = "word ".repeat(35).strip();
        var proseRows = StyledLine.prose(longText).rows(180);
        assertTrue(proseRows.size() > 1, "prose wraps at PROSE_MEASURE on ultrawide terminal");
        for (String row : proseRows)
            assertTrue(AnsiWidth.visibleWidth(row) <= StyledLine.PROSE_MEASURE);

        assertEquals(1, StyledLine.of(longText).rows(180).size(), "non-prose keeps full terminal width");
    }
}
