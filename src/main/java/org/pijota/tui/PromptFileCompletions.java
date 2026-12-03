package org.pijota.tui;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class PromptFileCompletions {
    private static final int LARGE_DIR_THRESHOLD = 64;
    private static final long CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(2);

    private record Entry(String name, String lower, boolean isDir) {
    }

    private record DirCache(Path dir, FileTime mtime, long cachedAtNanos, List<Entry> entries) {
    }

    private static volatile DirCache cache;

    private PromptFileCompletions() {}

    static List<CompletionItem> complete(String text) {
        int lastSpace = text.lastIndexOf(' ');
        String token = lastSpace >= 0 ? text.substring(lastSpace + 1) : text;
        // A leading @ marks a file reference: strip it for filesystem resolution, then re-add it to each completion so
        // the reference survives (otherwise "@/usr/lib" resolves "@/usr/" as a relative dir and finds nothing).
        // Bare-path
        // tab-completion (no @) keeps working.
        boolean atRef = token.startsWith("@");
        String prefix = atRef ? token.substring(1) : token;
        if (token.isEmpty() || (!atRef && prefix.isBlank()))
            return List.of();
        String at = atRef ? "@" : "";
        try {
            Path dir;
            String filePrefix;
            int lastSep = Math.max(prefix.lastIndexOf('/'), prefix.lastIndexOf(File.separatorChar));
            if (lastSep >= 0) {
                String dirStr = prefix.substring(0, lastSep + 1);
                dir = Path.of(dirStr);
                if (!dir.isAbsolute())
                    dir = Path.of("").toAbsolutePath().resolve(dir);
                filePrefix = prefix.substring(lastSep + 1);
            } else {
                dir = Path.of("").toAbsolutePath();
                filePrefix = prefix;
            }
            dir = dir.normalize();
            if (!Files.isDirectory(dir))
                return List.of();
            String fPrefix = filePrefix.toLowerCase(Locale.ROOT);
            String basePrefix = at + (lastSep >= 0 ? prefix.substring(0, lastSep + 1) : "");
            return entriesFor(dir).stream().filter(e -> e.lower().contains(fPrefix)).limit(15).map(e -> {
                // A file name is somebody else's bytes too, and on Linux it may hold an ESC. The agent creates
                // files from archives, downloads and generated output, so the listing is not a trusted source.
                String display = TerminalText.printable(basePrefix + e.name()) + (e.isDir() ? "/" : "");
                return new CompletionItem(display, e.isDir() ? "dir" : "");
            }).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<Entry> entriesFor(Path dir) throws IOException {
        FileTime mtime = Files.getLastModifiedTime(dir);
        long now = System.nanoTime();
        DirCache cached = cache;
        if (cached != null && cached.dir().equals(dir) && cached.mtime().equals(mtime)
                                        && now - cached.cachedAtNanos() < CACHE_TTL_NANOS)
            return cached.entries();
        List<Entry> scanned;
        try (var stream = Files.list(dir)) {
            scanned = stream.map(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith("."))
                    return null;
                return new Entry(name, name.toLowerCase(Locale.ROOT), Files.isDirectory(p));
            }).filter(java.util.Objects::nonNull).sorted(Comparator.comparing(Entry::lower)).toList();
        }
        if (scanned.size() > LARGE_DIR_THRESHOLD)
            cache = new DirCache(dir, mtime, now, scanned);
        return scanned;
    }
}
