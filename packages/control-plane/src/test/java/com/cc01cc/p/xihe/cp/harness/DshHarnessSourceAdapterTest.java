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
import static org.junit.jupiter.api.Assertions.assertFalse;

class DshHarnessSourceAdapterTest {

    @TempDir
    Path temp;

    @Test
    void readsMultiFrameSessionAndFiltersInjectedContext() throws Throwable {
        Path session = temp.resolve("sessions/--H-test--/abc-123");
        Path file = session.resolve("session.v4.jsonl.zstd");
        HarnessZstdFixture.write(file,
                "{\"type\":\"session\",\"id\":\"abc-123\","
                        + "\"createdAt\":1000,\"cwd\":\"H:/work\"}",
                "{\"type\":\"session/title\",\"seq\":0,\"time\":1000,"
                        + "\"data\":{\"title\":\"DSH title\"}}",
                "{\"type\":\"user/message\",\"seq\":1,\"time\":1001,"
                        + "\"data\":{\"source\":{\"kind\":\"user\"},"
                        + "\"content\":[{\"type\":\"text\",\"text\":\"hello dsh\"}]}}",
                "{\"type\":\"user/message\",\"seq\":2,\"time\":1002,"
                        + "\"data\":{\"source\":{\"kind\":\"agent-instructions\"},"
                        + "\"content\":[{\"type\":\"text\",\"text\":\"SECRET AGENTS\"}]}}",
                "{\"type\":\"assistant/message\",\"seq\":3,\"time\":1003,"
                        + "\"data\":{\"message\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"world dsh\"}]}}}",
                "{\"type\":\"tool/call\",\"seq\":4,\"time\":1004,"
                        + "\"data\":{\"callId\":\"call-1\",\"name\":\"read\"}}",
                "{\"type\":\"tool/result\",\"seq\":5,\"time\":1005,"
                        + "\"data\":{\"message\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"tool output\"}]}}}");
        Path projection = temp.resolve(
                "storages/session_projcache/sessions/abc-123.json");
        Files.createDirectories(projection.getParent());
        Files.writeString(projection,
                "{\"record\":{\"rows\":{\"title\":{\"val\":\"DSH title\"}}}}",
                StandardCharsets.UTF_8);

        DshHarnessSourceAdapter adapter = new DshHarnessSourceAdapter(temp);
        var sessions = adapter.listSessions();
        assertEquals(1, sessions.size());
        assertEquals("abc-123", sessions.getFirst().sourceSessionId());
        assertEquals("DSH title", sessions.getFirst().title());
        assertEquals("H:/work", sessions.getFirst().cwdLabel());
        assertEquals(4, adapter.preview("abc-123").eventCount());

        var payload = adapter.read("abc-123");
        assertEquals(4, payload.events().size());
        assertEquals("hello dsh", payload.events().get(0).contentText());
        assertEquals("world dsh", payload.events().get(1).contentText());
        assertEquals("tool_call", payload.events().get(2).eventType());
        assertEquals("tool output", payload.events().get(3).contentText());
        assertFalse(payload.events().stream()
                .anyMatch(event -> event.contentText().contains("SECRET AGENTS")));
    }

    @Test
    void importsThroughTheService() throws Throwable {
        Path session = temp.resolve("sessions/--H-test--/abc-123");
        Path file = session.resolve("session.v4.jsonl.zstd");
        HarnessZstdFixture.write(file,
                "{\"type\":\"session\",\"id\":\"abc-123\","
                        + "\"createdAt\":1000,\"cwd\":\"H:/work\"}",
                "{\"type\":\"user/message\",\"seq\":1,\"time\":1001,"
                        + "\"data\":{\"source\":{\"kind\":\"user\"},"
                        + "\"content\":[{\"type\":\"text\",\"text\":\"hello dsh\"}]}}",
                "{\"type\":\"assistant/message\",\"seq\":2,\"time\":1002,"
                        + "\"data\":{\"message\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"world dsh\"}]}}}");
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        var direct = new DshHarnessSourceAdapter(temp).read("abc-123");
        assertEquals(2, direct.events().size(), direct.events().toString());
        HarnessImportService service = new HarnessImportService(
                store,
                new DshHarnessSourceAdapter(temp),
                (principal, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));

        HarnessImportService.ImportReport report = service.run("owner", false);

        assertEquals(1, report.imported());
        assertEquals(2, report.eventCount());
        assertEquals("abc-123", store.onlySession().sourceSessionId());
    }
}
