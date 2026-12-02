package org.pijota.tui;

import org.pijota.config.PathDisplay;
import org.pijota.messages.Message;
import org.pijota.theme.AnsiTheme;
import org.pijota.tools.Tool;
import org.pijota.tools.ToolGlyphs;
import org.pijota.tools.ToolLabels;
import org.pijota.util.Util;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Builds the styled scrollback lines for a completed tool call in the machine-block grammar: a one-line header (marker,
 * accent name, muted target, dim metadata), an optional body behind a dim {@code │} rail, and a dim {@code └} footer
 * only when a body was shown. Failures keep their metadata in the header, red on the failing token only, with the error
 * excerpt railed like any other body. Pure given the message, the optional extension-provided
 * {@link Tool.ToolResultView}, and theming inputs, so the formatting is unit-testable, separate from the TUI's stateful
 * diff/preview handling which stays in the event loop.
 */
final class ToolResultLines {

    /** Raw error-content lines shown before the {@code ⋯ N more lines} cue (tool-rendered views are never cut). */
    private static final int ERROR_EXCERPT_LINES = 5;

    private ToolResultLines() {}

    /**
     * The name a tool goes by in the transcript. Bash shows a shell {@code $}: its command <em>is</em> the content, so
     * the word "bash" in front of it is noise. Shared with the live tail and the interrupted line, which each said it
     * their own way -- one call could appear as {@code $ sleep 60} while running and {@code bash sleep 60} once it was
     * interrupted.
     */
    static String label(String toolName) {
        return "bash".equals(toolName) ? "$" : toolName;
    }

    /**
     * What a tool line opens with before its name: the tool's glyph, or nothing when the glyph and the name are already
     * the same character. Bash's run mark and its shell prompt are both {@code $}, so printing both read as
     * {@code $ $ sleep 40}.
     */
    static String glyphPrefix(String glyph, String toolName) {
        return glyph.equals(label(toolName)) ? "" : glyph + " ";
    }

    /** The result's own details, shaped like the request arguments so {@link ToolLabels} can read either. */
    private static Supplier<String> detailsAsArgs(Message.ToolResult msg) {
        return () -> {
            try {
                return Util.MAPPER.writeValueAsString(msg.details() == null ? Map.of() : msg.details());
            } catch (Exception e) {
                return "";
            }
        };
    }

