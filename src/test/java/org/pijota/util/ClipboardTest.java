package org.pijota.util;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class ClipboardTest {

    @Test
    void nullTextReturnsFalse() {
        assertFalse(Clipboard.copy(null));
    }

    @Test
    void copyNeverThrowsRegardlessOfEnvironment() {
        // Success depends on whether a clipboard tool is installed, but the contract is that it degrades to a boolean
        // and never propagates an exception (or an Error, as the old AWT path could in a native image).
        assertDoesNotThrow(() -> Clipboard.copy("pijota clipboard test"));
    }

    /** A command that read the text and exited cleanly took it. */
    @Test
    void aCommandThatExitsCleanlyCountsAsSuccess() throws Exception {
        assertTrue(Clipboard.settled(new ProcessBuilder("true").start()));
    }

    /** One that exited complaining did not, however quickly it did so. */
    @Test
    void aCommandThatExitsNonZeroCountsAsFailure() throws Exception {
        assertFalse(Clipboard.settled(new ProcessBuilder("false").start()));
    }

    /**
     * A command still running at the deadline is holding the selection, which is what xclip does when it is built not
     * to fork. It is indistinguishable from a hang, so it is read as success -- but it must be read quickly.
     *
     * <p>
     * The bound is the point: {@code /copy} runs on the thread drawing the interface, and this used to wait five
     * seconds before answering, so the terminal sat still for five seconds and then reported a success that had not
     * happened. Two seconds is loose enough not to flake on a loaded machine and still an order below the old wait.
     */
    @Test
    void aCommandStillRunningIsAnsweredQuicklyRatherThanWaitedOut() throws Exception {
        var process = new ProcessBuilder("sleep", "30").start();
        try {
            long start = System.nanoTime();
            boolean result = Clipboard.settled(process);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertTrue(result, "a command holding the selection is a successful copy");
            assertTrue(elapsedMs < 2000, () -> "answering took " + elapsedMs + "ms, which the interface waits out");
        } finally {
            process.destroyForcibly();
        }
    }

    /**
     * Over SSH the native command fills the remote machine's clipboard, which the user cannot paste from: the copy goes
     * to the terminal instead, as OSC 52 carrying the text in base64, and the native command is never tried.
     */
    @Test
    void aRemoteCopyGoesToTheTerminal() {
        var sent = new ArrayList<String>();

        assertEquals(Clipboard.Copied.TERMINAL, Clipboard.copy("héllo\nworld", true, sent::add));

        assertEquals(1, sent.size());
        String seq = sent.getFirst();
        assertTrue(seq.startsWith("\033]52;c;") && seq.endsWith("\007"), seq);
        String payload = seq.substring("\033]52;c;".length(), seq.length() - 1);
        assertEquals("héllo\nworld", new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8));
    }

    /** A terminal drops an oversized OSC 52 without a word, so it is not sent, and the caller can say so. */
    @Test
    void tooLargeForTheTerminalIsSaidRatherThanSent() {
        var sent = new ArrayList<String>();
        assertEquals(Clipboard.Copied.TOO_LARGE, Clipboard.copy("x".repeat(Clipboard.OSC52_MAX), true, sent::add));
        assertTrue(sent.isEmpty());
    }

    @Test
    void sshOrMoshMeansRemote() {
        assertFalse(Clipboard.remote(name -> null));
        assertTrue(Clipboard.remote(Map.of("SSH_CONNECTION", "10.0.0.2 50022 10.0.0.1 22")::get));
        assertTrue(Clipboard.remote(Map.of("SSH_CLIENT", "10.0.0.2 50022 22")::get));
        assertTrue(Clipboard.remote(Map.of("MOSH_CONNECTION", "1")::get));
        assertFalse(Clipboard.remote(Map.of("SSH_CONNECTION", " ")::get));
    }

    @Test
    void selectsPreferredImageMimeAndExtension() {
        assertEquals("image/png", Clipboard.selectPreferredImageMime(
                                        java.util.List.of("text/plain", "image/jpeg;q=0.9", "image/png")));
        assertEquals("image/webp", Clipboard.selectPreferredImageMime(java.util.List.of("IMAGE/WEBP; charset=binary")));
        assertNull(Clipboard.selectPreferredImageMime(java.util.List.of("text/plain", "text/html")));
        assertNull(Clipboard.selectPreferredImageMime(java.util.List.of()));

        assertEquals("png", Clipboard.extensionForImageMime("image/png"));
        assertEquals("jpg", Clipboard.extensionForImageMime("image/jpeg"));
        assertEquals("webp", Clipboard.extensionForImageMime("image/webp"));
        assertEquals("gif", Clipboard.extensionForImageMime("image/gif"));
    }
}
