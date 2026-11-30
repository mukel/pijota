package org.pijota.tools;

import org.pijota.llm.ToolSchema;
import org.pijota.util.ProcessRunner;
import org.pijota.util.Util;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** Finds files by glob pattern, answering with paths rather than contents. */
public final class GlobTool implements Tool {
    private static final int DEFAULT_LIMIT = 1000;
    private static final long DEFAULT_TIMEOUT_SECONDS = 30;
    private volatile Process currentProcess;
    private final SearchBackend searchBackend;

    /** Injectable search backend so tests can bypass process spawns. */
    @FunctionalInterface
    interface SearchBackend {
        SearchResult search(String pattern, Path searchPath, int limit, long timeoutSeconds) throws IOException;
    }

    public GlobTool() {
        this.searchBackend = this::processSearch;
    }

    GlobTool(SearchBackend searchBackend) {
        this.searchBackend = searchBackend;
    }

    @Override
    public String name() {
        return "glob";
    }

    @Override
    public String glyph() {
        return ToolGlyphs.INSPECT;
    }

    @Override
    public String description() {
        return "Search for files by glob pattern. Returns matching file paths relative to the search directory. "
                                        + "Respects .gitignore. Output is truncated to 1000 results or 100KB.";
    }

    @Override
    public boolean defaultEnabled() {
        return true;
    }

    @Override
    public Map<String, Object> schema() {
        return ToolSchema.object().str("pattern",
                                        "Glob pattern to match files, e.g. '*.ts', '**/*.json', or 'src/**/*.spec.ts'",
                                        true).str("path", "Directory to search in (default: current directory)")
                                        .integer("limit", "Maximum number of results (default: 1000)")
                                        .number("timeout", "Timeout in seconds before file search is killed (default 30)")
                                        .build();
    }

    @Override
    public CompletableFuture<ToolResult> execute(String toolCallId, Args args, String cwd) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String pattern = args.getString("pattern");
                if (pattern == null || pattern.isBlank())
                    return ToolResult.error("No pattern provided");

                Path base = Util.resolveDir(cwd);
                Path searchPath = Util.resolveSearchPath(base, args.getString("path"));
                if (!Files.exists(searchPath))
                    return ToolResult.error("Path not found: " + searchPath);

                int limit = Math.max(1, args.getInt("limit", DEFAULT_LIMIT));
                long timeout = Math.max(1, args.getLong("timeout", DEFAULT_TIMEOUT_SECONDS));

                // One past the limit, so "limit reached" means there was more, not that exactly that many exist.
                SearchResult result = searchBackend.search(pattern, searchPath, limit + 1, timeout);
                if (result.lines().isEmpty())
                    return ToolResult.success("No files found matching pattern: " + pattern);

                boolean limitReached = result.lines().size() > limit;
                var shown = limitReached ? result.lines().subList(0, limit) : result.lines();
                String output = String.join("\n", shown);
                if (limitReached)
                    output += "\n\n[" + limit + " results limit reached. Use limit=" + (limit * 2)
                                                    + " for more, or refine pattern]";
                var truncated = ToolOutputStore.bound(output, ToolOutputStore.DEFAULT_MAX_CHARS, "pijota-find-");

