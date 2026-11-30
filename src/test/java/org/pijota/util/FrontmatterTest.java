package org.pijota.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrontmatterTest {

    @Test
    void readsTheHeaderAndTheBody() {
        var parsed = Frontmatter.parse("---\nname: myskill\ndescription: does things\n---\n\nskill body here");
        assertEquals("myskill", parsed.fields().get("name"));
        assertEquals("does things", parsed.fields().get("description"));
        assertEquals("skill body here", parsed.body());
    }

    /** No header, an empty file, or an unterminated block leaves everything as the body rather than eating it. */
    @Test
    void aFileWithNoHeaderIsAllBody() {
        assertEquals("just plain text\nno header", Frontmatter.parse("just plain text\nno header").body());
        assertTrue(Frontmatter.parse("just text").fields().isEmpty());
        assertEquals("", Frontmatter.parse("").body());
        assertEquals("--- unterminated", Frontmatter.parse("--- unterminated").body());
        assertEquals("---\nname: x", Frontmatter.parse("---\nname: x").body());
        assertEquals("", Frontmatter.parse("---\n---").body());
    }

    /**
     * {@code key: ""} is an explicitly empty value and is kept; {@code key:} says nothing. Judging emptiness after the
     * quotes come off would make the two indistinguishable.
     */
    @Test
    void anExplicitlyEmptyValueIsNotAMissingOne() {
        assertEquals("", Frontmatter.parse("---\ndescription: \"\"\n---\nbody").fields().get("description"));
        assertFalse(Frontmatter.parse("---\ndescription:\n---\nbody").fields().containsKey("description"));
    }

    @Test
    void quotesComeOff() {
        var parsed = Frontmatter.parse("---\nname: 'review'\nargs: \"a b\"\n---\nthe body\n");
        assertEquals("review", parsed.fields().get("name"));
        assertEquals("a b", parsed.fields().get("args"));
        assertEquals("the body", parsed.body());
    }

    /** Saved with a byte-order mark, a skill lost its header and with it the description that makes it a skill. */
    @Test
    void aByteOrderMarkDoesNotHideTheHeader() {
        var parsed = Frontmatter.parse("﻿---\r\ndescription: reviews code\r\n---\r\nbody");
        assertEquals("reviews code", parsed.fields().get("description"));
        assertEquals("body", parsed.body());
    }

    /** The header ends at a line that is only {@code ---}, not at the first three dashes anywhere. */
    @Test
    void dashesInsideAValueDoNotEndTheHeader() {
        var parsed = Frontmatter.parse("---\ndescription: before --- after\nname: x\n---\nbody");
        assertEquals("before --- after", parsed.fields().get("description"));
        assertEquals("x", parsed.fields().get("name"));
        assertEquals("body", parsed.body());
    }
}
