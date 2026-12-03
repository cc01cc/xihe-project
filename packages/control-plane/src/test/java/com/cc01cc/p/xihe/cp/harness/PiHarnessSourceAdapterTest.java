package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PiHarnessSourceAdapterTest {

    @TempDir
    Path temp;

    @Test
    void excludesSystemPromptAndReadsUserAssistantAndToolResult() throws Exception {
        Path dir = temp.resolve("sessions/--H--zeogit-one--");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("2026-12-04_18-00-00Z_thread-pi.jsonl"), """
                {"type":"session","version":3,"id":"thread-pi","timestamp":"2026-12-04T00:00:00Z","cwd":"H:\\\\zeogit\\\\one"}
                {"type":"message","timestamp":"2026-12-04T00:00:01Z","message":{"role":"system","sections":{"rules":"AGENTS.md secret context"}}}
                {"type":"message","timestamp":"2026-12-04T00:00:02Z","message":{"role":"user","content":[{"type":"text","text":"hello pi"}]}}
                {"type":"message","timestamp":"2026-12-04T00:00:03Z","message":{"role":"assistant","content":[{"type":"text","text":"world"},{"type":"toolCall","id":"call-1","name":"read"}]}}
                {"type":"message","timestamp":"2026-12-04T00:00:04Z","message":{"role":"toolResult","toolName":"read","content":"ok"}}
                """, StandardCharsets.UTF_8);

        PiHarnessSourceAdapter adapter = new PiHarnessSourceAdapter(temp);
        var descriptors = adapter.listSessions();

        assertEquals(1, descriptors.size());
        assertEquals("thread-pi", descriptors.getFirst().sourceSessionId());
        assertEquals("hello pi", descriptors.getFirst().title());
        assertEquals(3, adapter.preview("thread-pi").eventCount());
        assertEquals(0, adapter.preview("thread-pi").attachmentCount());

        var payload = adapter.read("thread-pi");
        assertEquals(3, payload.events().size());
        assertEquals("user", payload.events().get(0).role());
        assertEquals("assistant", payload.events().get(1).role());
        assertEquals("toolResult", payload.events().get(2).role());
        assertTrue(payload.events().stream()
                .noneMatch(event -> event.contentText().contains("secret context")));
    }

    @Test
    void importsTheRealAdapterThroughTheService() throws Exception {
        Path dir = temp.resolve("sessions/--H--zeogit-one--");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("2026-12-04_18-00-00Z_thread-pi.jsonl"), """
                {"type":"session","version":3,"id":"thread-pi","timestamp":"2026-12-04T00:00:00Z","cwd":"/workspace"}
                {"type":"message","timestamp":"2026-12-04T00:00:02Z","message":{"role":"user","content":"hello pi"}}
                {"type":"message","timestamp":"2026-12-04T00:00:03Z","message":{"role":"assistant","content":[{"type":"text","text":"world"},{"type":"image","mimeType":"image/png"}]}}
                """, StandardCharsets.UTF_8);
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = new HarnessImportService(
                store,
                new PiHarnessSourceAdapter(temp),
                (owner, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));

        HarnessImportService.ImportReport report = service.run("owner", false);

        assertEquals(1, report.imported());
        assertEquals(2, report.eventCount());
        assertEquals(1, report.attachmentCount());
        assertEquals("thread-pi", store.onlySession().sourceSessionId());
    }
}
