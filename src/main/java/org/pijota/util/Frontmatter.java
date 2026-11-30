package org.pijota.util;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code key: value} header of a markdown file -- a skill, a prompt template, an agent -- and the body after it.
 * Deliberately not YAML: one value per line, which is all these files use.
 *
 * <p>
 * One parser for all three. There were three, each with a different idea of where the block ended (the first
 * {@code ---} anywhere, so a description containing one cut the header short), whether quotes come off, and whether a
 * byte-order mark counts: none did, so a file saved with one lost its header and, being a skill, the skill.
 */
public record Frontmatter(Map<String, String> fields, String body) {

    public static Frontmatter parse(String raw) {
        String text = raw.startsWith("﻿") ? raw.substring(1) : raw;
        var fields = new LinkedHashMap<String, String>();
        var lines = text.strip().split("\\R", -1);
        if (lines.length < 2 || !lines[0].strip().equals("---"))
            return new Frontmatter(fields, text.strip());
        int end = 1;
        while (end < lines.length && !lines[end].strip().equals("---"))
            end++;
        if (end == lines.length) // never closed: not a header, and the file is all body
            return new Frontmatter(fields, text.strip());
        for (int i = 1; i < end; i++)
            putField(fields, lines[i]);
        return new Frontmatter(fields, String.join("\n", java.util.Arrays.copyOfRange(lines, end + 1, lines.length))
                                        .strip());
    }

    /**
     * One {@code key: value} line, or nothing when the line is not one. Emptiness is judged before the quotes come off,
     * which keeps {@code key: ""} a deliberate empty value rather than a line that says nothing.
     */
    private static void putField(Map<String, String> into, String line) {
        int colon = line.indexOf(':');
        if (colon <= 0)
            return;
        String key = line.substring(0, colon).trim();
        String value = line.substring(colon + 1).trim();
        if (key.isEmpty() || value.isEmpty())
            return;
        boolean quoted = value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                                        || value.startsWith("'") && value.endsWith("'"));
        into.put(key, quoted ? value.substring(1, value.length() - 1) : value);
    }
}
