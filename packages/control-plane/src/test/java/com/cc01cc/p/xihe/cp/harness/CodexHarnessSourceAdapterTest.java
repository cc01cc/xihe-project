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

class CodexHarnessSourceAdapterTest {

    @TempDir
    Path temp;

    @Test
    void groupsRolloutsByThreadAndReadsMessagesWithoutFileLevelIds() throws Exception {
        Path dir = temp.resolve("sessions/2026/12/04");
        Files.createDirectories(dir);
        String meta = "{\"type\":\"session_meta\",\"timestamp\":\"2026-12-04T00:00:00Z\","
                + "\"payload\":{\"id\":\"file-a\",\"session_id\":\"thread-1\","
                + "\"cwd\":\"H:\\\\work\"}}";
        String message = "{\"type\":\"response_item\","
                + "\"timestamp\":\"2026-12-04T00:00:01Z\",\"payload\":{"
                + "\"type\":\"message\",\"role\":\"user\",\"content\":["
                + "{\"type\":\"input_text\",\"text\":\"hello\"},"
                + "{\"type\":\"input_image\",\"image_url\":\"data:image/png;base64,AAAA\"}]}}";
        Files.writeString(
                dir.resolve("rollout-a.jsonl"),
                meta + "\n" + message + "\n",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("rollout-b.jsonl"), """
                {"type":"session_meta","timestamp":"2026-12-04T00:01:00Z","payload":{"id":"file-b","session_id":"thread-1","cwd":"H:\\\\work"}}
                {"type":"response_item","timestamp":"2026-12-04T00:01:01Z","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"world"}]}}
                {"type":"event_msg","payload":{"type":"token_count"}}
                """, StandardCharsets.UTF_8);
        Files.writeString(temp.resolve("session_index.jsonl"), """
                {"id":"thread-1","thread_name":"Thread title","updated_at":"2026-12-04T00:01:02Z"}
                """, StandardCharsets.UTF_8);

        CodexHarnessSourceAdapter adapter = new CodexHarnessSourceAdapter(temp);
        var descriptors = adapter.listSessions();

        assertEquals(1, descriptors.size());
        assertEquals("Thread title", descriptors.getFirst().title());
        assertEquals("thread-1", descriptors.getFirst().sourceSessionId());
        assertEquals("H:\\work", descriptors.getFirst().cwdLabel());
        assertEquals(64, descriptors.getFirst().sourceHash().length());
        assertEquals(2, adapter.preview("thread-1").eventCount());
        assertEquals(1, adapter.preview("thread-1").attachmentCount());

        var payload = adapter.read("thread-1");
        assertEquals(2, payload.events().size());
        assertEquals("hello", payload.events().getFirst().contentText());
        assertEquals(1, payload.events().getFirst().attachments().size());
        assertEquals(
                HarnessHistoryStore.AttachmentStatus.METADATA_ONLY,
                payload.events().getFirst().attachments().getFirst().status());
        assertTrue(payload.events().get(1).sourceEventId().isBlank());
    }

    @Test
    void importsTheRealAdapterThroughTheService() throws Exception {
        Path dir = temp.resolve("sessions/2026/12/04");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("rollout-a.jsonl"), """
                {"type":"session_meta","timestamp":"2026-12-04T00:00:00Z","payload":{"id":"file-a","session_id":"thread-1","cwd":"/workspace"}}
                {"type":"response_item","timestamp":"2026-12-04T00:00:01Z","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"hello"}]}}
                """, StandardCharsets.UTF_8);
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = new HarnessImportService(
                store,
                new CodexHarnessSourceAdapter(temp),
                (owner, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));

        HarnessImportService.ImportReport report = service.run("owner", false);

        assertEquals(1, report.imported());
        assertEquals(1, report.eventCount());
        assertEquals("thread-1", store.onlySession().sourceSessionId());
    }
}