    static List<String> compose(Message.ToolResult msg, Tool.ToolResultView rendered, Supplier<String> args,
                                    AnsiTheme theme, String rawCwd, PathDisplay pathDisplay, long elapsedMs,
                                    String glyph, int width) {
        // Name (accent) · target detail (muted), identical in every layout; only the marker before it varies. Bash is
        // the exception: its name is noise (the command IS the content), so it shows a shell "$" prompt instead of the
        // word "bash", and its command renders in the readable text tone, not the muted target tone, so emphasis
        // lands where you actually read.
        boolean shell = msg.toolName().equals("bash");
        var nameDetail = new StringBuilder(theme.styled("toolLabel", label(msg.toolName())));
        // Escaped here rather than inside ToolLabels: the detail is built from the call's own arguments, which is a
        // path or a command the model chose, and a header is drawn without a body's guard. The web and Telegram
        // frontends call the same helper and need their own escaping, not this one.
        String detail = TerminalText.printableLines(ToolLabels.detail(msg.toolName(), args, rawCwd, pathDisplay,
                                        ToolLabels.FULL_COMMAND));
        if (detail.isBlank())
            // An interrupt clears the in-flight call before its result lands, taking the request arguments with it,
            // and the line then said only "✖ $ · exit 143" -- a failure with no way to tell which command failed.
            // The result carries its own details (bash records the command it ran), which name it just as well.
            detail = TerminalText.printableLines(ToolLabels.detail(msg.toolName(), detailsAsArgs(msg), rawCwd,
                                            pathDisplay, ToolLabels.FULL_COMMAND));
        if (!detail.isBlank())
            nameDetail.append(' ').append(theme.styled(shell ? "text" : "statusText", detail));

        String summary = rendered != null ? rendered.summary() : msg.isError() ? "" : toolResultSummary(msg);
        Integer exit = null;
        Map<String, Object> details = msg.details() == null ? Map.of() : msg.details();
        if (details.get("exitCode") instanceof Number ec)
            exit = ec.intValue();
        String elapsedStr = elapsedMs >= 1000 ? Util.formatDuration(elapsedMs) : null; // sub-second tools are instant
        String dot = theme.styled("commandMeta", " · ");

        var lines = new ArrayList<String>();
        if (msg.isError()) {
            // Failure: one-line header, red on the ✖ and the exit code only, then the excerpt railed like any other
            // body, so errors keep the block grammar instead of dumping multi-line content into the header.
            var meta = new ArrayList<String>();
            if (exit != null)
                meta.add(theme.styled("toolError", "exit " + exit));
            if (elapsedStr != null)
                meta.add(theme.styled("commandMeta", elapsedStr));
            lines.add(""); // framed blocks get one blank line of air (the coordinator collapses doubles)
            addHeader(lines, theme.styled("toolError", ToolGlyphs.FAILED) + " ",
                                            nameDetail + (meta.isEmpty() ? "" : dot + String.join(dot, meta)), theme,
                                            width);
            int beforeBody = lines.size();
            var body = errorBody(msg, rendered);
            lines.addAll(railedBody(body, theme, width));
            if (lines.size() > beforeBody) {
                // The ✖ opened the block in place of ┌, so it still needs closing -- carrying how much came back,
                // the same as a successful card. A bare └ read as a truncated render next to its neighbour's
                // "└ 1 line · exit 0", and "how much output" is no less useful when the command failed.
                lines.add(theme.styled("commandMeta", "└") + errorFooter(rendered, body, theme));
            }
        } else if (rendered != null && !rendered.body().isEmpty()) {
            // Tool with output: the tool's own glyph opens the block, the railed body follows, a dim └ closes it
            // carrying the metadata. Not a ┌: the rail on the next row and the └ below already say a block starts
            // here, and spending the opener on that suppressed the one thing it could have said. A read with output
            // lost its ○ exactly where there was more to look at, and the same call read "$ ls -la" on the live tail
            // and "┌ $ ls -la" one repaint later when it committed.
            String open = glyphPrefix(glyph, msg.toolName());
            lines.addAll(framed(open.isEmpty() ? "" : theme.styled("toolLabel", open), nameDetail.toString(),
                                            rendered.body(), metaChips(summary, exit, elapsedStr, theme), theme,
                                            width));
        } else {
            // Quiet tool: the header line is the whole block, metadata uniformly dim, stacked tight with siblings.
            var meta = metaChips(summary, exit, elapsedStr, theme);
            String open = glyphPrefix(glyph, msg.toolName());
            addQuietHeader(lines, open.isEmpty() ? "" : theme.styled("toolLabel", open),
                                            nameDetail + (meta.isEmpty() ? "" : dot + String.join(dot, meta)), theme,
                                            width);
        }
        return lines;
    }

    /**
     * The trailing metadata chips (summary, exit code, elapsed) shared verbatim by the quiet header and the framed
     * footer. A zero exit stays dim; a non-zero one is the single cue that survives red into the closing line.
     */
    private static List<String> metaChips(String summary, Integer exit, String elapsedStr, AnsiTheme theme) {
        return metaChips(summary, exit == null ? null : "exit " + exit, exit != null && exit != 0, elapsedStr, theme);
    }

    /**
     * The chips, given the status already worded. A shell command says "interrupted" where a tool says "exit 143", and
     * routing both through here keeps the one rule that matters in one place: red lands on the status only when it
     * failed, and a sub-second run is not timed at all.
     */
    private static List<String> metaChips(String summary, String status, boolean failed, String elapsedStr,
                                    AnsiTheme theme) {
        var meta = new ArrayList<String>();
        if (summary != null && !summary.isBlank())
            meta.add(theme.styled("commandMeta", summary));
        if (status != null)
            meta.add(theme.styled(failed ? "toolError" : "commandMeta", status));
        if (elapsedStr != null)
            meta.add(theme.styled("commandMeta", elapsedStr));
        return meta;
    }

