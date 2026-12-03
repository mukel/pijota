package org.pijota.util;

import java.io.File;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** Runtime environment checks. */
public final class Platform {
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);

    private Platform() {}

    /**
     * Whether this process is a GraalVM native image (vs. running on the JVM). The marker property is set only inside a
     * native image. Used to gate JVM-only features such as transcendence (which rebuilds via Maven and respawns a jar).
     */
    public static boolean isNativeImage() {
        return System.getProperty("org.graalvm.nativeimage.imagecode") != null;
    }

    public static boolean isWindows() {
        return OS.contains("win");
    }

    /**
     * Whether {@code s} has a path separator: {@code /} everywhere, and {@code \\} where it is one (Windows). Asked to
     * tell a path from a word; a Windows path such as {@code C:\\Users\\me\\shot.png} has no {@code /} at all.
     */
    public static boolean hasPathSeparator(String s) {
        return s.indexOf('/') >= 0 || s.indexOf(File.separatorChar) >= 0;
    }

    public static boolean isMac() {
        return OS.contains("mac") || OS.contains("darwin");
    }

    /** Shells that read POSIX {@code sh} syntax, which is what the model writes for the bash tool. */
    private static final Set<String> POSIX_SHELLS = Set.of("bash", "zsh", "sh", "dash", "ksh", "mksh", "ash", "yash",
                                    "busybox");

    /**
     * The shell commands run in when {@code shell_path} is not set: {@code login} (the {@code $SHELL} value) when it is
     * a POSIX shell this process can start, else {@link #defaultShell}. A fish or nushell login ran the model's bash in
     * a shell that does not read it, and Git Bash's {@code SHELL=/usr/bin/bash} is an MSYS path Windows cannot start.
     */
    public static String shellFor(String login) {
        Path found = login == null || login.isBlank() ? null : Executables.find(login);
        if (found != null) {
            String name = found.getFileName().toString().toLowerCase(Locale.ROOT).replaceFirst("\\.exe$", "");
            if (POSIX_SHELLS.contains(name))
                return login;
        }
        return defaultShell();
    }

    /**
     * The shell when nothing names a usable one. On Unix, {@code bash} from {@code PATH} (NixOS and Alpine have no
     * {@code /bin/bash}), else {@code /bin/sh}. On Windows, Git Bash: pijota's shell tooling is bash-centric and
     * {@code cmd.exe} is no substitute, and the {@code bash.exe} in System32 is WSL's launcher, which runs commands in
     * another filesystem. Always overridable via the {@code shell_path} setting.
     */
    public static String defaultShell() {
        if (!isWindows()) {
            Path bash = Executables.find("bash");
            return bash != null ? bash.toString() : "/bin/sh";
        }
        for (String root : new String[] {System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"),
                System.getenv("LOCALAPPDATA") == null ? null : System.getenv("LOCALAPPDATA") + "\\Programs"}) {
            Path gitBash = root == null ? null : Executables.find(root + "\\Git\\bin\\bash.exe");
            if (gitBash != null)
                return gitBash.toString();
        }
        Path bash = Executables.find("bash");
        boolean wsl = bash != null && bash.toString().toLowerCase(Locale.ROOT).contains("\\system32\\");
        return bash != null && !wsl ? bash.toString() : "bash";
    }

    /** The editor to open when nothing else says which; beside {@link #defaultShell} for the same reason. */
    public static String defaultEditor() {
        return isWindows() ? "notepad" : "vi";
    }

    public static Path javaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
    }

    /** Shell flag for running a command string. */
    public static String shellCommandFlag(String shellPath) {
        String shell = shellPath != null ? shellPath.toLowerCase(Locale.ROOT) : "";
        return isWindows() && (shell.endsWith("bash") || shell.endsWith("bash.exe")) ? "-lc" : "-c";
    }
}
