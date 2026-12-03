package org.pijota.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PlatformTest {

    @Test
    void osChecksAreMutuallyExclusive() {
        assertFalse(Platform.isWindows() && Platform.isMac(), "a host is not both Windows and macOS");
    }

    @Test
    void defaultShellMatchesOs() {
        String shell = Platform.defaultShell();
        assertNotNull(shell);
        assertFalse(shell.isBlank());
        // Windows: Git Bash, or bash for PATH to find (never an absolute Unix path that does not exist there); Unix:
        // an absolute POSIX shell.
        if (Platform.isWindows())
            assertTrue(shell.toLowerCase().matches(".*bash(\\.exe)?"), shell);
        else
            assertTrue(shell.startsWith("/"), "Unix default shell should be an absolute path: " + shell);
    }

    @Test
    void shellCommandFlagMatchesShell() {
        if (Platform.isWindows()) {
            assertEquals("-lc", Platform.shellCommandFlag("bash"));
            assertEquals("-lc", Platform.shellCommandFlag("C:\\Program Files\\Git\\bin\\bash.exe"));
        } else {
            assertEquals("-c", Platform.shellCommandFlag("/bin/bash"));
        }
    }

    @Test
    void javaBinaryUsesCurrentJavaHome() {
        var java = Platform.javaBinary();
        assertEquals(java.getParent().getParent().toString(), System.getProperty("java.home"));
        assertTrue(java.getFileName().toString().equals("java") || java.getFileName().toString().equals("java.exe"));
    }

    /**
     * {@code $SHELL} is the bash tool's shell only when it reads POSIX syntax and can be started: a fish login ran the
     * model's bash in fish, and Git Bash's {@code /usr/bin/bash} is a path Windows cannot start.
     */
    @Test
    void aLoginShellIsUsedOnlyWhenItIsAPosixShellThatExists(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
                                    throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(Platform.isWindows(), "executable bits are POSIX");
        var fish = java.nio.file.Files.createFile(dir.resolve("fish"));
        var zsh = java.nio.file.Files.createFile(dir.resolve("zsh"));
        for (var shell : java.util.List.of(fish, zsh))
            java.nio.file.Files.setPosixFilePermissions(shell,
                                            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));

        assertEquals(zsh.toString(), Platform.shellFor(zsh.toString()));
        assertEquals(Platform.defaultShell(), Platform.shellFor(fish.toString()), "fish does not read bash");
        assertEquals(Platform.defaultShell(), Platform.shellFor(dir.resolve("bash").toString()), "not there");
        assertEquals(Platform.defaultShell(), Platform.shellFor(null));
        assertTrue(java.nio.file.Files.isExecutable(java.nio.file.Path.of(Platform.defaultShell())),
                                        "the fallback is a shell that exists: " + Platform.defaultShell());
    }

    @Test
    void aSlashIsAPathSeparatorEverywhere() {
        assertTrue(Platform.hasPathSeparator("src/Main.java"));
        assertFalse(Platform.hasPathSeparator("Main.java"));
        assertEquals(Platform.isWindows(), Platform.hasPathSeparator("C:\\Users\\me\\shot.png"),
                                        "a backslash separates only where it is the separator");
    }
}
