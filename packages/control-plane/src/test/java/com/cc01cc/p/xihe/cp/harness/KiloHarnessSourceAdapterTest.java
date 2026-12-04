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

class KiloHarnessSourceAdapterTest {

    @TempDir
    Path temp;

    @Test
    void readsTextToolAndMaterializesDataUrlAttachment() throws Exception {
        Path db = temp.resolve("kilo.db");
        HarnessSqliteFixture.create(db,
                "CREATE TABLE session (id TEXT PRIMARY KEY, title TEXT, directory TEXT,"
                        + " time_created INTEGER, time_updated INTEGER)",
                "CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT,"
                        + " time_created INTEGER, data TEXT)",
                "CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, data TEXT)",
                "INSERT INTO session VALUES ('s1','Kilo title','H:/work',1000,2000)",
                "INSERT INTO message VALUES ('m1','s1',1000,'{\"role\":\"user\"}')",
                "INSERT INTO part VALUES ('p1','m1',"
                        + "'{\"type\":\"text\",\"text\":\"hello kilo\"}')",
                "INSERT INTO part VALUES ('p2','m1',"
                        + "'{\"type\":\"tool\",\"tool\":\"read\","
                        + "\"state\":{\"status\":\"completed\"}}')",
                "INSERT INTO part VALUES ('p3','m1',"
                        + "'{\"type\":\"file\",\"filename\":\"pic.png\","
                        + "\"mime\":\"image/png\","
                        + "\"url\":\"data:image/png;base64,AAAA\"}')",
                "INSERT INTO part VALUES ('p4','m1',"
                        + "'{\"type\":\"text\",\"text\":\"injected\","
                        + "\"synthetic\":true}')");

        KiloHarnessSourceAdapter adapter = new KiloHarnessSourceAdapter(db);
        var sessions = adapter.listSessions();
        assertEquals(1, sessions.size());
        assertEquals("s1", sessions.getFirst().sourceSessionId());
        assertEquals("H:/work", sessions.getFirst().cwdLabel());
        assertEquals(3, adapter.preview("s1").eventCount());
        assertEquals(1, adapter.preview("s1").attachmentCount());

        var payload = adapter.read("s1");
        assertEquals(3, payload.events().size());
        assertEquals("hello kilo", payload.events().get(0).contentText());
        assertEquals("tool_call", payload.events().get(1).eventType());
        assertEquals(AttachmentStatus.METADATA_ONLY,
                payload.events().get(2).attachments().getFirst().status());
        assertTrue(adapter.read("s1").events().stream()
                .noneMatch(event -> event.contentText().contains("injected")));

        var content = adapter.openAttachment(
                payload.events().get(2).attachments().getFirst()).orElseThrow();
        assertArrayEquals(new byte[3], content.stream().readAllBytes());
    }

    @Test
    void importsThroughTheServiceAndMaterializesBytes() throws Exception {
        Path db = temp.resolve("kilo.db");
        HarnessSqliteFixture.create(db,
                "CREATE TABLE session (id TEXT PRIMARY KEY, title TEXT, directory TEXT,"
                        + " time_created INTEGER, time_updated INTEGER)",
                "CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT,"
                        + " time_created INTEGER, data TEXT)",
                "CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, data TEXT)",
                "INSERT INTO session VALUES ('s1','Kilo title','H:/work',1000,2000)",
                "INSERT INTO message VALUES ('m1','s1',1000,'{\"role\":\"user\"}')",
                "INSERT INTO part VALUES ('p1','m1',"
                        + "'{\"type\":\"text\",\"text\":\"hello kilo\"}')",
                "INSERT INTO part VALUES ('p2','m1',"
                        + "'{\"type\":\"file\",\"filename\":\"pic.png\","
                        + "\"mime\":\"image/png\","
                        + "\"url\":\"data:image/png;base64,AAAA\"}')");

        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        RecordingMaterializer materializer = new RecordingMaterializer();
        UUID owner = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        HarnessImportService service = new HarnessImportService(
                store,
                new KiloHarnessSourceAdapter(db),
                (principal, kind) -> {
                },
                event -> {
                },
                materializer,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));

        HarnessImportService.ImportReport report =
                service.run(owner.toString(), workspace, false);

        assertEquals(1, report.imported());
        assertEquals(1, report.attachmentCount());
        assertArrayEquals(new byte[3], materializer.bytes);
        assertEquals("pic.png", materializer.filename);
        var link = store.allAttachmentLinks().getFirst();
        assertEquals(AttachmentStatus.MATERIALIZED, link.status());
        assertEquals(materializer.fileId, link.fileId());
    }

    @Test
    void mimoUsesTheSameSchemaWithItsOwnIdentity() throws Exception {
        Path db = temp.resolve("mimocode.db");
        HarnessSqliteFixture.create(db,
                "CREATE TABLE session (id TEXT PRIMARY KEY, title TEXT, directory TEXT,"
                        + " time_created INTEGER, time_updated INTEGER)",
                "CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT,"
                        + " time_created INTEGER, data TEXT)",
                "CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, data TEXT)",
                "INSERT INTO session VALUES ('s1','MiMo session','H:/work',1000,2000)",
                "INSERT INTO message VALUES ('m1','s1',1000,'{\"role\":\"user\"}')",
                "INSERT INTO part VALUES ('p1','m1',"
                        + "'{\"type\":\"text\",\"text\":\"hello mimo\"}')");
        MiMoHarnessSourceAdapter adapter = new MiMoHarnessSourceAdapter(db);
        assertEquals("mimo", adapter.sourceKind());
        assertEquals(1, adapter.listSessions().size());
        assertEquals(1, adapter.preview("s1").eventCount());

        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = new HarnessImportService(
                store,
                adapter,
                (principal, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        HarnessImportService.ImportReport report =
                service.run(UUID.randomUUID().toString(), UUID.randomUUID(), false);

        assertEquals(1, report.imported());
        assertEquals(1, report.eventCount());
        assertEquals("MiMo session", store.onlySession().title());
    }

    private static final class RecordingMaterializer
            implements HarnessAttachmentMaterializer {
        private final UUID fileId = UUID.randomUUID();
        private byte[] bytes;
        private String filename;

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
            this.filename = filename;
            return fileId;
        }
    }
}
