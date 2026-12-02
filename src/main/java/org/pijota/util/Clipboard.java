package org.pijota.util;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Copies text to the OS clipboard by piping it to the platform's native clipboard command: {@code pbcopy} (macOS),
 * {@code clip} (Windows), or {@code wl-copy} / {@code xclip} / {@code xsel} (Linux), whichever is present. This
 * deliberately avoids {@code java.awt.Toolkit}: on macOS it forces an AWT/Dock startup that steals focus from the
 * terminal, and it is absent from the GraalVM native image (pijota's primary distribution).
 *
 * <p>
 * Output is discarded rather than captured: {@code xclip}/{@code wl-copy} fork a child that keeps stdout open to serve
 * the selection, which would block a capturing reader, so we redirect to the null device and never read it.
 */
public final class Clipboard {
    /**
     * How long to give the command to fail before assuming it is holding the selection.
     *
     * <p>
     * Both outcomes are decided in about 25 milliseconds in practice -- a working {@code wl-copy} forks and exits, and
     * one with no compositor to talk to exits non-zero -- so this is roughly twenty times the headroom either needs. It
     * was five seconds, which is only reachable by a command that neither forks nor fails, and that is exactly the case
     * where waiting is worst: {@code /copy} runs on the thread drawing the interface, so the whole terminal sat still
     * for five seconds and then reported a success that had not happened.
     */
    private static final long SETTLE_MS = 500;

    private Clipboard() {}

    /** Where a copy went. */
    public enum Copied {
        /** The OS clipboard, through its command. */
        NATIVE,
        /** Handed to the terminal (OSC 52), which puts it on the clipboard of the machine it runs on, if it allows. */
        TERMINAL,
        /** Too large for a terminal to accept, and no native clipboard took it. */
        TOO_LARGE
    }

    /**
     * Encoded size past which a terminal is likely to drop an OSC 52 copy without a word; xterm's default is about
     * 100k, as pi uses.
     */
    static final int OSC52_MAX = 100_000;

    /**
     * Copies {@code text} where the user will paste it. Over SSH or mosh the native command would fill the remote
     * machine's clipboard, which the user cannot reach, so only the terminal is asked; locally the native clipboard is
     * tried first and the terminal is the fallback (no clipboard tool installed, a headless box).
     */
    public static Copied copy(String text, boolean remote, Consumer<String> terminal) {
        if (!remote && copy(text))
            return Copied.NATIVE;
        String sequence = osc52(text);
        if (sequence == null)
            return Copied.TOO_LARGE;
        terminal.accept(sequence);
        return Copied.TERMINAL;
    }

    /** True in a session the user reaches over the network, whose clipboard is not theirs. */
    public static boolean remote(Function<String, String> env) {
        for (String name : new String[] {"SSH_CONNECTION", "SSH_CLIENT", "MOSH_CONNECTION"}) {
            String value = env.apply(name);
            if (value != null && !value.isBlank())
                return true;
        }
        return false;
    }

    /** The OSC 52 sequence that asks the terminal to put {@code text} on its clipboard, or null when too large. */
    static String osc52(String text) {
        String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        return encoded.length() > OSC52_MAX ? null : "\033]52;c;" + encoded + "\007";
    }

    /** Copies {@code text} to the clipboard, returning {@code true} on success. Never throws. */
    public static boolean copy(String text) {
        if (text == null)
            return false;
        for (List<String> cmd : candidates())
            if (Executables.isAvailable(cmd.get(0)) && write(cmd, text))
                return true;
        return false;
    }

    /** Image bytes read from the OS clipboard alongside a normalized MIME type (e.g. {@code image/png}). */
    public record ClipboardImage(byte[] bytes, String mimeType) {
    }

    public static final int MAX_IMAGE_BYTES = 20 * 1024 * 1024;
    private static final long IMAGE_TIMEOUT_MS = 2_000;
    private static final List<String> PREFERRED_IMAGE_MIMES = List.of("image/png", "image/jpeg", "image/webp",
                                    "image/gif");

    /**
     * Reads an image from the OS clipboard using native CLI tools ({@code pngpaste}/{@code osascript} on macOS,
     * {@code wl-paste}/{@code xclip} on Linux, PowerShell on Windows/WSL). Returns empty when unavailable or when no
     * supported image is on the clipboard. Never throws.
     */
    public static Optional<ClipboardImage> readImage() {
        try {
            if (Platform.isMac())
                return readMacImage();
            if (Platform.isWindows())
                return readPowerShellImage(false);
            return readLinuxImage();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static String selectPreferredImageMime(List<String> types) {
        if (types == null || types.isEmpty())
            return null;
        var normalized = types.stream().map(Clipboard::baseMime).filter(s -> !s.isEmpty()).toList();
        for (String preferred : PREFERRED_IMAGE_MIMES) {
            if (normalized.contains(preferred))
                return preferred;
        }
        return null;
    }

    public static String extensionForImageMime(String mimeType) {
        return switch (baseMime(mimeType)) {
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            default -> "png";
        };
    }

    private static String baseMime(String raw) {
        if (raw == null)
            return "";
        int semi = raw.indexOf(';');
        return (semi >= 0 ? raw.substring(0, semi) : raw).strip().toLowerCase(Locale.ROOT);
    }

    private static Optional<ClipboardImage> readMacImage() {
        if (Executables.isAvailable("pngpaste")) {
            byte[] bytes = readCommandBytes(List.of("pngpaste", "-"));
            if (bytes != null && bytes.length > 0)
                return Optional.of(new ClipboardImage(bytes, "image/png"));
        }
        if (!Executables.isAvailable("osascript"))
            return Optional.empty();
        Path tmp = null;
        try {
            tmp = Files.createTempFile("pijota-clip-", ".png");
            String escaped = tmp.toAbsolutePath().toString().replace("\\", "\\\\").replace("\"", "\\\"");
            String script = "set f to open for access POSIX file \"" + escaped
                                            + "\" with write permission\nset eof f to 0\nwrite (the clipboard as «class PNGf») to f\nclose access f";
            byte[] out = readCommandBytes(List.of("osascript", "-e", script));
            if (out == null)
                return Optional.empty();
            return readTempPng(tmp);
        } catch (Exception e) {
            return Optional.empty();
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static Optional<ClipboardImage> readLinuxImage() {
        boolean wayland = isWayland();
        boolean wsl = isWsl();
        if ((wayland || wsl) && Executables.isAvailable("wl-paste")) {
            byte[] list = readCommandBytes(List.of("wl-paste", "--list-types"));
            if (list != null) {
                // Wayland answered; an empty or non-image Wayland clipboard must not fall through to stale X11.
                String mime = selectPreferredImageMime(List.of(new String(list, StandardCharsets.UTF_8).split("\\R")));
                if (mime == null)
                    return Optional.empty();
                byte[] bytes = readCommandBytes(List.of("wl-paste", "--type", mime, "--no-newline"));
                return bytes != null && bytes.length > 0
                                                ? Optional.of(new ClipboardImage(bytes, mime))
                                                : Optional.empty();
            }
        }
        if (Executables.isAvailable("xclip")) {
            byte[] targets = readCommandBytes(List.of("xclip", "-selection", "clipboard", "-t", "TARGETS", "-o"));
            if (targets != null) {
                String mime = selectPreferredImageMime(
                                                List.of(new String(targets, StandardCharsets.UTF_8).split("\\R")));
                if (mime != null) {
                    byte[] bytes = readCommandBytes(List.of("xclip", "-selection", "clipboard", "-t", mime, "-o"));
                    if (bytes != null && bytes.length > 0)
                        return Optional.of(new ClipboardImage(bytes, mime));
                }
            }
        }
        return wsl ? readPowerShellImage(true) : Optional.empty();
    }

    private static Optional<ClipboardImage> readPowerShellImage(boolean wsl) {
        String ps = wsl ? "powershell.exe" : "powershell";
        if (!Executables.isAvailable(ps) || (wsl && !Executables.isAvailable("wslpath")))
            return Optional.empty();
        Path tmp = null;
        try {
            tmp = Files.createTempFile("pijota-clip-", ".png");
            String winPath = tmp.toAbsolutePath().toString();
            if (wsl) {
                byte[] converted = readCommandBytes(List.of("wslpath", "-w", winPath));
                if (converted == null)
                    return Optional.empty();
                winPath = new String(converted, StandardCharsets.UTF_8).strip();
                if (winPath.isEmpty())
                    return Optional.empty();
            }
            String quoted = winPath.replace("'", "''");
            String script = "Add-Type -AssemblyName System.Windows.Forms; Add-Type -AssemblyName System.Drawing; "
                                            + "$img = [System.Windows.Forms.Clipboard]::GetImage(); "
                                            + "if ($img) { $img.Save('" + quoted
                                            + "', [System.Drawing.Imaging.ImageFormat]::Png); Write-Output 'ok' }";
            byte[] out = readCommandBytes(List.of(ps, "-NoProfile", "-Command", script));
            if (out == null || !"ok".equals(new String(out, StandardCharsets.UTF_8).strip()))
                return Optional.empty();
            return readTempPng(tmp);
        } catch (Exception e) {
            return Optional.empty();
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static Optional<ClipboardImage> readTempPng(Path tmp) throws Exception {
        if (!Files.isRegularFile(tmp))
            return Optional.empty();
        long size = Files.size(tmp);
        if (size <= 0 || size > MAX_IMAGE_BYTES)
            return Optional.empty();
        return Optional.of(new ClipboardImage(Files.readAllBytes(tmp), "image/png"));
    }

    private static void deleteQuietly(Path path) {
        if (path != null)
            try {
                Files.deleteIfExists(path);
            } catch (Exception ignored) {}
    }

    private static boolean isWayland() {
        String wd = System.getenv("WAYLAND_DISPLAY");
        if (wd != null && !wd.isBlank())
            return true;
        return "wayland".equalsIgnoreCase(System.getenv("XDG_SESSION_TYPE"));
    }

    private static boolean isWsl() {
        String distro = System.getenv("WSL_DISTRO_NAME");
        String interop = System.getenv("WSL_INTEROP");
        return (distro != null && !distro.isBlank()) || (interop != null && !interop.isBlank());
    }

    private static byte[] readCommandBytes(List<String> cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process proc = p;
            var read = CompletableFuture.supplyAsync(() -> {
                try (var in = proc.getInputStream()) {
                    return in.readNBytes(MAX_IMAGE_BYTES + 1);
                } catch (Exception e) {
                    return null;
                }
            });
            byte[] bytes = read.get(IMAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!proc.waitFor(IMAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly();
                return null;
            }
            if (proc.exitValue() != 0 || bytes == null || bytes.length > MAX_IMAGE_BYTES)
                return null;
            return bytes;
        } catch (Exception e) {
            if (p != null)
                p.destroyForcibly();
            return null;
        }
    }

    private static boolean write(List<String> cmd, String text) {
        try {
            Process p = new ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var stdin = p.getOutputStream()) {
                stdin.write(text.getBytes(StandardCharsets.UTF_8));
            }
            return settled(p);
        } catch (Exception e) {
            return false; // a missing or misbehaving tool must never crash the caller, fall through to the next
        }
    }

    /**
     * Whether the command that has just been handed the text counts as having taken it.
     *
     * <p>
     * {@code pbcopy} and {@code clip} read the text and exit, so their status says it. {@code xclip} and
     * {@code wl-copy} hand the selection to a child and the parent exits, and a build that does not fork stays running
     * to serve the selection itself -- which is also success, and is indistinguishable from a hang. Still running at
     * the deadline is therefore read as success; a command that is going to fail has already exited by then.
     */
    static boolean settled(Process p) throws InterruptedException {
        if (!p.waitFor(SETTLE_MS, TimeUnit.MILLISECONDS))
            return true;
        return p.exitValue() == 0;
    }

    /** The clipboard commands to try, best-first, for this OS. */
    private static List<List<String>> candidates() {
        if (Platform.isMac())
            return List.of(List.of("pbcopy"));
        if (Platform.isWindows())
            return List.of(List.of("clip"));
        // Typed as text: left to guess, KDE's Klipper filed text starting with "def" or "import" as code, and lost it.
        return List.of(List.of("wl-copy", "--type", "text/plain"), List.of("xclip", "-selection", "clipboard"),
                                        List.of("xsel", "--clipboard", "--input"));
    }
}
