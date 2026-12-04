package org.pijota.tui;

import org.pijota.testkit.AnsiStripper;
import org.pijota.theme.AnsiTheme;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The banner's column arithmetic, at a width, without a terminal. This is the part that has actually gone wrong: the
 * meta was built at full length while only the title was cut to fit, so once the meta alone was wider than the terminal
 * the title floor guaranteed the overflow it existed to prevent.
 */
class StartupBannerTest {

    @Test
    void bannerSessionMetaReadsAtAGlanceWithoutTwoCompetingTimeFormats() {
        var item = new SessionItem(Path.of("/tmp/s.jsonl"), "id", "a session", System.currentTimeMillis(), false, 12,
                                        277);
        String meta = StartupBanner.bannerSessionMeta(item, 80);
        assertTrue(meta.contains("12 msgs"), meta);
        assertTrue(meta.contains("~277"), meta);
        // The selector's detail line also carries an absolute timestamp and the session id; at three banner rows a
        // second time format only competes with the relative age, and the id is not what you recognize a session by.
        assertFalse(meta.matches(".*\\b\\d{2}:\\d{2}\\b.*"), "no clock time: " + meta);
        assertFalse(meta.contains("id"), meta);
    }

    @Test
    void bannerSessionMetaGivesUpItsTailRatherThanOverflowANarrowRow() {
        var item = new SessionItem(Path.of("/tmp/s.jsonl"), "id", "scan the codebase",
                                        System.currentTimeMillis() - 3_600_000, false, 921, 349_000);
        // 30 columns is the width the banner actually broke at: two GROUP separators cost 4 and the title keeps 8.
        int budget = 30 - 4 - 8;
        String meta = StartupBanner.bannerSessionMeta(item, budget);
        assertTrue(AnsiWidth.visibleWidth(meta) <= budget, "meta must fit its budget: '" + meta + "'");
        // The age survives because it is what the banner is for; the token estimate is the first thing to go.
        assertTrue(meta.contains("ago"), meta);
        assertFalse(meta.contains("~349K"), "the tail gives way before the age does: " + meta);
    }

    @Test
    void bannerSessionMetaOmitsCountsForAnEmptySession() {
        var empty = new SessionItem(Path.of("/tmp/s.jsonl"), "id", "empty", System.currentTimeMillis(), false, 0, 0);
        String meta = StartupBanner.bannerSessionMeta(empty, 80);
        assertFalse(meta.contains("msg"), "0 msgs is noise, not information: " + meta);
        assertFalse(meta.endsWith("·") || meta.startsWith("·"), "no dangling separator: " + meta);
    }

    @Test
    void bannerHasCompactShortcutStripNoModelRepeatAndCleanRecentSessions(@TempDir Path tempDir) throws Exception {
        Path session = tempDir.resolve("s1.jsonl");
        Files.writeString(session, "{\"type\":\"message\",\"role\":\"user\",\"content\":\"fix the bug\"}\n");

        var theme = AnsiTheme.dark();
        var raw = StartupBanner.lines(theme, "0.2.3", "anthropic", "claude-opus-5-5", false, 80,
                                        () -> List.of(session));
        var rendered = raw.stream().map(AnsiStripper::strip).toList();
        assertTrue(rendered.get(1).endsWith("   pijota 0.2.3"), "beside the mark, level with its letters: " + rendered);
        assertTrue(rendered.get(2).contains("interrupt") && rendered.get(2).contains("/ commands"),
                                        rendered.toString());
        assertTrue(AnsiWidth.visibleWidth(rendered.get(2)) <= 79, rendered.get(2));
        assertTrue(rendered.stream().noneMatch(l -> l.contains("claude-opus-5-5")), rendered.toString());
        assertEquals("recent sessions", rendered.get(rendered.size() - 2), "at column 0, with the prompt: " + rendered);
        String sessionRow = raw.get(raw.size() - 1);
        assertTrue(sessionRow.startsWith(theme.styled("text", "  fix the bug")),
                                        "a list under its title: " + sessionRow);
        assertTrue(sessionRow.contains(theme.style("dim")), sessionRow);
    }

    @Test
    void aSessionKeepsItsTitleAndTheTokenCountGivesWayFirst(@TempDir Path tempDir) throws Exception {
        Path session = tempDir.resolve("s1.jsonl");
        Files.writeString(session, ("{\"type\":\"message\",\"role\":\"user\",\"content\":\"%s\"}\n")
                                        .formatted("Skills picker and the UX language " + "x".repeat(2000)));
        var rows = StartupBanner.lines(AnsiTheme.dark(), "0.2.3", "openai", "gpt-5", false, 70, () -> List.of(session))
                                        .stream().map(AnsiStripper::strip).toList();
        String row = rows.getLast();
        assertTrue(row.contains("msg") && !row.contains("tok"), "age and count, then the title: " + row);
        assertTrue(AnsiWidth.visibleWidth(row) <= 69, row);
    }

    @Test
    void bannerShowsSingleQuietContextLineAndDropsOverflowOnNarrowWidth() {
        var theme = AnsiTheme.dark();
        var lines = StartupBanner.lines(theme, "0.2.3", "openai", "gpt-5", false, 80, List::of,
                                        List.of("AGENTS.md", "3 skills")).stream().map(AnsiStripper::strip).toList();
        assertEquals(5, lines.size(), "the mark's rows: " + lines);
        assertTrue(lines.get(3).endsWith("   context  AGENTS.md · 3 skills"), lines.toString());

        var narrow = StartupBanner.lines(theme, "0.2.3", "openai", "gpt-5", false, 30, List::of,
                                        List.of("workspace/AGENTS.md", "project/CLAUDE.md", "3 skills")).stream()
                                        .map(AnsiStripper::strip).toList();
        assertTrue(AnsiWidth.visibleWidth(narrow.get(2)) <= 29, narrow.get(2));
    }

    @Test
    void theMarkTakesItsColoursFromTheTheme() {
        var theme = AnsiTheme.dark();
        theme.bannerRoot = "bold;#ff0000";
        theme.bannerName = "bold;#0000ff";
        theme.userBg = "bg:#000000";

        var rows = StartupBanner.mark(theme);
        String mark = String.join("\n", rows);

        assertTrue(rows.get(1).startsWith("\033[38;2;255;0;0"), "the left edge is the wordmark's root colour");
        assertTrue(rows.get(0).contains("38;2;0;0;255"), "the right edge, the dot of the j, is its accent");
        assertTrue(mark.contains("48;2;89;0;0"), "the shadow is the letter sunk into the background");
    }

    @Test
    void aNarrowTerminalOrAColourlessThemeKeepsTheOneLineWordmark() {
        var narrow = StartupBanner.lines(AnsiTheme.dark(), "0.2.3", "p", "m", false, 59, List::of);
        assertEquals("pijota 0.2.3", AnsiStripper.strip(narrow.get(0)));

        var plain = StartupBanner.lines(AnsiTheme.plain(), "0.2.3", "p", "m", false, 100, List::of);
        assertEquals("pijota 0.2.3", plain.get(0));
    }

    @Test
    void hintBarsDrawTheKeyInTheAccentAndWhatItDoesDim() {
        var theme = AnsiTheme.dark();

        String chips = TuiCopy.keys(theme, "Enter select" + TuiCopy.CHIP + "type to search");

        assertTrue(chips.startsWith(theme.styled("prompt", "Enter") + theme.styled("dim", " select")), chips);
        assertTrue(chips.endsWith(theme.styled("dim", "type to search")), "a plain word names no key: " + chips);
    }
}