    /**
     * A framed block: one line of air, the header wrapped so a long one cannot escape to column zero, the railed body,
     * then the {@code └} footer, wrapped for the same reason. The whole grammar in one place -- the user's {@code !}
     * commands went through a hand-rolled copy of it and had already drifted three ways, wrapping neither the header
     * nor the footer and counting rail rows where the tool path counts lines.
     */
    private static List<String> framed(String openPrefix, String header, List<String> body, List<String> footChips,
                                    AnsiTheme theme, int width) {
        var lines = new ArrayList<String>();
        lines.add(""); // framed blocks get one blank line of air (the coordinator collapses doubles)
        addHeader(lines, openPrefix, header, theme, width);
        lines.addAll(railedBody(body, theme, width));
        String foot = String.join(theme.styled("commandMeta", " · "), footChips);
        lines.addAll(AnsiWidth.wrapPrefixed(foot, width,
                                        theme.styled("commandMeta", "└") + (footChips.isEmpty() ? "" : " "),
                                        row -> "  " + row));
        return lines;
    }

    /**
     * A user's own {@code !}/{@code !!} shell command, in the same grammar and through the same helpers as a tool
     * result: no output is a single line carrying its own metadata, a clean exit puts the count and status in the
     * footer, a failure keeps the status up in the header where it is read and closes bare.
     *
     * @param marker
     *            {@code !} when the command joins the conversation, {@code !!} when it does not.
     */
    static List<String> shellBlock(String marker, String command, String stdout, int exitCode, long elapsedMs,
                                    AnsiTheme theme, int width) {
        boolean killed = exitCode == 143 || exitCode == 137;
        boolean failed = exitCode != 0;
        String status = killed ? "interrupted" : "exit " + exitCode;
        String elapsedStr = elapsedMs >= 1000 ? Util.formatDuration(elapsedMs) : null;
        // The marker is the block's opener, exactly as a tool's glyph is: it is what the header wraps around, so the
        // continuation rows line up under the rail instead of two columns past it.
        String open = theme.styled("toolLabel", marker + " ");
        String dot = theme.styled("commandMeta", " · ");
        String statusChip = dot + theme.styled(failed ? "toolError" : "commandMeta", status);
        // Logical lines, counted before any wrapping: the footer says how much output there was, not how many rows it
        // took to draw on this particular terminal.
        var body = stdout == null ? List.<String>of() : trimBlankEdges(stdout.stripTrailing().lines().toList());
        // The command is drawn in the header, which has no body's guard, and it is whatever the model asked to run.
        String shown = TerminalText.printable(command);

        if (body.isEmpty()) {
            var lines = new ArrayList<String>();
            lines.add("");
            addHeader(lines, open, theme.styled("text", shown) + statusChip, theme, width);
            return lines;
        }
        // A failure keeps its status up in the header, where it is read before the error text rather than below it.
        return framed(open, theme.styled("text", shown) + (failed ? statusChip : ""), body, failed
                                        ? metaChips(null, null, false, elapsedStr, theme)
                                        : metaChips(Util.count(body.size(), "line", "lines"), status, false, elapsedStr,
                                                                        theme),
                                        theme, width);
    }

    /**
     * Rails a block body. Each logical line is wrapped to the railed width FIRST, so a line longer than the terminal
     * gets the {@code │} on every physical row. Otherwise the terminal wraps it itself and the continuation rows dangle
     * bare at column zero, visually breaking the block open. Blank edges are dropped: a rail with nothing on it reads
     * as the block having lost its content.
     */
    private static List<String> railedBody(List<String> rawBody, AnsiTheme theme, int width) {
        // Blank edges become bare rail rows -- a │ with nothing on it, which reads as the block having lost its
        // content. Trimmed here rather than at each source, since it is the rail that makes them wrong.
        var body = trimBlankEdges(rawBody);
        boolean diff = looksLikeUnifiedDiff(body);
        var out = new ArrayList<String>();
        for (String line : body)
            // Escaped before wrapping, so the width the wrap measures is the width the terminal will draw. This is
            // the funnel every tool body arrives through -- command output, fetched pages, file names, patch text,
            // error text -- and none of it is pijota's own, so none of it may command the terminal. Colour survives:
            // see TerminalText.
            for (String row : AnsiWidth.wrapPreservingAnsi(TerminalText.printableKeepingColour(line),
                                            Math.max(1, width - 2)))
                out.add(renderToolBodyLine(row, theme, diff));
        return out;
    }

