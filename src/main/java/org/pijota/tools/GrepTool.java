package org.pijota.tools;

import org.pijota.llm.ToolSchema;
import org.pijota.util.ProcessRunner;
import org.pijota.util.Util;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** Searches file contents for a pattern, answering with the matching lines and where they are. */
public final class GrepTool implements Tool {
    /** Shared "ripgrep is missing" guidance, also surfaced by the {@code rg} extension tool. */
    public static final String RG_NOT_FOUND = "ripgrep (rg) not found on PATH. Install it: https://github.com/BurntSushi/ripgrep";
    private static final int DEFAULT_LIMIT = 100;
    private static final long DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int MAX_LINE_LENGTH = 500;
    private static final int MAX_OUTPUT_CHARS = 100_000;
    private volatile Process currentProcess;
    private final SearchBackend searchBackend;

    /** What to look for and where; {@code limit} is how many matches the backend may stop after. */
    record Query(String pattern, Path searchPath, boolean ignoreCase, boolean literal, String glob, int context,
                                    int limit, long timeoutSeconds) {
    }

    @FunctionalInterface
    interface SearchBackend {
        SearchResult search(Query query) throws IOException;
    }

    /** The lines rg reported (matches, and the context around them), in its order. */
    record SearchResult(List<Match> lines, String stderr, int exitCode, boolean timedOut) {
        /** From rg's raw {@code --json} output, one event per line. */
        SearchResult(String stdout, String stderr, int exitCode, boolean timedOut) {
            this(stdout.lines().map(GrepTool::parseMatch).filter(Objects::nonNull).toList(), stderr, exitCode,
                                            timedOut);
        }
    }

    public GrepTool() {
        this.searchBackend = this::processSearch;
    }

    GrepTool(SearchBackend searchBackend) {
        this.searchBackend = searchBackend;
    }

    @Override
    public String name() {
        return "grep";
    }

    @Override
    public String glyph() {
        return ToolGlyphs.INSPECT;
    }

    @Override
    public boolean hasResultView() {
        return true;
    }

    @Override
    public String description() {
        return "Search file contents for a pattern. Returns matching lines with file paths and line numbers. "
                                        + "Respects .gitignore. Output is truncated to 100 matches or 100KB. Long lines are truncated.";
    }

    @Override
    public Map<String, Object> schema() {
        return ToolSchema.object().str("pattern", "Search pattern (regex or literal string)", true)
                                        .str("path", "Directory or file to search (default: current directory)")
                                        .str("glob", "Filter files by glob pattern, e.g. '*.ts' or '**/*.spec.ts'")
                                        .bool("ignoreCase", "Case-insensitive search (default: false)")
                                        .bool("literal", "Treat pattern as literal string instead of regex (default: false)")
                                        .integer("context", "Number of surrounding lines to show before and after each match (default 0)")
                                        .integer("limit", "Maximum number of matches to return (default: 100)")
                                        .number("timeout", "Timeout in seconds before ripgrep is killed (default 30)")
                                        .build();
    }

    @Override
    public boolean defaultEnabled() {
        return true;
    }

    @Override
    public CompletableFuture<ToolResult> execute(String toolCallId, Args args, String sessionCwd) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String pattern = args.getString("pattern");
                if (pattern == null || pattern.isBlank())
                    return ToolResult.error("No pattern provided");

                Path base = Util.resolveDir(sessionCwd);
                Path searchPath = Util.resolveSearchPath(base, args.getString("path"));
                if (!Files.exists(searchPath))
                    return ToolResult.error("Path not found: " + searchPath);

                boolean isDirectory = Files.isDirectory(searchPath);
                String glob = Util.coalesce(args.getString("glob"), args.getString("include"));
                boolean ignoreCase = args.getBoolean("ignoreCase");
                boolean literal = args.getBoolean("literal");
                int context = Math.max(0, args.getInt("context", 0));
                int limit = Math.max(1, args.getInt("limit", DEFAULT_LIMIT));
                long timeoutSeconds = Math.max(1, args.getLong("timeout", DEFAULT_TIMEOUT_SECONDS));

                // One match past the limit, so "limit reached" means there was more.
                SearchResult result = searchBackend.search(new Query(pattern, searchPath, ignoreCase, literal, glob,
                                                context, limit + 1, timeoutSeconds));

                if (result.timedOut())
                    return ToolResult.error("ripgrep timed out after " + timeoutSeconds + " seconds");
                // Exit 2 with matches is a search that mostly worked (an unreadable file among many): show them.
                if (result.exitCode() > 1 && result.lines().isEmpty()) {
                    String err = result.stderr().strip();
                    return ToolResult.error(err.isBlank() ? "ripgrep exited with code " + result.exitCode() : err);
                }

