package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1931 requirement 4: the system slot carries a bounded summary, and the wire keys stay
 * compatible with the Agent renderer.
 *
 * <p>{@code packages/agent/src/xihe_agent/context/agent_memory.py} reads {@code content} and
 * derives its idempotent budget-pool key from that string's hash. Renaming the field or widening it
 * back to the raw body would either break the renderer or silently spend the whole memory budget
 * on one stored row.</p>
 */
class AgentMemoryInjectionEntryTest {

    @Test
    void oversizedContentIsAClearlyMarkedSummary() {
        String raw = "detail ".repeat(200);

        Map<String, Object> entry = AgentMemoryInjectionService.entry(
                memory(raw), AgentMemoryInjectionService.summarize(raw),
                AgentMemoryInjectionService.estimateTokens(
                        AgentMemoryInjectionService.summarize(raw).content()),
                List.of());

        assertEquals(AgentMemoryInjectionService.MAX_INJECTED_CONTENT_CHARS,
                ((String) entry.get("content")).length());
        assertTrue(((String) entry.get("content")).endsWith("…"));
        assertEquals(true, entry.get("contentTruncated"));
        assertEquals(raw.codePointCount(0, raw.length()), entry.get("contentLength"));
        assertEquals(256, entry.get("tokens"));
        assertFalse(((String) entry.get("content")).contains(raw),
                "the raw body must not reach the slot");
    }

    @Test
    void shortContentKeepsTheExactBodyAndTheContentKeyName() {
        Map<String, Object> entry = AgentMemoryInjectionService.entry(
                memory("short assertion"), AgentMemoryInjectionService.summarize("short assertion"),
                AgentMemoryInjectionService.estimateTokens("short assertion"), List.of());

        assertEquals("short assertion", entry.get("content"));
        assertEquals(false, entry.get("contentTruncated"));
        assertEquals(15, entry.get("contentLength"));
        assertEquals(List.of("pinned", "updatedAt", "memoryId", "memoryKind", "content",
                        "contentTruncated", "contentLength", "refs", "tokens"),
                List.copyOf(entry.keySet()),
                "field order is part of the snapshot's observable shape");
    }

    @Test
    void refsStayMetadataOnly() {
        Map<String, Object> ref = Map.of("refKind", "file", "refId", "docs/release.md");
        String content = "with provenance";

        Map<String, Object> entry = AgentMemoryInjectionService.entry(
                memory(content), AgentMemoryInjectionService.summarize(content),
                AgentMemoryInjectionService.estimateTokens(content), List.of(ref));

        assertEquals(List.of(ref), entry.get("refs"));
        assertTrue(entry.get("refs") instanceof List<?>,
                "refs stay a metadata list, never a locator or excerpt string");
    }

    private static AgentMemory memory(String content) {
        AgentMemory memory = new AgentMemory();
        memory.setId(UUID.randomUUID());
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setContent(content);
        memory.setContentSha256("0".repeat(64));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test");
        memory.setLifecycleState(AgentMemory.STATE_ACTIVE);
        memory.setUpdatedAt(Instant.now());
        return memory;
    }
}