    /**
     * Whether a body is a unified diff, decided once for the whole block rather than line by line. Per-line was the
     * obvious rule and the wrong one: {@code -} and {@code +} start plenty of ordinary output, so every
     * {@code -rw-r--r--} row of an {@code ls -l} came out in error red and every {@code +} row in success green. A diff
     * always announces itself with a hunk header, and nothing else does. The {@code ---}/{@code +++} file headers are
     * not enough on their own: those shapes do turn up in ordinary output, {@code @@ -a,b +c,d @@} does not.
     */
    private static boolean looksLikeUnifiedDiff(List<String> body) {
        return body.stream().anyMatch(line -> line.startsWith("@@ "));
    }

    /**
     * A header, wrapped to the block's width rather than left to the terminal, with its continuation rows marked as
     * still being the header. A long shell command used to overflow to column zero, so its continuation sat outside the
     * frame and broke the box open exactly where the command is hardest to read.
     *
     * <p>
     * Continuations take {@link #AUTHORED_RAIL}, not the body's, for the reason given there. Dashed rather than solid
     * also reads as one block with the output beneath it rather than as a second, competing one.
     */
    private static void addHeader(List<String> lines, String prefix, String text, AnsiTheme theme, int width) {
        lines.addAll(wrapHeader(text, width, prefix, theme.styled("commandMeta", AUTHORED_RAIL), row -> row));
    }

    /**
     * A header's rows, every one within the width: budgeted for the wider of the opener and the continuation prefix.
     * Bash opens with none (its $ is the label), so its rows were sized for the full width and every continuation then
     * ran past the edge by its prefix.
     */
    private static List<String> wrapHeader(String text, int width, String opener, String continuation,
                                    UnaryOperator<String> style) {
        int overhang = Math.max(0, AnsiWidth.visibleWidth(continuation) - AnsiWidth.visibleWidth(opener));
        return AnsiWidth.wrapPrefixed(text, width - overhang, opener, row -> continuation + style.apply(row));
    }

    /**
     * Continues a line pijota or the user authored: a wrapped command, a wrapped prompt.
     *
     * <p>
     * The body rail is {@code │}, and the two must differ. Output is free to colour itself and to contain box drawing
     * of its own -- a {@code tmux capture-pane} result arrives carrying both -- so a shared glyph leaves nothing
     * structural to tell "still the thing I typed" from "what it printed".
     */
    static final String AUTHORED_RAIL = "┆ ";

    /**
     * A header for a tool with nothing to show: one logical line, wrapped but not railed. Railing it invented a block
     * that nothing ever closed -- a long path under {@code path_display: full} rendered as a {@code │} run with no
     * {@code └}, which reads as output that stopped arriving. Continuations indent to the text instead, the way a
     * wrapped prompt row does.
     */
    private static void addQuietHeader(List<String> lines, String prefix, String text, AnsiTheme theme, int width) {
        // Under the text: at least two columns, so bash's continuations (its $ is part of the text) sit under the
        // command rather than under the $, and a heredoc reads as the command it is.
        String indent = " ".repeat(Math.max(2, AnsiWidth.visibleWidth(prefix)));
        lines.addAll(wrapHeader(text, width, prefix, indent, row -> theme.styled("statusText", row)));
    }

    /**
     * Body lines for a failed call: a tool-rendered view is trusted as-is (the tool curated it); raw error content is
     * cut to {@value #ERROR_EXCERPT_LINES} lines with an amber {@code ⋯ N more lines} cue.
     */
    private static List<String> errorBody(Message.ToolResult msg, Tool.ToolResultView rendered) {
        if (rendered != null && !rendered.body().isEmpty())
            return rendered.body();
        String content = msg.content();
        if (content == null || content.isBlank())
            return List.of();
        var all = trimBlankEdges(content.lines().toList());
        if (all.size() <= ERROR_EXCERPT_LINES)
            return all;
        var cut = new ArrayList<>(all.subList(0, ERROR_EXCERPT_LINES));
        cut.add("⋯ " + Util.count(all.size() - ERROR_EXCERPT_LINES, "more line", "more lines"));
        return cut;
    }