                var lines = new ArrayList<Match>();
                int matchCount = 0;
                boolean limitReached = false;
                for (var line : result.lines()) {
                    if (line.isMatch() && matchCount == limit) {
                        limitReached = true;
                        break;
                    }
                    if (line.isMatch())
                        matchCount++;
                    lines.add(line);
                }
                // Context lines rg sent ahead of the match past the limit belong to it, not to the last one shown.
                while (limitReached && !lines.isEmpty() && !lines.getLast().isMatch()
                                                && !withinContext(lines, lines.getLast(), context))
                    lines.removeLast();
                if (matchCount == 0)
                    return ToolResult.success("No matches found");

                var output = new ArrayList<String>();
                boolean linesTruncated = false;
                Match previous = null;
                for (var line : lines) {
                    if (context > 0 && previous != null && !adjacent(previous, line))
                        output.add("--");
                    String sep = line.isMatch() ? ":" : "-";
                    output.add(formatPath(searchPath, line.path(), isDirectory) + sep + line.line() + sep + " "
                                                    + line.text());
                    linesTruncated |= line.truncated();
                    previous = line;
                }

                var sb = new StringBuilder(String.join("\n", output));
                var notices = new ArrayList<String>();
                var details = new LinkedHashMap<String, Object>();
                details.put("matchCount", matchCount);
                if (limitReached)
                    notices.add(limit + " matches limit reached. Use limit=" + (limit * 2)
                                                    + " for more, or refine pattern");
                if (linesTruncated)
                    notices.add("Some lines truncated to " + MAX_LINE_LENGTH + " chars. Use read to see full lines");
                if (sb.length() > MAX_OUTPUT_CHARS) {
                    String truncated = Util.truncateHeadTail(sb.toString(), MAX_OUTPUT_CHARS);
                    sb = new StringBuilder(truncated);
                    notices.add("Output truncated to " + (MAX_OUTPUT_CHARS / 1024) + "KB");
                    details.put("truncated", true);
                    details.put("maxChars", MAX_OUTPUT_CHARS);
                }
                if (limitReached)
                    details.put("matchLimitReached", limit);
                if (linesTruncated)
                    details.put("linesTruncated", true);
                if (!notices.isEmpty())
                    sb.append("\n\n[").append(String.join(". ", notices)).append(']');
                return ToolResult.success(sb.toString(), details);
            } catch (IOException e) {
                if (ProcessRunner.isCommandNotFound(e))
                    return ToolResult.error(RG_NOT_FOUND);
                return ToolResult.error("ripgrep error: " + e.getMessage());
            } catch (Exception e) {
                Thread.currentThread().interrupt();
                Process p = currentProcess;
                if (p != null)
                    ProcessRunner.killTree(p);
                return ToolResult.error("ripgrep interrupted");
            } finally {
                currentProcess = null;
            }
        });
    }

    @Override
    public void abort() {
        ProcessRunner.abortIfAlive(currentProcess);
    }

    /**
     * Runs rg from inside the directory searched, so a glob's directories are read from there ({@code src/*.ts} used to
     * be anchored to pijota's own working directory and match nothing). Its JSON is read as it streams, each event
     * reduced to the line it reports as soon as it arrives, and rg is stopped once the limit is reached: one match on a
     * minified multi-megabyte line used to overflow the captured output and take every later match with it.
     */
    private SearchResult processSearch(Query q) throws IOException {
        var command = new ArrayList<>(List.of("rg", "--json", "--line-number", "--color=never", "--hidden"));
        if (q.ignoreCase())
            command.add("--ignore-case");
        if (q.literal())
            command.add("--fixed-strings");
        if (q.context() > 0)
            command.addAll(List.of("--context", Integer.toString(q.context())));
        if (q.glob() != null && !q.glob().isBlank())
            command.addAll(List.of("--glob", GlobTool.anchoredPattern(q.glob())));
        // --hidden searches dotfiles, and with them the repository's own .git internals. Last: rg's last glob wins.
        command.addAll(List.of("--glob", "!.git", "--", q.pattern()));
        boolean isFile = Files.isRegularFile(q.searchPath());
        if (isFile)
            command.add(q.searchPath().getFileName().toString());
        Path dir = isFile ? q.searchPath().toAbsolutePath().getParent() : q.searchPath();

        var lines = new ArrayList<Match>();
        var matches = new int[1];
        // This call's own rg: calls run in parallel on one tool instance, so the shared field may be another's.
        var own = new AtomicReference<Process>();
        var result = ProcessRunner.command(command).workDir(dir).timeout(Duration.ofSeconds(q.timeoutSeconds()))
                                        .consumeStdoutLines(raw -> {
                                            if (matches[0] >= q.limit())
                                                return; // stopping: what is still buffered goes unread
                                            Match line = parseMatch(raw);
                                            if (line == null)
                                                return;
                                            lines.add(line);
                                            if (line.isMatch() && ++matches[0] >= q.limit())
                                                ProcessRunner.abortIfAlive(own.get());
                                        }).onStart(p -> {
                                            own.set(p);
                                            currentProcess = p;
                                        }).run();
        boolean stopped = matches[0] >= q.limit(); // killed on purpose, which is not a failure
        return new SearchResult(List.copyOf(lines), result.stderr(), stopped ? 0 : result.exitCode(),
                                        result.timedOut());
    }

    /**
     * One line of rg's {@code --json} output as the line it reports: a match, or (with context) a line beside one. Long
     * lines are cut to a window around the match, so a hit deep in a minified file is still seen. A line that is not
     * UTF-8 arrives as base64 {@code bytes} instead of {@code text}, and is decoded leniently rather than dropped.
     */
    static Match parseMatch(String raw) {
        try {
            JsonNode root = Util.MAPPER.readTree(raw);
            String type = root.path("type").asText();
            if (!"match".equals(type) && !"context".equals(type))
                return null;
            JsonNode data = root.path("data");
            String path = data.path("path").path("text").asText(null);
            int line = data.path("line_number").asInt(-1);
            if (path == null || line < 1)
                return null;
            JsonNode lines = data.path("lines");
            byte[] bytes = lines.has("text")
                                            ? lines.path("text").asText("").getBytes(StandardCharsets.UTF_8)
                                            : Base64.getDecoder().decode(lines.path("bytes").asText(""));
            // rg reports the match's position in bytes; the window is cut in characters
            int startByte = Math.min(bytes.length, Math.max(0, data.path("submatches").path(0).path("start").asInt(0)));
            int focus = new String(bytes, 0, startByte, StandardCharsets.UTF_8).length();
            String text = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\r", "")
                                            .replaceAll("\n$", "");
            var cut = truncateLine(text, focus);
            return new Match(Path.of(path), line, cut.text(), "match".equals(type), cut.truncated());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean adjacent(Match a, Match b) {
        return a.path().equals(b.path()) && b.line() == a.line() + 1;
    }

    /** Whether a context line follows the last match shown closely enough to be its trailing context. */
    private static boolean withinContext(List<Match> lines, Match contextLine, int context) {
        for (int i = lines.size() - 1; i >= 0; i--)
            if (lines.get(i).isMatch())
                return lines.get(i).path().equals(contextLine.path())
                                                && contextLine.line() <= lines.get(i).line() + context;
        return false;
    }

    private static String formatPath(Path searchPath, Path file, boolean isDirectory) {
        if (!file.isAbsolute()) // as rg reports it from inside the search directory
            return file.normalize().toString().replace('\\', '/');
        if (isDirectory) {
            try {
                Path relative = searchPath.relativize(file);
                if (!relative.toString().startsWith(".."))
                    return relative.toString().replace('\\', '/');
            } catch (IllegalArgumentException ignored) {}
        }
        Path name = file.getFileName();
        return name == null ? file.toString() : name.toString();
    }

    static TruncatedLine truncateLine(String line) {
        return truncateLine(line, 0);
    }

    /** At most {@link #MAX_LINE_LENGTH} characters of {@code line}, taken around {@code focus} (the match). */
    static TruncatedLine truncateLine(String line, int focus) {
        if (line.length() <= MAX_LINE_LENGTH)
            return new TruncatedLine(line, false);
        int start = Math.max(0, Math.min(focus - MAX_LINE_LENGTH / 4, line.length() - MAX_LINE_LENGTH + 1));
        String lead = start > 0 ? "…" : "";
        int end = start + MAX_LINE_LENGTH - 1 - lead.length();
        return new TruncatedLine(lead + Util.cut(line, start, end) + (end < line.length() ? "…" : ""), true);
    }

    @Override
    public ToolResultView renderResult(Args args, ToolResult result, String cwd) {
        if (result.isError())
            return ToolResultView.of(result.content());
        Map<String, Object> details = result.details();
        Object mc = details.get("matchCount");
        if (mc instanceof Number n)
            return ToolResultView.of(Util.count(n.longValue(), "match", "matches"));
        return ToolResultView.of(result.content());
    }

    /** One reported line: a match, or context beside one, already cut to its display window. */
    record Match(Path path, int line, String text, boolean isMatch, boolean truncated) {
    }
    record TruncatedLine(String text, boolean truncated) {
    }
}
