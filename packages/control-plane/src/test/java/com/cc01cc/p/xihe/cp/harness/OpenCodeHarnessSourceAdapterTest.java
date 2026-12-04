package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenCodeHarnessSourceAdapterTest {

    @TempDir
    Path temp;

    @Test
    void readsUserAssistantToolAndMaterializesFiles() throws Exception {
        Path db = temp.resolve("opencode.db");
        createFixture(db);
        OpenCodeHarnessSourceAdapter adapter = new OpenCodeHarnessSourceAdapter(db);

        assertEquals(1, adapter.listSessions().size());
        assertEquals("OpenCode title", adapter.listSessions().getFirst().title());
        assertEquals(2, adapter.preview("ses_1").eventCount());
        assertEquals(1, adapter.preview("ses_1").attachmentCount());

        var payload = adapter.read("ses_1");
        assertEquals(3, payload.events().size());
        assertEquals("hello opencode", payload.events().get(0).contentText());
        assertEquals("world", payload.events().get(1).contentText());
        assertEquals("tool_call", payload.events().get(2).eventType());
        assertTrue(payload.events().stream()
                .noneMatch(event -> event.contentText().contains("injected")));
        assertEquals(AttachmentStatus.METADATA_ONLY,
                payload.events().get(0).attachments().getFirst().status());

        var content = adapter.openAttachment(
                payload.events().get(0).attachments().getFirst()).orElseThrow();
        assertArrayEquals(new byte[3], content.stream().readAllBytes());
    }

    @Test
    void importsAndMaterializesThroughTheService() throws Exception {
        Path db = temp.resolve("opencode.db");
        createFixture(db);
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        RecordingMaterializer materializer = new RecordingMaterializer();
        UUID owner = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        HarnessImportService service = new HarnessImportService(
                store,
                new OpenCodeHarnessSourceAdapter(db),
                (principal, kind) -> {
                },
                event -> {
                },
                materializer,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));

        HarnessImportService.ImportReport report =
                service.run(owner.toString(), workspace, false);

        assertEquals(1, report.imported());
        assertEquals(3, report.eventCount());
        assertEquals(1, report.attachmentCount());
        assertArrayEquals(new byte[3], materializer.bytes);
        assertEquals(AttachmentStatus.MATERIALIZED,
                store.allAttachmentLinks().getFirst().status());
        assertEquals(materializer.fileId,
                store.allAttachmentLinks().getFirst().fileId());
    }

    private static void createFixture(Path db) throws Exception {
        HarnessSqliteFixture.create(db,
                "CREATE TABLE session_v2 (id TEXT PRIMARY KEY, title TEXT, directory TEXT,"
                        + " time_created INTEGER, time_updated INTEGER)",
                "CREATE TABLE session_message (id TEXT PRIMARY KEY, session_id TEXT,"
                        + " type TEXT, seq INTEGER, time_created INTEGER,"
                        + " time_updated INTEGER, data TEXT)",
                "INSERT INTO session_v2 VALUES ('ses_1','OpenCode title','H:/work',1000,2000)",
                "INSERT INTO session_message VALUES ('msg_1','ses_1','user',1,1000,1000,"
                        + "'{\"time\":{\"created\":1000},\"text\":\"hello opencode\","
                        + "\"files\":[{\"filename\":\"pic.png\",\"mime\":\"image/png\","
                        + "\"data\":\"AAAA\"}]}')",
                "INSERT INTO session_message VALUES ('msg_2','ses_1','assistant',2,1001,1003,"
                        + "'{\"time\":{\"created\":1001},\"content\":["
                        + "{\"type\":\"text\",\"text\":\"world\"},"
                        + "{\"type\":\"tool\",\"name\":\"read\","
                        + "\"state\":{\"status\":\"completed\"}}]}')",
                "INSERT INTO session_message VALUES ('msg_3','ses_1','synthetic',3,1004,1004,"
                        + "'{\"text\":\"injected\"}')");
    }

    private static final class RecordingMaterializer
            implements HarnessAttachmentMaterializer {
        private final UUID fileId = UUID.randomUUID();
        private byte[] bytes;

        @Override
        public UUID materialize(
                UUID workspaceId,
                UUID ownerUserId,
                String filename,
                String mimeType,
                long sizeBytes,
                InputStream content) {
            try {
                this.bytes = content.readAllBytes();
            } catch (java.io.IOException error) {
                throw new IllegalStateException(error);
            }
            return fileId;
        }
    }
}
