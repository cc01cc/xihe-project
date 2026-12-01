package com.cc01cc.p.xihe.cp.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagChunkerTest {

    @Test
    void slidingWindowMatchesTheFrozenContract() {
        List<RagChunker.Chunk> chunks = RagChunker.chunk("abcdefghij", 5, 2);

        assertEquals(List.of("abcde", "defgh", "ghij"),
                chunks.stream().map(RagChunker.Chunk::text).toList());
        assertEquals(List.of(0, 3, 6),
                chunks.stream().map(RagChunker.Chunk::startChar).toList());
    }

    @Test
    void overlapAtOrAboveSizeIsHalvedAndBlankWindowsAreSkipped() {
        List<RagChunker.Chunk> chunks = RagChunker.chunk("     a     ", 4, 9);

        assertTrue(chunks.stream().noneMatch(chunk -> chunk.text().isBlank()));
        assertTrue(chunks.stream().anyMatch(chunk -> chunk.text().contains("a")));
    }

    @Test
    void emptyInputProducesNoChunks() {
        assertTrue(RagChunker.chunk("", 1000, 200).isEmpty());
    }
}