    /**
     * The footer's metadata for a failed call, or blank when the body already says it: most tools return their error as
     * the summary too, so a failed read said "File not found" behind the │ and again after the └.
     */
    private static String errorFooter(Tool.ToolResultView rendered, List<String> body, AnsiTheme theme) {
        String summary = rendered == null ? null : rendered.summary();
        if (summary == null || summary.isBlank())
            return "";
        String target = summary.strip();
        if (body.stream().anyMatch(line -> line.strip().equals(target)))
            return "";
        return " " + theme.styled("commandMeta", summary);
    }

    private static List<String> trimBlankEdges(List<String> lines) {
        int from = 0, to = lines.size();
        while (from < to && lines.get(from).isBlank())
            from++;
        while (to > from && lines.get(to - 1).isBlank())
            to--;
        return lines.subList(from, to);
    }

    static String toolResultSummary(Message.ToolResult msg) {
        Map<String, Object> details = msg.details() == null ? Map.of() : msg.details();
        return switch (msg.toolName()) {
            case "grep" -> details.get("matchCount") instanceof Number n
                                            ? Util.count(n.longValue(), "match", "matches")
                                            : Util.firstLine(msg.content());
            case "glob" -> details.get("resultCount") instanceof Number n
                                            ? Util.count(n.longValue(), "result", "results")
                                            : Util.firstLine(msg.content());
            case "read" -> details.get("totalLines") instanceof Number n
                                            ? Util.count(n.longValue(), "line", "lines")
                                            : Util.firstLine(msg.content());
            case "task" -> details.get("resultCount") != null
                                            ? details.get("mode") + ": " + details.get("succeeded") + "/"
                                                                            + details.get("resultCount") + " ok"
                                            : Util.firstLine(msg.content());
            case "ls" -> details.get("count") instanceof Number n
                                            ? Util.count(n.longValue(), "entry", "entries")
                                            : Util.firstLine(msg.content());
            default -> summaryLine(msg.content());
        };
    }

    /**
     * First line of the content, except pretty-printed JSON (common from MCP tools) whose first line is a lone brace:
     * collapse it so the summary shows actual content instead of "{".
     */
    private static String summaryLine(String content) {
        String first = Util.firstLine(content);
        if (!"{".equals(first) && !"[".equals(first))
            return first;
        return Util.ellipsize(content.replaceAll("\\s+", " "), 80);
    }

    /** A body line that is not part of a diff; see {@link #renderToolBodyLine(String, AnsiTheme, boolean)}. */
    static String renderToolBodyLine(String line, AnsiTheme theme) {
        return renderToolBodyLine(line, theme, false);
    }

    static String renderToolBodyLine(String line, AnsiTheme theme, boolean diff) {
        String rail = theme.styled("commandMeta", "│ ");
        // Checklist items (e.g. from the todo tool), coloured by state marker, keyed on content not tool name. They
        // carry their own rail already.
        String todoSlot = null;
        if (line.startsWith("│ [✓]"))
            todoSlot = "diffAdd";
        else if (line.startsWith("│ [~]"))
            todoSlot = "statusWarn";
        else if (line.startsWith("│ [−]"))
            todoSlot = "toolError";
        if (todoSlot != null)
            return theme.styled("commandMeta", "│ ") + theme.styled(todoSlot, line.substring(2));
        if (line.startsWith("╰→"))
            return theme.styled("statusText", "╰→") + theme.styled("commandMeta", line.substring(2));
        if (line.equals("┴") || line.equals("┬"))
            return theme.styled("statusText", line);
        if (line.startsWith("⋯")) // truncation cue, colored so the "N lines omitted" break stands out from the output
            return rail + theme.styled("statusWarn", line);
        // Unified-diff body (apply_patch): color the change markers so a patch reads like a diff, not like prose. Only
        // inside a body the block already recognised as a diff -- see looksLikeUnifiedDiff.
        if (diff) {
            if (line.startsWith("@@") || line.startsWith("+++") || line.startsWith("---"))
                return rail + theme.styled("diffHunk", line);
            if (line.startsWith("+"))
                return rail + theme.styled("diffAdd", line);
            if (line.startsWith("-"))
                return rail + theme.styled("diffDelete", line);
        }
        return rail + theme.styled("statusText", line);
    }
}
