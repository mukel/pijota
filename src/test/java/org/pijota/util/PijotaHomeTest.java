package org.pijota.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

class PijotaHomeTest {

    /**
     * The fallback, and the order of the overrides. Asked of the pure function: the environment cannot be cleared from
     * a test, and the version that read it failed in any build run with PIJOTA_HOME set (every /transcend by someone
     * who sets it).
     */
    @Test
    void defaultDirStaysUnderUserHome() {
        assertEquals(Path.of("/home/u", ".pijota"), PijotaHome.dir(null, null, "/home/u"));
        assertEquals(Path.of("/home/u", ".pijota"), PijotaHome.dir(" ", "", "/home/u"), "blank is unset");
        assertEquals(Path.of("/env/pj"), PijotaHome.dir(null, "/env/pj", "/home/u"));
        assertEquals(Path.of("/prop/pj"), PijotaHome.dir("/prop/pj", "/env/pj", "/home/u"), "the property wins");
    }

    @Test
    void systemPropertyOverridesHome(@TempDir Path tmp) {
        String previous = System.getProperty("pijota.home");
        System.setProperty("pijota.home", tmp.resolve("cfg").toString());
        try {
            assertEquals(tmp.resolve("cfg").toAbsolutePath().normalize(), PijotaHome.dir());
            assertEquals(tmp.resolve("cfg").resolve("sessions").toAbsolutePath().normalize(),
                                            PijotaHome.resolve("sessions"));
        } finally {
            if (previous == null)
                System.clearProperty("pijota.home");
            else
                System.setProperty("pijota.home", previous);
        }
    }

    /**
     * The home holds sessions/ (whole transcripts), history (every prompt typed) and logs/. Only settings.json and
     * auth.json set their own mode, and writing one happened to tighten the directory as a side effect. A user who
     * authenticates by environment variable, which is what the first-run message asks for, writes neither and so kept a
     * world-readable 755 home with all of that inside it.
     */
    @Test
    void ensurePrivateCreatesAnOwnerOnlyHome(@TempDir Path tmp) throws Exception {
        String previous = System.getProperty("pijota.home");
        Path home = tmp.resolve("cfg");
        System.setProperty("pijota.home", home.toString());
        try {
            assertFalse(Files.exists(home), "fixture must start with no home at all");

            assertEquals(home.toAbsolutePath().normalize(), PijotaHome.ensurePrivate());

            assertTrue(Files.isDirectory(home));
            var mode = Files.getPosixFilePermissions(home);
            assertEquals(PosixFilePermissions.fromString("rwx------"), mode,
                                            "another user must not be able to traverse into it: "
                                                                            + PosixFilePermissions.toString(mode));
        } finally {
            if (previous == null)
                System.clearProperty("pijota.home");
            else
                System.setProperty("pijota.home", previous);
        }
    }

    /** Called on every start, so it must be safe on a home that already exists and must not widen a tighter mode. */
    @Test
    void ensurePrivateIsIdempotent(@TempDir Path tmp) throws Exception {
        String previous = System.getProperty("pijota.home");
        Path home = tmp.resolve("cfg");
        System.setProperty("pijota.home", home.toString());
        try {
            PijotaHome.ensurePrivate();
            Files.writeString(home.resolve("marker"), "keep me");

            PijotaHome.ensurePrivate();

            assertEquals("keep me", Files.readString(home.resolve("marker")), "an existing home must not be replaced");
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(home));
        } finally {
            if (previous == null)
                System.clearProperty("pijota.home");
            else
                System.setProperty("pijota.home", previous);
        }
    }
}
