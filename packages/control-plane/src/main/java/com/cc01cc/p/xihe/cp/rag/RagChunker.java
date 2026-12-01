package com.cc01cc.p.xihe.cp.rag;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic character chunking for CP ingest.
 *
 * <p>The previous Agent implementation used the same sliding-window
 * semantics: discard whitespace-only windows, halve an overlap that is not
 * smaller than the chunk size, and stop after the final window.</p>
 */
public final class RagChunker {

    private RagChunker() {
    }

    public record Chunk(String text, int index, int startChar, int endChar) {
    }

    public static List<Chunk> chunk(String content, int chunkSize, int chunkOverlap) {
        String text = content == null ? "" : content;
        int size = Math.max(1, chunkSize);
        int overlap = Math.max(0, chunkOverlap);
        if (overlap >= size) {
            overlap = size / 2;
        }
        int step = size - overlap;
        List<Chunk> chunks = new ArrayList<>();
        for (int start = 0; start < Math.max(text.length(), 1); start += step) {
            int end = Math.min(start + size, text.length());
            if (start >= text.length()) {
                break;
            }
            String value = text.substring(start, end);
            if (!value.isBlank()) {
                chunks.add(new Chunk(value, chunks.size(), start, end));
            }
            if (end >= text.length()) {
                break;
            }
        }
        return List.copyOf(chunks);
    }
}
