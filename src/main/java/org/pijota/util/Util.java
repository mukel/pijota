package org.pijota.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class Util {
    private static final Logger LOG = LoggerFactory.getLogger(Util.class);
    public static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule())
                                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /**
     * Best-effort restrict a path to its owner (files to {@code 0600}, directories to {@code 0700}) so secrets (API
     * keys, OAuth tokens) and session transcripts under {@code ~/.pijota} aren't readable by other local users. No-op
     * on non-POSIX filesystems (e.g. Windows), where filesystem ACLs govern access instead.
     */
    public static void restrictToOwner(Path path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions
                                            .fromString(Files.isDirectory(path) ? "rwx------" : "rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // non-POSIX filesystem, or the path vanished. Best effort, not a hard guarantee.
        }
    }

    /**
     * Atomic replace where supported; plain replace fallback for filesystems that reject atomic moves. Windows refuses
     * to replace a file another process has open for that moment (a second pj reading settings, an editor, a virus
     * scanner) with access denied, so there it is retried briefly before the failure is believed.
     */
    public static void replaceFile(Path tmp, Path target) throws IOException {
        for (int attempt = 1;; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException e) {
                if (!Platform.isWindows() || attempt == 5)
                    throw e;
                try {
                    Thread.sleep(20L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * SSRF guard: true if {@code host} resolves to a loopback, link-local (incl. {@code 169.254.169.254} cloud
     * metadata), site-local/private, wildcard, or multicast address. Used to stop a prompt-injected agent from steering
     * an outbound fetcher (webfetch, the headless browser) at internal services or the metadata endpoint. Fails open on
     * resolution errors. An unresolvable host just fails the fetch with a normal network error.
     */
    public static boolean isInternalAddress(String host) {
        try {
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()
                                                || addr.isAnyLocalAddress() || addr.isMulticastAddress())
                    return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private Util() {}

    /**
     * {@code s.substring(start, end)}, clamped to the string and never splitting a surrogate pair: half an emoji is not
     * a character, and JSON encoders write it as {@code ?}. A boundary inside a pair moves to leave the pair out.
     */
    public static String cut(String s, int start, int end) {
        start = Math.clamp(start, 0, s.length());
        end = Math.clamp(end, start, s.length());
        if (start > 0 && start < s.length() && Character.isLowSurrogate(s.charAt(start)))
            start++;
        if (end > start && end < s.length() && Character.isLowSurrogate(s.charAt(end)))
            end--;
        return s.substring(start, Math.max(start, end));
    }

    public static String truncate(String s, int maxLen) {
        if (s == null)
            return "";
        if (s.length() <= maxLen)
            return s;
        return cut(s, 0, maxLen) + "...";
    }

    /**
     * {@code s} clipped to at most {@code max} display columns using a single-glyph {@code "…"} that fits inside the
     * budget (so the result is never wider than {@code max}). Null or blank → {@code ""}. The app-wide "shorten this to
     * fit" helper; distinct from {@link #truncate} (which appends {@code "..."} and overshoots) and
     * {@link #truncateWords} (which snaps to a word boundary).
     */
    public static String ellipsize(String s, int max) {
        if (s == null || s.isBlank())
            return "";
        return s.length() <= max ? s : cut(s, 0, max - 1) + "…";
    }

    public static String truncateWords(String s, int maxLen) {
        if (s == null || s.length() <= maxLen)
            return truncate(s, maxLen);
        int cut = maxLen - 3;
        if (cut <= 0)
            return cut(s, 0, maxLen) + "...";
        int lastSpace = s.lastIndexOf(' ', cut);
        if (lastSpace > cut / 2)
            return s.substring(0, lastSpace) + "...";
        return cut(s, 0, cut) + "...";
    }

    public static String escapeJson(String s) {
        var sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20)
                        sb.append(String.format("\\u%04x", (int) c));
                    else
                        sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    public static int getInt(Map<String, Object> args, String key, int defaultVal) {
        Object val = args.get(key);
        return val instanceof Number n ? n.intValue() : defaultVal;
    }

    public static long getLong(Map<String, Object> args, String key, long defaultVal) {
        Object val = args.get(key);
        return val instanceof Number n ? n.longValue() : defaultVal;
    }

    public static String getString(Map<String, Object> args, String key) {
        return getString(args, key, null);
    }

    public static String getString(Map<String, Object> args, String key, String defaultVal) {
        Object val = args.get(key);
        return val instanceof String s && !s.isBlank() ? s : defaultVal;
    }

    public static String getFirstString(Map<String, Object> args, String... keys) {
        for (String key : keys) {
            String val = getString(args, key, null);
            if (val != null)
                return val;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    /**
     * Whether a tool call's arguments can be read at all.
     *
     * <p>
     * {@link #parseJsonArgs} answers an empty map both for {@code "{}"}, a real call that takes no arguments, and for a
     * string that does not parse, which is what a reply truncated mid-call leaves behind. The two need different
     * handling, and emptiness cannot tell them apart. Absent arguments count as usable: plenty of tools take none.
     */
    public static boolean isUsableJsonArgs(String jsonArgs) {
        if (jsonArgs == null || jsonArgs.isBlank())
            return true;
        try {
            MAPPER.readTree(jsonArgs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static Map<String, Object> parseJsonArgs(String jsonArgs) {
        try {
            return MAPPER.readValue(jsonArgs, Map.class);
        } catch (Exception e) {
            // a tool then runs with NO arguments, which looks like a mysterious tool bug. Record why
            LOG.debug("Could not parse tool arguments as JSON ({}); treating as empty", e.getMessage());
            return Map.of();
        }
    }

    public static String coalesce(String... values) {
        for (String v : values)
            if (v != null && !v.isBlank())
                return v;
        return null;
    }

    /**
     * Whether stdout is a terminal rather than a pipe or a file. Asked of what fd 1 is where the OS says (Linux);
     * elsewhere a console's presence is the best signal Java 21 offers.
     */
    public static boolean stdoutIsTerminal() {
        try {
            String target = Files.readSymbolicLink(Path.of("/proc/self/fd/1")).toString();
            return target.startsWith("/dev/pts") || target.startsWith("/dev/tty");
        } catch (Exception e) {
            return consoleIsTerminal();
        }
    }

    /**
     * Whether the JVM's console is an interactive terminal. Java 22+ hands out a Console even when the streams are
     * redirected, and only its {@code isTerminal()} (absent from the Java 21 API this compiles against) tells the two
     * apart; before 22, having a console at all meant a terminal.
     */
    public static boolean consoleIsTerminal() {
        Console console = System.console();
        if (console == null)
            return false;
        try {
            return (boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * {@code text} with every control character but tab and the line breaks in caret notation, as {@code less} and
     * {@code git} show them ({@code ESC} becomes {@code ^[}): what a terminal would obey becomes what it prints.
     */
    public static String printableDocument(String text) {
        if (text == null)
            return null;
        StringBuilder out = null; // stays null while nothing needs doing, which is the common case
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= ' ' && ch != '\177' || ch == '\t' || ch == '\n' || ch == '\r') {
                if (out != null)
                    out.append(ch);
                continue;
            }
            if (out == null)
                out = new StringBuilder(text.length() + 8).append(text, 0, i);
            out.append('^').append((char) (ch ^ 0x40)); // NUL -> @, ESC -> [, DEL -> ?
        }
        return out == null ? text : out.toString();
    }

    /**
     * Text bound for a file read later, like an export: colour dropped, since a document has none to show, and every
     * other control character made printable, since {@code cat} on the file would obey it.
     */
    public static String forDocument(String text) {
        return printableDocument(text.replaceAll("\u001b\\[[0-9;]*m", ""));
    }

    public static String stripSystemReminders(String text) {
        if (text == null || text.isBlank())
            return "";
        return text.replaceAll("(?s)<system-reminder>.*?</system-reminder>", "");
    }

    /** The project-wide rough token estimate from a character count (~4 characters per token). */
    public static long approxTokens(long chars) {
        return (long) Math.ceil(chars / 4.0);
    }

    public static Path resolveSearchPath(Path base, String rawPath) {
        if (rawPath == null || rawPath.isBlank())
            return base.toAbsolutePath().normalize();
        Path path = Path.of(rawPath);
        return path.isAbsolute() ? path.normalize() : base.resolve(path).normalize();
    }

    /** The dominant line ending of {@code s}: {@code "\r\n"}, {@code "\r"}, or {@code "\n"} (default). */
    public static String detectLineEnding(String s) {
        if (s.contains("\r\n"))
            return "\r\n";
        if (s.contains("\r"))
            return "\r";
        return "\n";
    }

    /** Convert LF-normalized {@code s} back to {@code lineEnding}. */
    public static String restoreLineEndings(String s, String lineEnding) {
        return "\n".equals(lineEnding) ? s : s.replace("\n", lineEnding);
    }

    /** Normalize CRLF/CR line endings to LF. */
    public static String normalizeToLF(String s) {
        return s.replace("\r\n", "\n").replace("\r", "\n");
    }

    public static int countOccurrences(String haystack, String needle) {
        if (needle == null || needle.isEmpty() || haystack == null)
            return 0;
        int count = 0, idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    public static String resolvePath(Map<String, Object> args) {
        return getFirstString(args, "path", "filePath", "file_path");
    }

    public static String resolvePath(Map<String, Object> args, String cwd) {
        String path = resolvePath(args);
        if (path == null)
            return null;
        Path p = Path.of(path);
        if (p.isAbsolute() || cwd == null || cwd.isBlank())
            return p.normalize().toString();
        return Path.of(cwd).resolve(p).normalize().toString();
    }

    public static String relativePath(Path path, String cwd) {
        try {
            Path base = Path.of(cwd).toAbsolutePath().normalize();
            Path abs = path.toAbsolutePath().normalize();
            if (abs.startsWith(base))
                return base.relativize(abs).toString();
        } catch (Exception ignored) {}
        return path.toString();
    }

    public static int countNewlines(String s) {
        if (s == null || s.isEmpty())
            return 0;
        int c = 0;
        for (int i = 0; i < s.length(); i++)
            if (s.charAt(i) == '\n')
                c++;
        return c;
    }

    public static Path resolveDir(String cwd) {
        return cwd != null ? Path.of(cwd) : Path.of(System.getProperty("user.dir"));
    }

    /**
     * The first three quarters and the last quarter of {@code text}, at most {@code maxChars} of it, cut at line ends.
     * A cut in mid-line split a colour code as readily as a word, and the half that stayed printed as text: a picture
     * drawn in truecolour came back with {@code 48;2;7;25;116m} in the middle of it. A side whose last line end is
     * further back than half its share is cut where it falls, so one enormous line still keeps most of its room.
     */
    public static String truncateHeadTail(String text, int maxChars, String fullOutputPath) {
        if (text == null || text.isBlank())
            return "";
        if (text.length() <= maxChars)
            return text;
        int headChars = maxChars * 3 / 4;
        int tailChars = maxChars - headChars;
        int headEnd = text.lastIndexOf('\n', headChars);
        if (headEnd < headChars / 2)
            headEnd = headChars;
        int tailStart = text.indexOf('\n', text.length() - tailChars) + 1;
        if (tailStart == 0 || tailStart > text.length() - tailChars / 2)
            tailStart = text.length() - tailChars;
        String fullClause = fullOutputPath != null ? ". Full output: " + fullOutputPath : "";
        return cut(text, 0, headEnd) + "\n\n[...truncated " + formatSize(tailStart - headEnd) + fullClause + "...]\n\n"
                                        + cut(text, tailStart, text.length());
    }

    public static String truncateHeadTail(String text, int maxChars) {
        return truncateHeadTail(text, maxChars, null);
    }

    /** Human-readable size (B/KB/MB), locale-independent (always a {@code .} decimal). */
    public static String formatSize(int bytes) {
        if (bytes < 1024)
            return bytes + "B";
        if (bytes < 1024 * 1024)
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0));
    }

    public static String fmtCount(int value) {
        return fmtCount((long) value);
    }

    /** {@code count(1, "match", "matches")} → "1 match"; {@code count(3, …)} → "3 matches". No "(s)" hedging. */
    public static String count(long n, String singular, String plural) {
        return n + " " + (n == 1 ? singular : plural);
    }

    /**
     * The compact spelling: whole thousands, and one fractional digit for millions. The lossiest of the three, for
     * figures that are read rather than watched -- see {@link #fmtCountPrecise} and {@link #fmtCountFixed}.
     */
    public static String fmtCount(long value) {
        // 1M, not 1.0M: two columns saved on a figure that is on screen constantly, and the same spelling the model
        // catalogue and /goal's own "1M" budgets use. A real fraction still shows, as 1.5M.
        if (value >= 1_000_000)
            return trimZeros(String.format(Locale.ROOT, "%.1f", value / 1_000_000.0)) + "M";
        if (value >= 1_000)
            return (value / 1_000) + "K";
        return Long.toString(value);
    }

    /**
     * Like {@link #fmtCount} but keeps two significant fractional digits (trailing zeros trimmed): {@code 600},
     * {@code 1.22K}, {@code 12.3K}, {@code 1.05M}. For live counts where the integer-K rounding loses too much.
     */
    public static String fmtCountPrecise(long value) {
        if (value >= 1_000_000)
            return trimZeros(String.format(Locale.ROOT, "%.2f", value / 1_000_000.0)) + "M";
        if (value >= 1_000)
            return trimZeros(String.format(Locale.ROOT, "%.2f", value / 1_000.0)) + "K";
        return Long.toString(value);
    }

    /**
     * The same figure with both fractional digits kept, for a number that is redrawn in place.
     *
     * <p>
     * Trimming is right for a line written once, and wrong for one that updates: a token count climbing past 4.27K to
     * 4.30K loses a column and takes it back a moment later, so the whole status line shrinks and grows while nothing
     * of consequence has happened. Digits before the point are left alone -- they change rarely, and only ever grow.
     */
    public static String fmtCountFixed(long value) {
        if (value >= 1_000_000)
            return String.format(Locale.ROOT, "%.2f", value / 1_000_000.0) + "M";
        if (value >= 1_000)
            return String.format(Locale.ROOT, "%.2f", value / 1_000.0) + "K";
        return Long.toString(value);
    }

    private static String trimZeros(String s) {
        if (s.indexOf('.') < 0)
            return s;
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    public static String formatDuration(long ms) {
        long seconds = ms / 1000;
        if (seconds < 60)
            return seconds + "s";
        long minutes = seconds / 60;
        seconds %= 60;
        if (minutes < 60)
            return minutes + "m" + (seconds > 0 ? seconds + "s" : "");
        long hours = minutes / 60;
        minutes %= 60;
        return hours + "h" + (minutes > 0 ? minutes + "m" : "") + (seconds > 0 ? seconds + "s" : "");
    }

    /**
     * How a frontend announces a backoff, so the TUI and print mode word it the same way.
     *
     * <p>
     * The reason rides on the first attempt only. Repeating it turned five retries into ten lines of the same sentence,
     * and the wording providers use is long ("...Is it running and is the base URL correct?"). The tail of the sequence
     * still names it: whatever the last attempt failed with is what the turn reports when it gives up.
     */
    public static String retryLine(int attempt, int maxAttempts, long delayMs, String reason) {
        String head = "retrying in " + formatDuration(delayMs) + " (" + attempt + "/" + maxAttempts + ")";
        return attempt == 1 && reason != null && !reason.isBlank() ? head + " · " + reason : head;
    }

    /**
     * Stdin, if anything arrives on it within {@code grace}; otherwise nothing, without waiting for an end that a
     * parent holding it open may never send.
     */
    public static String readStdinIfItSpeaks(Duration grace) {
        long deadline = System.nanoTime() + grace.toNanos();
        try {
            while (System.in.available() == 0 && System.nanoTime() < deadline)
                Thread.sleep(20);
            return System.in.available() > 0 ? readStdin() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Reads all of stdin as UTF-8 and strips it; returns {@code null} on any read error. */
    public static String readStdin() {
        try {
            return new String(System.in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            return null;
        }
    }

    public static String formatRelative(long epochMs) {
        long diff = epochMs - System.currentTimeMillis();
        long abs = Math.abs(diff);
        String prefix = diff >= 0 ? "in " : "";
        String suffix = diff >= 0 ? "" : " ago";
        if (abs < 60_000)
            return prefix + (abs / 1000) + "s" + suffix;
        if (abs < 3600_000)
            return prefix + (abs / 60_000) + "m" + suffix;
        if (abs < 86_400_000)
            return prefix + (abs / 3600_000) + "h" + suffix;
        return prefix + (abs / 86_400_000) + "d" + suffix;
    }

    public static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    public static String shortUuid(int len) {
        return UUID.randomUUID().toString().replace("-", "").substring(0, Math.min(len, 32));
    }

    /**
     * Tool names whose {@code command} argument is a shell command, so security/permission gates (which key on this
     * set) inspect them like the {@code bash} tool: the bash tool, tmux's runner, and the background-jobs runner.
     */
    public static final Set<String> SHELL_TOOL_NAMES = Set.of("bash", "tmux_bash", "jobs_run");

    public static String parseBashArgs(String argsJson) {
        return parseJsonArgs(argsJson).get("command") instanceof String s ? s : null;
    }

    public static String shortenCwd(String cwd) {
        String home = System.getProperty("user.home");
        if (home == null)
            return cwd;
        String resolved = Path.of(cwd).toAbsolutePath().toString();
        String resolvedHome = Path.of(home).toAbsolutePath().toString();
        if (!resolved.startsWith(resolvedHome))
            return cwd;
        if (resolved.equals(resolvedHome))
            return "~";
        return "~" + resolved.substring(resolvedHome.length());
    }

    public static String deltaPrefix(String full, String previous) {
        if (full == null || full.isEmpty())
            return "";
        if (previous == null || previous.isEmpty())
            return full;
        return full.startsWith(previous) ? full.substring(previous.length()) : full;
    }

    public static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * Shell-encodes a value as a shell expects a path argument, quoting only when needed (like zsh's {@code ${(q)}} /
     * {@code printf %q}): a value of only safe characters is returned bare; anything with spaces, quotes, {@code $},
     * globs, etc. is wrapped in single quotes (embedded {@code '} escaped as {@code '\''}), making spaces/{@code "}/
     * {@code '} all literal. {@code ~} is kept unquoted so a leading {@code ~/} still expands.
     */
    public static String shellQuoteIfNeeded(String value) {
        if (value.isEmpty())
            return "''";
        return value.matches("[A-Za-z0-9._/@%+,:=~-]+") ? value : shellQuote(value);
    }

    /** "1 item" / "3 items": a count with its regularly-pluralized noun (the recurring {@code n==1?"":"s"} idiom). */
    public static String plural(long n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /**
     * The terminal's width for output written before there is a terminal object to ask: {@code COLUMNS} when the shell
     * exports it, and otherwise the 80 that {@code --help} is authored for.
     *
     * <p>
     * Shared rather than duplicated because the screens that need it are the ones a person meets first, and they have
     * to agree: the model list and the first-run guidance were folded to two different widths, and the guidance's was
     * 96, which is not a width any terminal is.
     */
    public static int terminalWidth() {
        int columns = parseWidth(System.getenv("COLUMNS"));
        if (columns >= 40)
            return columns;
        if (System.console() == null)
            return 80;
        try {
            var process = new ProcessBuilder("stty", "size").redirectInput(new java.io.File("/dev/tty")).start();
            String size = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.waitFor() == 0 && !size.isEmpty())
                columns = parseWidth(size.substring(size.lastIndexOf(' ') + 1));
            if (columns >= 40)
                return columns;
        } catch (Exception ignored) {
            // No controlling terminal (a pipe or test): the default below is the safe answer.
        }
        return 80;
    }

    private static int parseWidth(String value) {
        try {
            return Integer.parseInt(value);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * Folds {@code text} at spaces to {@code width}, continuing each line under {@code indent}.
     *
     * <p>
     * For the screens printed before there is a terminal to lay text out properly: the first-run guidance and the trust
     * prompt. Both were written with the line breaks typed in, to widths that were not the reader's, so a narrower
     * terminal folded them again in the middle of words.
     */
    public static String wrap(String text, int width, String indent) {
        // A run of spaces survives rather than collapsing: the leading ones are the line's own indent, placing the
        // " y" of an option against its neighbours, and an inner run is the column that option's text starts in.
        var out = new StringBuilder();
        int column = 0;
        boolean started = false;
        for (String word : text.split(" ")) {
            if (word.isEmpty()) {
                out.append(' ');
                column++;
                continue;
            }
            if (started && column + 1 + word.length() > width) {
                out.append('\n').append(indent);
                column = indent.length();
            } else if (started) {
                out.append(' ');
                column++;
            }
            out.append(word);
            column += word.length();
            started = true;
        }
        return out.toString();
    }

    public static String firstLine(String text) {
        if (text == null || text.isBlank())
            return "";
        return text.stripTrailing().lines().findFirst().orElse("");
    }

    /**
     * Wrap {@code text} in an OSC 8 terminal hyperlink to {@code url} (terminals without support just show the text).
     * Not past 8KB of URL: the wrapper re-opens the link on every row it spans, so a multi-megabyte {@code data:} link
     * printed rows times its size, and no terminal follows one.
     */
    public static String osc8Link(String url, String text) {
        if (url.length() > 8192)
            return text;
        return "\033]8;;" + url + "\033\\" + text + "\033]8;;\033\\";
    }

}
