package org.pijota.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.pijota.testkit.ToolRunner.run;

class LsToolTest {
    @TempDir
    Path tempDir;

    @Test
    void listsDirectoryContents() throws Exception {
        Files.createFile(tempDir.resolve("a.txt"));
        Files.createFile(tempDir.resolve("b.txt"));
        Files.createDirectory(tempDir.resolve("sub"));

        var result = run(new LsTool(), Map.of("path", tempDir.toString()), tempDir.toString());

        assertFalse(result.isError());
        assertTrue(result.content().contains("a.txt"));
        assertTrue(result.content().contains("b.txt"));
        assertTrue(result.content().contains("sub/"));
    }

    @Test
    void reportsNonDirectoryAsError() throws Exception {
        var file = tempDir.resolve("file.txt");
        Files.writeString(file, "data");

        var result = run(new LsTool(), Map.of("path", file.toString()), tempDir.toString());

        assertTrue(result.isError());
        assertTrue(result.content().contains("Not a directory"));
    }

    @Test
    void emptyDirectoryReportsEmpty() throws Exception {
        var result = run(new LsTool(), Map.of("path", tempDir.toString()), tempDir.toString());

        assertFalse(result.isError());
        assertTrue(result.content().contains("empty"));
    }

    /** The first N in name order, and a word that there are more; it used to be an arbitrary N passed off as all. */
    @Test
    void aCutListingIsTheFirstEntriesByNameAndSaysSo(@TempDir Path dir) throws Exception {
        for (String name : List.of("d", "b", "a", "c"))
            Files.createFile(dir.resolve(name));

        var result = run(new LsTool(), Map.of("path", dir.toString(), "limit", 2), dir.toString());

        assertTrue(result.content().startsWith("a\nb\n"), result.content());
        assertTrue(result.content().contains("2 entries limit reached"), result.content());
        assertEquals(2, result.details().get("count"));
    }
}
