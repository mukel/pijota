package org.pijota.tools;

import org.pijota.util.PijotaHome;
import org.pijota.util.Util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps the full text of oversized tool output on disk and hands back a bounded excerpt for the context.
 *
 * <p>
 * The model reads the excerpt; the path lets the user (or a later tool call) reach the rest. Entries older than the
 * retention window are swept, since a transcript should not grow without limit.
 */
public final class ToolOutputStore {
    public static final int DEFAULT_MAX_CHARS = 100_000;
    private static final Duration RETENTION = Duration.ofDays(7);

    private ToolOutputStore() {}

    public record Stored(String text, Map<String, Object> details) {
    }

    public static Path save(String text, String prefix) throws IOException {
        cleanupBestEffort();
        Path dir = PijotaHome.resolve("tool-output");
        Files.createDirectories(dir);
        Path file = Files.createTempFile(dir, cleanPrefix(prefix), ".txt");
        Files.writeString(file, text == null ? "" : text);
        return file;
    }

    /**
     * {@code text} as the context should carry it: whole when it fits, else head and tail with the full text saved and
     * named. Saving can fail (a full disk, a read-only home); the excerpt is still the answer then, just without a
     * path, rather than the whole tool call failing over a convenience.
     */
    public static Stored bound(String text, int maxChars, String prefix) {
        if (text == null)
            text = "";
        if (text.length() <= maxChars)
            return new Stored(text, Map.of());
        var details = new LinkedHashMap<String, Object>();
        details.put("truncated", true);
        details.put("maxChars", maxChars);
        String path = null;
        try {
            path = save(text, prefix).toString();
            details.put("outputPath", path);
            details.put("fullOutputPath", path);
        } catch (IOException e) {
            details.put("saveError", e.getMessage());
        }
        return new Stored(Util.truncateHeadTail(text, maxChars, path), Map.copyOf(details));
    }

    private static String cleanPrefix(String prefix) {
        String p = prefix == null || prefix.isBlank() ? "tool-" : prefix;
        p = p.replaceAll("[^A-Za-z0-9._-]", "_");
        return p.length() >= 3 ? p : "tool-";
    }

    private static void cleanupBestEffort() {
        Path dir = PijotaHome.resolve("tool-output");
        long cutoff = System.currentTimeMillis() - RETENTION.toMillis();
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                try {
                    if (Files.getLastModifiedTime(file).toMillis() < cutoff)
                        Files.deleteIfExists(file);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
