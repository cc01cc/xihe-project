package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.service.SessionAttachmentAnchorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class ChatAttachmentPostgresTest {

    @TempDir
    static Path tempDir;

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static LocalBlobStore blobs;
    private static BlobStoreRegistry registry;
    private static FileStorageService storage;
    private static FileBindingService bindings;
    private static ChatAttachmentService attachments;

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("file1818b");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        registry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(tempDir.resolve("blobs"), 1024 * 1024)));
        blobs = (LocalBlobStore) registry.requireAvailableStore(
                BlobStorageRoot.DEFAULT_ROOT_ID);
        storage = new FileStorageService(
                registry, new FileStorageRouter(registry), jdbc,
                new DataSourceTransactionManager(dataSource), new ObjectMapper());
        bindings = new FileBindingService(storage, jdbc);
        attachments = new ChatAttachmentService(
                "png,jpg,jpeg,webp,svg,pdf,txt",
                storage,
                bindings,
                mock(SessionAttachmentAnchorService.class),
                mock(WorkspaceRepository.class),
                mock(WorkspaceMembershipService.class),
                new ObjectMapper());
    }

    @BeforeEach
    void clean() throws Exception {
        for (String key : blobs.listObjectKeys()) {
            blobs.delete(key);
        }
        jdbc.execute("TRUNCATE harness_attachment_links, session_draft_files,"
                + " message_attachments, files, blob_objects CASCADE");
        jdbc.execute("TRUNCATE messages, sessions, workspaces, users CASCADE");
    }

    @Test
    void draftMessageForkRangeAndGcUseOnePhysicalBlob() throws Exception {
        Fixture fixture = fixture();
        byte[] content = "range-content".getBytes(StandardCharsets.UTF_8);
        FileRecord file = storage.storeSessionDraft(
                new ByteArrayInputStream(content),
                new FileStorageService.NewFile(
                        fixture.userId(), fixture.workspaceId(), "source.txt",
                        "chat_attachment", "text/plain", Map.of("source", "file-002")),
                fixture.sessionId(), 1024);

        FileStorageService.ChatAttachment draft = bindings.findChatAttachment(file.id())
                .orElseThrow();
        assertEquals(fixture.sessionId(), draft.sessionId());
        assertEquals("text/plain", draft.content().mimeType());
        assertArrayEquals("range".getBytes(StandardCharsets.UTF_8),
                storage.readRange(draft.content(), 0, 5));
        assertTrue(storage.findContent(file.id()).orElseThrow().sha256().matches("[0-9a-f]{64}"));

        attachments.linkToMessage(List.of(file.id().toString()), fixture.messageId().toString());
        FileStorageService.ChatAttachment linked = bindings.findChatAttachment(file.id())
                .orElseThrow();
        assertEquals(fixture.messageId(), linked.messageId());
        assertTrue(bindings.draftSessionId(file.id()).isEmpty());

        FileStorageService.ChatAttachment child = attachments.copyForFork(
                file.id(), fixture.sessionId().toString(), fixture.messageId().toString(),
                fixture.childSessionId().toString(), fixture.childMessageId().toString(),
                fixture.userId().toString(), fixture.workspaceId().toString());
        assertNotEquals(file.id(), child.fileId());
        assertEquals(linked.content().file().blobId(), child.content().file().blobId());
        assertEquals(1, blobs.listObjectKeys().size());
        try (var bytes = storage.open(child.content())) {
            assertArrayEquals(content, bytes.readAllBytes());
        }

        bindings.deleteBindingsForFile(file.id());
        bindings.retireIfUnbound(file.id());
        bindings.deleteBindingsForFile(child.fileId());
        bindings.retireIfUnbound(child.fileId());
        assertEquals("deleted", storage.find(file.id()).orElseThrow().status());
        assertEquals("deleted", storage.find(child.fileId()).orElseThrow().status());

        FileStorageService.GcResult gc = storage.collectGarbage(Instant.now().plusSeconds(1));
        assertEquals(1, gc.markedBlobs());
        assertEquals(0, blobs.listObjectKeys().size());
    }

    private Fixture fixture() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID sourceBranchId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID childSessionId = UUID.randomUUID();
        UUID childBranchId = UUID.randomUUID();
        UUID childMessageId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                userId, "chat-" + userId + "@example.test", "u-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "workspace");
        jdbc.update("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                        + " VALUES (?, ?, ?, 'source', '{}'::jsonb)",
                sessionId, workspaceId, userId);
        jdbc.update("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                        + " VALUES (?, ?, ?, 'child', '{}'::jsonb)",
                childSessionId, workspaceId, userId);
        jdbc.update("INSERT INTO session_branches (id, session_id) VALUES (?, ?)",
                sourceBranchId, sessionId);
        jdbc.update("INSERT INTO session_branches (id, session_id) VALUES (?, ?)",
                childBranchId, childSessionId);
        jdbc.update("INSERT INTO messages (id, session_id, branch_id, role, content)"
                        + " VALUES (?, ?, ?, 'USER', 'source')",
                messageId, sessionId, sourceBranchId);
        jdbc.update("INSERT INTO messages (id, session_id, branch_id, role, content)"
                        + " VALUES (?, ?, ?, 'USER', 'child')",
                childMessageId, childSessionId, childBranchId);
        return new Fixture(userId, workspaceId, sessionId, messageId, childSessionId, childMessageId);
    }

    private record Fixture(
            UUID userId,
            UUID workspaceId,
            UUID sessionId,
            UUID messageId,
            UUID childSessionId,
            UUID childMessageId) {
    }
}
