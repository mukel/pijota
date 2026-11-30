package org.pijota.tools;

import org.pijota.util.PijotaHome;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ToolOutputStoreTest {
    @Test
    void boundLeavesSmallOutputInline() throws Exception {
        var stored = ToolOutputStore.bound("short", 100, "test-");

        assertEquals("short", stored.text());
        assertTrue(stored.details().isEmpty());
    }

    @Test
    void boundStoresLargeOutputAndReturnsPreview() throws Exception {
        String text = "abcdef\n".repeat(1000);

        var stored = ToolOutputStore.bound(text, 200, "test-");

        assertNotEquals(text, stored.text());
        assertTrue(stored.text().contains("truncated"));
        assertEquals(true, stored.details().get("truncated"));
        Path path = Path.of((String) stored.details().get("outputPath"));
        assertEquals(text, Files.readString(path));
        assertTrue(path.startsWith(PijotaHome.dir()), path + " should sit under " + PijotaHome.dir());
        assertTrue(path.toString().contains("tool-output"));
    }

    /** A full disk or a read-only home costs the saved copy, not the tool call: the excerpt still comes back. */
    @Test
    void boundStillAnswersWhenTheFullTextCannotBeSaved() throws Exception {
        Path blocker = Files.createTempFile("pijota-home-", ".file"); // a file where the home directory should be
        String previous = System.getProperty("pijota.home");
        System.setProperty("pijota.home", blocker.toString());
        try {
            var stored = ToolOutputStore.bound("abcdef\n".repeat(1000), 200, "test-");

            assertTrue(stored.text().contains("truncated"), stored.text());
            assertEquals(true, stored.details().get("truncated"));
            assertNull(stored.details().get("outputPath"));
        } finally {
            if (previous == null)
                System.clearProperty("pijota.home");
            else
                System.setProperty("pijota.home", previous);
            Files.deleteIfExists(blocker);
        }
    }
}
