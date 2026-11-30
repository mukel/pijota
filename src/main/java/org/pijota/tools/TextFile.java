package org.pijota.tools;

import org.pijota.util.Util;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A text file as the editing tools work on it: its content with LF line endings and no byte-order mark, plus what
 * writing it back has to restore. Models write LF and never a BOM, so both are taken off on the way in and put back on
 * the way out; dropping the BOM silently changed every C# and PowerShell file an edit touched.
 */
record TextFile(String content, boolean bom, String lineEnding) {
    private static final String BOM = "﻿";

    /**
     * Reads {@code path} as UTF-8. Anything else is refused rather than guessed at: rewriting it as UTF-8 would corrupt
     * every byte outside ASCII.
     */
    static TextFile read(Path path) throws IOException {
        String raw;
        try {
            raw = Files.readString(path);
        } catch (MalformedInputException e) {
            throw new IOException(path.getFileName()
                                            + " is not UTF-8 text, and rewriting it as UTF-8 would corrupt it. "
                                            + "Edit it with a tool that keeps its encoding (e.g. sed via bash).", e);
        }
        boolean bom = raw.startsWith(BOM);
        String text = bom ? raw.substring(1) : raw;
        return new TextFile(Util.normalizeToLF(text), bom, Util.detectLineEnding(text));
    }

    /** {@code newContent} (LF line endings) as this file's bytes have it: its line ending, its byte-order mark. */
    String encode(String newContent) {
        return (bom ? BOM : "") + Util.restoreLineEndings(newContent, lineEnding);
    }
}
