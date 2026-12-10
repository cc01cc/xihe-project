package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real importer, PostgreSQL quota reads, and CP file/blob storage for a large attachment. */
class HarnessImportQuotaPostgresTest extends AbstractIntegrationTest {

    private static final long LARGE_ATTACHMENT_BYTES = 2L * 1024 * 1024;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MultiuserUsageService usage;

    @Autowired
    private FileStorageHarnessAttachmentMaterializer materializer;

    @Test
    void largeHarnessAttachmentIsRefusedBeforeFileMaterialization(@TempDir Path tempDir)
            throws Exception {
        UUID owner = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        String sourceId = "quota-" + UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username)"
                        + " VALUES (?, ?, 'x', ?)",
                owner, "harness-quota-" + owner + "@example.test",
                "hq-" + owner.toString().substring(0, 16));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "harness-quota-" + workspace);
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                + " AND domain = 'multiuser-policy'"
                + " AND config_key = 'maxHarnessImportBytesPerUser'");
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', 'multiuser-policy',"
                        + " 'maxHarnessImportBytesPerUser', '1024', 'test', now(), now())",
                UUID.randomUUID());

        Path largeFile = tempDir.resolve("large-attachment.bin");
        Files.write(largeFile, new byte[(int) LARGE_ATTACHMENT_BYTES]);
        HarnessSourceAdapter adapter = largeAttachmentAdapter(sourceId, largeFile);
        InMemoryHarnessHistoryStore history = new InMemoryHarnessHistoryStore();
        HarnessImportService importer = new HarnessImportService(
                history,
                adapter,
                (actor, kind) -> { },
                event -> { },
                materializer,
                (principal, bytes) -> usage.requireHarnessImportBytesAllowed(
                        UUID.fromString(principal), bytes),
                java.time.Clock.systemUTC());

        HarnessImportService.ImportReport report = importer.run(owner.toString(), workspace, false);

        assertEquals(1, report.imported());
        assertEquals(1, report.issues().stream()
                .filter(issue -> "ATTACHMENT_QUOTA_EXCEEDED".equals(issue.code())).count());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM files WHERE owner_user_id = ?", Integer.class, owner));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM blob_objects", Integer.class));
        assertEquals(0L, usage.usageFor(owner).harnessImportBytes());
        assertTrue(Files.exists(largeFile));
    }

    private static HarnessSourceAdapter largeAttachmentAdapter(String sourceId, Path file) {
        return new HarnessSourceAdapter() {
            private final SessionDescriptor descriptor = new SessionDescriptor(
                    "large-session", "Large attachment", "cursor-1", "large-hash",
                    Instant.EPOCH, Instant.EPOCH.plusSeconds(1), "fixture");
            private final SourceAttachment attachment = new SourceAttachment(
                    HarnessHistoryStore.AttachmentSourceKind.FILE_PATH,
                    file.toString(), file.getFileName().toString(), "application/octet-stream",
                    LARGE_ATTACHMENT_BYTES, HarnessHistoryStore.AttachmentStatus.METADATA_ONLY, null);

            @Override
            public String sourceKind() {
                return "quota-fixture";
            }

            @Override
            public String sourceId() {
                return sourceId;
            }

            @Override
            public String label() {
                return "Quota fixture";
            }

            @Override
            public List<SessionDescriptor> listSessions() {
                return List.of(descriptor);
            }

            @Override
            public SessionPreview preview(String sourceSessionId) {
                return new SessionPreview(sourceSessionId, 1, 1);
            }

            @Override
            public SessionPayload read(String sourceSessionId) {
                return new SessionPayload(descriptor, List.of(new SourceEvent(
                        "large-event", 1, "user", "message", "large payload", null,
                        Instant.EPOCH, "large-event-hash", List.of(attachment))));
            }

            @Override
            public Optional<AttachmentContent> openAttachment(SourceAttachment requested)
                    throws java.io.IOException {
                return Optional.of(new AttachmentContent(
                        Files.newInputStream(file), file.getFileName().toString(),
                        "application/octet-stream", LARGE_ATTACHMENT_BYTES));
            }
        };
    }
}