                var details = new LinkedHashMap<String, Object>(truncated.details());
                details.put("backend", result.backend());
                details.put("resultCount", shown.size());
                if (limitReached)
                    details.put("resultLimitReached", limit);
                return ToolResult.success(truncated.text(), details);
            } catch (IOException e) {
                return ToolResult.error("Find error: " + e.getMessage());
            }
        });
    }

    @Override
    public void abort() {
        ProcessRunner.abortIfAlive(currentProcess);
    }

    private SearchResult processSearch(String pattern, Path searchPath, int limit, long timeoutSeconds) {
        try {
            SearchResult result = rgSearch(pattern, searchPath, limit, timeoutSeconds);
            if (result == null)
                result = fdSearch(pattern, searchPath, limit, timeoutSeconds);
            if (result == null)
                result = javaSearch(pattern, searchPath, limit);
            return result != null ? result : new SearchResult(List.of(), "java");
        } catch (IOException e) {
            return new SearchResult(List.of(), "java");
        }
    }

    /**
     * fd matches a glob against the file name alone, so a pattern naming directories ({@code src/*.ts}) is left to the
     * next backend rather than answered with nothing.
     */
    SearchResult fdSearch(String pattern, Path searchPath, int limit, long timeoutSeconds) {
        if (anchoredPattern(pattern).contains("/"))
            return null;
        return runFileSearch(List.of("fd", "--hidden", "--exclude", ".git", "--type", "f", "--glob", "--",
                                        anchoredPattern(pattern)), searchPath, limit, timeoutSeconds, "fd");
    }

    private SearchResult rgSearch(String pattern, Path searchPath, int limit, long timeoutSeconds) {
        // --hidden finds dotfiles, and with them the repository's own .git internals: never what was asked for. Last,
        // because rg lets the last matching glob win, and a pattern like **/* matches the .git directory too.
        return runFileSearch(List.of("rg", "--files", "--hidden", "--glob", anchoredPattern(pattern), "--glob",
                                        "!.git"), searchPath, limit, timeoutSeconds, "rg");
    }

    /**
     * The pattern as the finders read it from inside the search directory, where a leading {@code ./} names nothing.
     */
    static String anchoredPattern(String pattern) {
        return pattern.startsWith("./") ? pattern.substring(2) : pattern;
    }

    /**
     * Runs an external file-finder ({@code fd}/{@code rg}) from inside the search directory, returning up to
     * {@code limit} paths relative to it, a timeout marker, or null on failure so the caller can fall back.
     *
     * <p>
     * From inside, because both finders anchor a glob's directories to their working directory: started elsewhere with
     * the directory as an argument, {@code migrations/*.js} matched nothing. Read as it streams and stopped at the
     * limit, because a listing of a large tree is not worth holding to throw away.
     */
    private SearchResult runFileSearch(List<String> command, Path searchPath, int limit, long timeoutSeconds,
                                    String backend) {
        var lines = new ArrayList<String>();
        // This call's own finder: calls run in parallel on one tool instance, so the shared field may be another's.
        var own = new AtomicReference<Process>();
        try {
            var result = ProcessRunner.command(command).workDir(searchPath).timeout(Duration.ofSeconds(timeoutSeconds))
                                            .consumeStdoutLines(line -> {
                                                if (lines.size() >= limit)
                                                    ProcessRunner.abortIfAlive(own.get());
                                                else if (!line.isBlank())
                                                    lines.add(relativize(searchPath, searchPath.resolve(line)));
                                            }).onStart(p -> {
                                                own.set(p);
                                                currentProcess = p;
                                            }).run();
            if (result.timedOut())
                return new SearchResult(List.of("[" + backend + " timed out after " + timeoutSeconds + " seconds]"),
                                                backend);
            // rg answers "nothing matched" with exit 1: an answer, not a failure to fall back from
            boolean answered = result.exitCode() == 0 || lines.size() >= limit
                                            || (result.exitCode() == 1 && "rg".equals(backend));
            return answered ? new SearchResult(List.copyOf(lines), backend) : null;
        } catch (Exception ignored) {
            return null;
        } finally {
            currentProcess = null;
        }
    }

    static SearchResult javaSearch(String pattern, Path searchPath, int limit) throws IOException {
        String anchored = anchoredPattern(pattern);
        var matcher = FileSystems.getDefault().getPathMatcher("glob:" + anchored);
        // As deep as the pattern names directories (src/*.ts is two levels), or all the way down for **.
        int maxDepth = anchored.contains("**") ? 64 : anchored.split("/", -1).length;
        var results = new ArrayList<String>();
        try (Stream<Path> stream = Files.walk(searchPath, maxDepth)) {
            stream.filter(Files::isRegularFile).filter(p -> matcher.matches(searchPath.relativize(p))).limit(limit)
                                            .forEach(p -> results.add(relativize(searchPath, p)));
        }
        return new SearchResult(results, "java");
    }

    private static String relativize(Path base, Path path) {
        try {
            Path absolute = path.isAbsolute() ? path : path.toAbsolutePath();
            Path rel = base.toAbsolutePath().normalize().relativize(absolute.normalize());
            return rel.toString().replace('\\', '/');
        } catch (Exception ignored) {
            return path.toString().replace('\\', '/');
        }
    }

    record SearchResult(List<String> lines, String backend) {
    }
}
