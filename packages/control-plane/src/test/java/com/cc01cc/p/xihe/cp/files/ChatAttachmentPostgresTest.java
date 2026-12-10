package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.files.dto.BatchUploadResult;
import com.cc01cc.p.xihe.cp.files.dto.UploadFailure;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import com.cc01cc.p.xihe.cp.chat.service.SessionAttachmentAnchorService;
import tools.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
    private static MultiuserUsageService usage;
    private static final AtomicLong BLOB_QUOTA = new AtomicLong(0);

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
                // Larger than ChatAttachmentService.MAX_FILE_SIZE: the upload path selects a root
                // with room for its declared maximum, while the per-principal cap stays at 10 bytes.
                BlobStorageRoot.defaultRoot(tempDir.resolve("blobs"), 1024L * 1024 * 1024)));
        blobs = (LocalBlobStore) registry.requireAvailableStore(
                BlobStorageRoot.DEFAULT_ROOT_ID);
        storage = new FileStorageService(
                registry, new FileStorageRouter(registry), jdbc,
                new DataSourceTransactionManager(dataSource), new ObjectMapper());
        bindings = new FileBindingService(storage, jdbc);
        usage = new MultiuserUsageService(
                quotaConfig(), quotaUsers(), mock(InstanceOwnerRepository.class), jdbc,
                new DataSourceTransactionManager(dataSource));
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findByIdAndDeletedAtIsNull(any(UUID.class)))
                .thenReturn(Optional.of(mock(Workspace.class)));
        WorkspaceMembershipService memberships = mock(WorkspaceMembershipService.class);
        when(memberships.isMember(any(UUID.class), any(UUID.class))).thenReturn(true);
        attachments = new ChatAttachmentService(
                "png,jpg,jpeg,webp,svg,pdf,txt",
                storage,
                bindings,
                mock(SessionAttachmentAnchorService.class),
                workspaces,
                memberships,
                new ObjectMapper(),
                usage);
    }

    private static ConfigService quotaConfig() {
        ConfigService config = mock(ConfigService.class);
        when(config.resolve(anyString(), anyString(), any(), any())).thenAnswer(invocation ->
                "maxBlobBytesPerUser".equals(invocation.getArgument(1))
                        ? Long.toString(BLOB_QUOTA.get()) : "0");
        return config;
    }

    /**
     * The repository mock still issues the real {@code SELECT ... FOR UPDATE} on the caller's
     * transactional connection, so the pessimistic lock under test is PostgreSQL's, not a mock.
     */
    private static UserRepository quotaUsers() {
        UserRepository users = mock(UserRepository.class);
        when(users.findByIdForUpdate(any(UUID.class))).thenAnswer(invocation -> {
            UUID id = invocation.getArgument(0);
            List<UUID> rows = jdbc.queryForList(
                    "SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, id);
            return rows.isEmpty()
                    ? Optional.empty()
                    : Optional.of(new User(id + "@test", "x", "Quota", "quota"));
        });
        return users;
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

    /**
     * Two uploads of the same owner race through the quota gate. The users-row lock serializes
     * them, the loser re-counts after the winner commits and is refused, and the refusal is the
     * 409 {@code PRINCIPAL_QUOTA_EXCEEDED} contract with exactly one persisted file.
     */
    @Test
    void concurrentUploadsRaceTheQuotaGateAndOnlyOnePersists() throws Exception {
        BLOB_QUOTA.set(10);
        Fixture fixture = fixture();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<BatchUploadResult>> futures = new ArrayList<>();
            for (String body : List.of("AAAAAAAA", "BBBBBBBB")) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return attachments.upload(
                            fixture.sessionId().toString(),
                            List.of(new MockMultipartFile(
                                    "files", "race-" + body.charAt(0) + ".txt",
                                    "text/plain", body.getBytes(StandardCharsets.UTF_8))),
                            fixture.userId().toString(), fixture.workspaceId().toString());
                }));
            }
            start.countDown();
            List<BatchUploadResult> results = new ArrayList<>();
            for (Future<BatchUploadResult> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }

            List<BatchUploadResult> winners = results.stream()
                    .filter(result -> result.getSuccess().size() == 1).toList();
            assertEquals(1, winners.size(), results.stream()
                    .map(result -> "success=" + result.getSuccess().size()
                            + " failed=" + result.getFailed().stream()
                            .map(UploadFailure::getReason)
                            .toList())
                    .toList().toString());
            assertEquals(0, winners.getFirst().getFailed().size());
            BatchUploadResult refused = results.stream()
                    .filter(result -> result.getSuccess().isEmpty())
                    .findFirst().orElseThrow();
            assertEquals(1, refused.getFailed().size());
            String reason = refused.getFailed().getFirst().getReason();
            assertTrue(reason.contains("PRINCIPAL_QUOTA_EXCEEDED"), reason);
            assertTrue(reason.contains("maxBlobBytesPerUser"), reason);

            UUID owner = fixture.userId();
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM files WHERE owner_user_id = ?",
                    Integer.class, owner));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM blob_objects", Integer.class));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM session_draft_files WHERE session_id = ?",
                    Integer.class, fixture.sessionId()));
            assertEquals(8L, jdbc.queryForObject(
                    "SELECT coalesce(sum(b.size_bytes), 0) FROM files f"
                            + " JOIN blob_objects b ON b.id = f.blob_id"
                            + " WHERE f.owner_user_id = ? AND f.status = 'active'",
                    Long.class, owner));
            assertEquals(8L, usage.usageFor(owner).blobBytes());
            assertEquals(MultiuserUsageService.SOURCE, usage.usageFor(owner).source());
            assertEquals(1, blobs.listObjectKeys().size());

            CpApiException refusal = assertThrows(CpApiException.class,
                    () -> usage.requireBlobBytesAllowed(owner, 3));
            assertEquals(409, refusal.getStatus().value());
            assertEquals("PRINCIPAL_QUOTA_EXCEEDED", refusal.getCode());
            assertEquals("maxBlobBytesPerUser", refusal.getExtra().get("metric"));
        } finally {
            pool.shutdownNow();
            BLOB_QUOTA.set(0);
        }
    }

    /**
     * A failure after the blob bytes are staged rolls the row transaction back and leaves only a
     * physical object for the maintenance sweep — never a {@code files}/{@code blob_objects} row
     * that points at absent content.
     */
    @Test
    void failedDraftTransactionLeavesNoRowsAndAGcReclaimableObject() {
        Fixture fixture = fixture();
        UUID missingSession = UUID.randomUUID();

        BatchUploadResult result = attachments.upload(
                missingSession.toString(),
                List.of(new MockMultipartFile(
                        "files", "orphan.txt", "text/plain",
                        "orphan-bytes".getBytes(StandardCharsets.UTF_8))),
                fixture.userId().toString(), fixture.workspaceId().toString());

        assertEquals(0, result.getSuccess().size());
        assertEquals(1, result.getFailed().size());
        assertTrue(result.getFailed().getFirst().getReason().contains("Session not found"),
                result.getFailed().getFirst().getReason());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM files WHERE owner_user_id = ?",
                Integer.class, fixture.userId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM blob_objects", Integer.class));
        assertEquals(1, blobs.listObjectKeys().size());

        FileStorageService.GcResult gc = storage.collectGarbage(Instant.now().plusSeconds(1));
        assertEquals(1, gc.removedObjects());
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
