package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEventChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Splits bounded event text and materializes chunk rows without splitting surrogates. */
final class HarnessEventChunks {

    private HarnessEventChunks() {
    }

    static List<HarnessEventChunk> rows(UUID eventId, String content) {
        List<String> chunks = split(content);
        List<HarnessEventChunk> rows = new ArrayList<>();
        for (int chunkNo = 0; chunkNo < chunks.size(); chunkNo++) {
            rows.add(new HarnessEventChunk(
                    UUID.randomUUID(), eventId, chunkNo, chunks.get(chunkNo)));
        }
        return List.copyOf(rows);
    }

    static List<String> split(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> chunks = new ArrayList<>();
        int offset = 0;
        while (offset < content.length()) {
            int end = Math.min(
                    content.length(), offset + HarnessImportService.CHUNK_CHARS);
            if (end < content.length()
                    && end > offset
                    && Character.isHighSurrogate(content.charAt(end - 1))
                    && Character.isLowSurrogate(content.charAt(end))) {
                end--;
            }
            chunks.add(content.substring(offset, end));
            offset = end;
        }
        return List.copyOf(chunks);
    }
}
