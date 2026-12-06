package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.FileRecord;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.repository.ScratchpadNotebookRepository;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D-2006/task-2010: one notebook, one revision, one derived owner.
 *
 * <p>The unit half pins the contract without a database: the owner never comes from arguments,
 * an acting_user Agent writes the human's notebook, a retry is answered from the current
 * document while a reused key with new content is a stable conflict, and an expired document is
 * not revived by a write. The rest runs the real admin-read chain (audit + durable owner notice,
 * no body leak) against the migrated PostgreSQL.</p>
 */
class ScratchpadServiceTest extends AbstractReusableIntegrationTest {

    private static final UUID OWNER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OWNER_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID WORKSPACE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID NOTEBOOK_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String BODY = "line one\nline two\n";

    private ScratchpadNotebookRepository unitRepository;
    private JdbcTemplate unitJdbc;
    private AuditLogger unitAudit;
    private HumanNotificationStore unitNotifications;
    private AgentActingUserContextResolver unitActingUsers;
    private ChatAttachmentService unitAttachments;
    private FileStorageService unitFileStorage;
    private ScratchpadService unitService;
    private ScratchpadNotebook saved;

    @BeforeEach
    void setUpUnit() {
        unitRepository = mock(ScratchpadNotebookRepository.class);
        unitJdbc = mock(JdbcTemplate.class);
        unitAudit = mock(AuditLogger.class);
        unitNotifications = mock(HumanNotificationStore.class);
        unitActingUsers = mock(AgentActingUserContextResolver.class);
        unitAttachments = mock(ChatAttachmentService.class);
        unitFileStorage = mock(FileStorageService.class);
        unitService = new ScratchpadService(unitRepository, unitJdbc, unitAudit,
                unitNotifications, unitAttachments, unitFileStorage, unitActingUsers);
        saved = null;
        when(unitRepository.saveAndFlush(any())).thenAnswer(call -> {
            saved = call.getArgument(0);
            return saved;
        });
    }

    @Test
    void aFreshPrincipalGetsAnEmptyNotebookInsteadOf404() {
        when(unitRepository.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.empty());

        Map<String, Object> metadata = unitService.metadata(
                ScratchpadService.OWNER_USER, OWNER_A);
        Map<String, Object> read = unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A, Map.of("mode", "lines"));

        assertEquals(0L, metadata.get("revision"));
        assertEquals(OWNER_A, metadata.get("ownerPrincipalId"));
        assertEquals(0, ((Map<?, ?>) metadata.get("stats")).get("lines"));
        assertEquals("", read.get("text"));
        assertEquals(0L, ((Map<?, ?>) read.get("cursor")).get("revision"));
    }

    @Test
    void theFirstAppendCreatesTheNotebookAtRevisionZero() {
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.empty());

        Map<String, Object> result = unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(0, "op-create-1", "first"));

        assertEquals(1L, saved.getRevision());
        assertEquals("first\n", saved.getBodyMarkdown());
        assertEquals(1, ((Map<?, ?>) result.get("stats")).get("lines"));
        assertEquals(ScratchpadService.DEFAULT_TTL_DAYS, result.get("ttlDays"));
    }

    @Test
    void aStaleRevisionIsAConflictAndDoesNotSave() {
        ScratchpadNotebook existing = notebook(OWNER_A, 4, "current\n");
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        CpApiException conflict = assertThrows(CpApiException.class, () -> unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(3, "op-stale-1", "next")));

        assertEquals("SCRATCHPAD_CONFLICT", conflict.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void aFirstAppendThatClaimsARevisionAboveZeroIsAConflict() {
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.empty());

        CpApiException conflict = assertThrows(CpApiException.class, () -> unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(2, "op-create-2", "first")));

        assertEquals("SCRATCHPAD_CONFLICT", conflict.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void retryingTheSameKeyAndPayloadNeverAppliesTwice() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, "first\n");
        existing.setLastOpKey("op-retry-1");
        existing.setLastOpHash(
                ScratchpadWire.writeHash("append", append(0, "op-retry-1", "first")));
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        Map<String, Object> result = unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(1, "op-retry-1", "first"));

        assertEquals(1L, result.get("revision"));
        assertEquals("first\n", existing.getBodyMarkdown());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void reusingTheKeyWithDifferentContentIsAStableConflict() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, "first\n");
        existing.setLastOpKey("op-reuse-1");
        existing.setLastOpHash(
                ScratchpadWire.writeHash("append", append(0, "op-reuse-1", "first")));
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        CpApiException conflict = assertThrows(CpApiException.class, () -> unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(1, "op-reuse-1", "different")));

        assertEquals("SCRATCHPAD_IDEMPOTENCY_CONFLICT", conflict.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void anExpiredNotebookIsNotRevivedByAWrite() {
        ScratchpadNotebook expired = notebook(OWNER_A, 2, "old\n");
        expired.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(expired));
        when(unitRepository.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(expired));

        CpApiException gone = assertThrows(CpApiException.class, () -> unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(2, "op-expired-1", "new")));
        CpApiException unreadable = assertThrows(CpApiException.class, () -> unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A, Map.of("mode", "lines")));

        assertEquals("SCRATCHPAD_NOTEBOOK_EXPIRED", gone.getCode());
        assertEquals("SCRATCHPAD_NOTEBOOK_NOT_FOUND", unreadable.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void anActingUserAgentWritesTheHumansNotebookNotItsOwn() {
        UUID agentId = UUID.fromString("44444444-4444-4444-4444-444444444444");
        when(unitActingUsers.resolveForPrincipal(agentId)).thenReturn(Optional.of(
                new AgentActingUserContextResolver.ActingUserContext(
                        OWNER_A, agentId, UUID.randomUUID(), UUID.randomUUID(), WORKSPACE)));
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.empty());

        Map<String, Object> result = unitService.runAgentTool(
                "scratchpad_append", agentId, WORKSPACE, append(0, "op-acting-1", "from agent"));

        assertEquals(ScratchpadService.OWNER_USER, result.get("ownerPrincipalType"));
        assertEquals(OWNER_A, result.get("ownerPrincipalId"));
        verify(unitRepository, never()).findByOwnerForUpdate(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(agentId));
    }

    @Test
    void aPrincipalAgentWritesItsOwnNotebook() {
        UUID agentId = UUID.fromString("55555555-5555-5555-5555-555555555555");
        when(unitActingUsers.resolveForPrincipal(agentId)).thenReturn(Optional.empty());
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_AGENT_PRINCIPAL, agentId))
                .thenReturn(Optional.empty());

        Map<String, Object> result = unitService.runAgentTool(
                "scratchpad_append", agentId, WORKSPACE, append(0, "op-agent-1", "owned"));

        assertEquals(ScratchpadService.OWNER_AGENT_PRINCIPAL, result.get("ownerPrincipalType"));
        assertEquals(agentId, result.get("ownerPrincipalId"));
    }

    @Test
    void anAgentToolStillRequiresAWorkspaceContext() {
        UUID agentId = UUID.fromString("66666666-6666-6666-6666-666666666666");

        CpApiException missing = assertThrows(CpApiException.class, () -> unitService.runAgentTool(
                "scratchpad_overview", agentId, null, Map.of()));

        assertEquals("INVALID_WORKSPACE_ID", missing.getCode());
        verify(unitActingUsers, never()).resolveForPrincipal(any());
    }

    @Test
    void clearingEmptiesTheDocumentButKeepsItReadable() {
        ScratchpadNotebook existing = notebook(OWNER_A, 3, BODY);
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        Map<String, Object> result = unitService.clear(
                ScratchpadService.OWNER_USER, OWNER_A, Map.of(
                        "revision", 3, "operationKey", "op-clear-1"));

        assertEquals("", saved.getBodyMarkdown());
        assertEquals(4L, saved.getRevision());
        assertTrue((Boolean) result.get("readable"));
        assertNull(saved.getDeletedAt());
    }

    @Test
    void replaceRangeUsesInclusiveOneBasedLines() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, BODY);
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        Map<String, Object> result = unitService.replaceRange(
                ScratchpadService.OWNER_USER, OWNER_A, Map.of(
                        "revision", 1, "operationKey", "op-range-1",
                        "startLine", 2, "endLine", 2, "body", "replacement"));

        assertEquals("line one\nreplacement\n", saved.getBodyMarkdown());
        assertEquals(2L, result.get("revision"));
    }

    @Test
    void anOutOfRangeReplaceWritesNothingAndIsACallerError() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, BODY);
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        CpApiException invalid = assertThrows(CpApiException.class, () -> unitService.replaceRange(
                ScratchpadService.OWNER_USER, OWNER_A, Map.of(
                        "revision", 1, "operationKey", "op-range-2",
                        "startLine", 2, "endLine", 9, "body", "x")));

        assertEquals("SCRATCHPAD_RANGE_INVALID", invalid.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void aStaleCursorReportsTheChangedRevision() {
        ScratchpadNotebook existing = notebook(OWNER_A, 5, BODY);
        when(unitRepository.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        CpApiException stale = assertThrows(CpApiException.class, () -> unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A,
                Map.of("mode", "lines", "cursorRevision", 4, "cursorLine", 2)));

        assertEquals("SCRATCHPAD_CURSOR_STALE", stale.getCode());
    }

    @Test
    void samplingRefusesAStepBelowTwo() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, BODY);
        when(unitRepository.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        CpApiException invalid = assertThrows(CpApiException.class, () -> unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A,
                Map.of("mode", "sampled", "everyN", 1)));

        assertEquals("INVALID_REQUEST", invalid.getCode());
    }

    @Test
    void readStatisticsCountLinesParagraphsAndUtf8Bytes() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, "\u4f60\u597d\n\nworld\n");
        when(unitRepository.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        Map<String, Object> result = unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A, Map.of("mode", "lines"));

        Map<?, ?> stats = (Map<?, ?>) result.get("stats");
        assertEquals(3, stats.get("lines"));
        assertEquals(2, stats.get("nonEmptyLines"));
        assertEquals(2, stats.get("paragraphs"));
        assertEquals(10, stats.get("codePoints"));
        // 你好 (3+3) + newline + blank + newline + "world" (5) + newline = 14 UTF-8 bytes.
        assertEquals(14, stats.get("utf8Bytes"));
    }

    @Test
    void searchingReturnsLineHitsAndAResumeCursor() {
        ScratchpadNotebook existing = notebook(OWNER_A, 1, "alpha\nbeta\nalphabet\n");
        when(unitRepository.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        Map<String, Object> result = unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A,
                Map.of("mode", "search", "query", "alpha"));

        List<?> hits = (List<?>) result.get("hits");
        assertEquals(2, hits.size());
        assertEquals(1, ((Map<?, ?>) hits.getFirst()).get("line"));
        assertEquals(3, ((Map<?, ?>) hits.getLast()).get("line"));
        assertEquals(4, ((Map<?, ?>) result.get("cursor")).get("nextLine"));
    }

    @Test
    void aRetiredMultiNoteFieldIsRefusedAtTheWireBoundary() {
        CpApiException title = assertThrows(CpApiException.class,
                () -> ScratchpadWire.writeRequest(Map.of(
                        "revision", 0, "operationKey", "op-old-1", "title", "old note")));
        CpApiException owner = assertThrows(CpApiException.class,
                () -> ScratchpadWire.writeRequest(Map.of(
                        "revision", 0, "operationKey", "op-old-2",
                        "ownerPrincipalId", OWNER_B.toString())));

        assertEquals("INVALID_REQUEST", title.getCode());
        assertEquals("INVALID_REQUEST", owner.getCode());
    }

    @Test
    void aBlockAboveTheFieldLimitIsRefusedBeforeAnyWrite() {
        // The request field itself is bounded before the document is touched; a chunk that large
        // is a malformed request, while a total-document overflow is the quota refusal below.
        String tooLarge = "x".repeat(ScratchpadService.MAX_BODY_BYTES + 1);

        CpApiException refused = assertThrows(CpApiException.class, () -> unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(0, "op-big-1", tooLarge)));

        assertEquals("INVALID_REQUEST", refused.getCode());
        verify(unitRepository, never()).findByOwnerForUpdate(any(), any());
    }

    @Test
    void aWriteThatWouldPushTheDocumentPastCapacityIsAQuotaRefusal() {
        String full = "x".repeat(ScratchpadService.MAX_BODY_BYTES);
        ScratchpadNotebook existing = notebook(OWNER_A, 1, full);
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));

        CpApiException quota = assertThrows(CpApiException.class, () -> unitService.append(
                ScratchpadService.OWNER_USER, OWNER_A, append(1, "op-big-2", "more")));

        assertEquals("SCRATCHPAD_QUOTA_EXCEEDED", quota.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void importingAFileCopiesItsTextWithoutReturningTheBody() {
        ScratchpadNotebook existing = notebook(OWNER_A, 2, "existing\n");
        FileRecord record = new FileRecord(UUID.randomUUID(), UUID.randomUUID(), OWNER_A,
                WORKSPACE, "notes.md", "text", "ready", null, Instant.now(), null);
        FileStorageService.FileContent content = new FileStorageService.FileContent(
                record, "a".repeat(64), 11, "text/markdown", "key", "local");
        when(unitRepository.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(existing));
        when(unitAttachments.findWorkspaceAttachmentForDownload(
                eq(record.id().toString()), eq(OWNER_A.toString()), eq(WORKSPACE.toString())))
                .thenReturn(Optional.of(
                        new ChatAttachmentService.WorkspaceAttachmentDownload(content)));
        when(unitFileStorage.open(content)).thenReturn(
                new ByteArrayInputStream("hello world".getBytes(StandardCharsets.UTF_8)));

        Map<String, Object> result = unitService.importFile(
                ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE, Map.of(
                        "revision", 2, "operationKey", "op-import-1",
                        "fileId", record.id().toString()));

        assertEquals("existing\n## Imported: notes.md\n\nhello world\n",
                saved.getBodyMarkdown());
        assertFalse(result.toString().contains("hello world"));
    }

    @Test
    void adminReadIsBreakGlassAuditedWithOwnerNoticeAndNoBodyLeak() {
        ScratchpadNotebook notebook = notebook(OWNER_B, 3, BODY);
        when(unitRepository.findById(NOTEBOOK_ID)).thenReturn(Optional.of(notebook));
        when(unitAudit.recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_notebook", NOTEBOOK_ID.toString(), "reason=incident review"))
                .thenReturn(NOTEBOOK_ID);

        Map<String, Object> result = unitService.adminRead(
                NOTEBOOK_ID, "incident review", OWNER_A.toString());

        assertEquals(BODY, result.get("bodyMarkdown"));
        verify(unitAudit).recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_notebook", NOTEBOOK_ID.toString(), "reason=incident review");
        verify(unitNotifications).insertSecurityAccess(
                eq(NOTEBOOK_ID), eq(OWNER_B), eq("instance_admin_access"), eq(OWNER_A), isNull(),
                eq("scratchpad_notebook"), eq(NOTEBOOK_ID.toString()), eq("incident review"),
                any(Instant.class));
        assertFalse(result.toString().contains("scratchpad_admin_read"));
    }

    @Test
    void adminReadRequiresAReasonBeforeReadingOrAuditing() {
        CpApiException invalid = assertThrows(CpApiException.class,
                () -> unitService.adminRead(NOTEBOOK_ID, "   ", OWNER_A.toString()));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(unitRepository, never()).findById(any());
        verify(unitAudit, never()).recordDurableChange(
                anyString(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void adminReadNoticeFailureWithholdsTheBody() {
        ScratchpadNotebook notebook = notebook(OWNER_B, 0, BODY);
        when(unitRepository.findById(NOTEBOOK_ID)).thenReturn(Optional.of(notebook));
        when(unitAudit.recordDurableChange(anyString(), isNull(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(NOTEBOOK_ID);
        when(unitNotifications.insertSecurityAccess(any(), any(), anyString(), any(), any(),
                anyString(), anyString(), anyString(), any())).thenThrow(
                        new IllegalStateException("notice write failed"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> unitService.adminRead(NOTEBOOK_ID, "incident review", OWNER_A.toString()));

        assertFalse(failure.getMessage().contains("line one"));
    }

    @Test
    void adminReadAuditDetailIsMetadataOnly() {
        ScratchpadNotebook notebook = notebook(OWNER_B, 0, BODY);
        when(unitRepository.findById(NOTEBOOK_ID)).thenReturn(Optional.of(notebook));
        when(unitAudit.recordDurableChange(anyString(), isNull(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(NOTEBOOK_ID);

        unitService.adminRead(NOTEBOOK_ID, "incident review", OWNER_A.toString());

        verify(unitAudit).recordDurableChange(
                eq(OWNER_A.toString()), isNull(), eq("scratchpad_admin_read"),
                eq("scratchpad_notebook"), eq(NOTEBOOK_ID.toString()),
                contains("reason=incident review"));
        verify(unitAudit, never()).recordDurableChange(
                any(), any(), any(), any(), any(), contains("line one"));
    }

    private static Map<String, Object> append(long revision, String operationKey, String body) {
        return Map.of("revision", revision, "operationKey", operationKey, "body", body);
    }

    private static ScratchpadNotebook notebook(UUID owner, long revision, String body) {
        ScratchpadNotebook notebook = new ScratchpadNotebook();
        notebook.setId(NOTEBOOK_ID);
        notebook.setOwnerPrincipalType(ScratchpadService.OWNER_USER);
        notebook.setOwnerPrincipalId(owner);
        notebook.setHomeScope(ScratchpadService.HOME_SCOPE_INSTANCE);
        notebook.setBodyMarkdown(body);
        notebook.setRevision(revision);
        notebook.setTtlDays((short) ScratchpadService.DEFAULT_TTL_DAYS);
        notebook.setExpiresAt(Instant.now().plus(1, ChronoUnit.DAYS));
        return notebook;
    }

    private static final String NOTE_BODY = "owner-notebook-body-2010";
    private static final String NOTE_SECRET = "owner-notebook-secret-2010";

    @Autowired private JdbcTemplate integrationJdbc;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private HumanNotificationStore integrationNotifications;

    private UUID ownerId;
    private String ownerToken;
    private String adminToken;

    @BeforeEach
    void adminReadActors() {
        AuthResponse owner = register("scratchpad-owner");
        ownerId = UUID.fromString(owner.getUser().getId());
        ownerToken = token(owner);
        adminToken = seededAdminToken();
    }

    @Test
    void adminReadShowsTheOwnerNoticeWithoutBodyOrSecret() {
        UUID notebookId = insertNotebook();

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/scratchpad/notebook/" + notebookId + "/admin-read?reason=incident+review",
                null, adminToken, Map.class);
        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertEquals(NOTE_BODY + " " + NOTE_SECRET, read.getBody().get("bodyMarkdown"));

        Map<?, ?> ownerPage = getJson("/api/v1/user-notifications/security-access", ownerToken);
        List<?> ownerItems = (List<?>) ownerPage.get("items");
        assertEquals(1, ownerItems.size());
        Map<?, ?> ownerNotice = (Map<?, ?>) ownerItems.getFirst();
        assertEquals("instance_admin_access", ownerNotice.get("notificationType"));
        assertEquals("scratchpad_notebook", ownerNotice.get("resourceType"));
        assertEquals(notebookId.toString(), ownerNotice.get("resourceId"));
        assertTrue(ownerNotice.get("reason").toString().contains("incident"));
        assertFalse(ownerPage.toString().contains(NOTE_BODY));
        assertFalse(ownerPage.toString().contains(NOTE_SECRET));

        String auditDetail = integrationJdbc.queryForObject("""
                SELECT details FROM audit_logs
                WHERE action = 'scratchpad_admin_read' AND resource_id = ?
                """, String.class, notebookId.toString());
        assertFalse(auditDetail.contains(NOTE_BODY));
        assertFalse(auditDetail.contains(NOTE_SECRET));
    }

    @Test
    void adminReadAgentNotebookNotifiesTheAccountableHumanOwner() {
        UUID agentId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO agent_principals (
                    id, name, created_by_user_id, agent_owner_user_id, data_partition
                ) VALUES (?, ?, CAST(? AS UUID), ?, 'principal')
                """, agentId, "task2010-agent-" + agentId.toString().substring(0, 8),
                ownerId.toString(), ownerId);
        UUID notebookId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO scratchpad_notebooks (
                    id, owner_principal_type, owner_principal_id, home_scope,
                    body_markdown, revision, ttl_days, expires_at
                ) VALUES (?, 'agent_principal', ?, 'instance', ?, 0, 7, now() + interval '7 days')
                """, notebookId, agentId, NOTE_BODY + " " + NOTE_SECRET);

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/scratchpad/notebook/" + notebookId + "/admin-read?reason=agent+incident",
                null, adminToken, Map.class);
        assertEquals(HttpStatus.OK, read.getStatusCode());

        Map<?, ?> ownerPage = getJson("/api/v1/user-notifications/security-access", ownerToken);
        List<?> items = (List<?>) ownerPage.get("items");
        Map<?, ?> notice = items.stream()
                .map(Map.class::cast)
                .filter(item -> notebookId.toString().equals(item.get("resourceId")))
                .findFirst()
                .orElseThrow();
        assertEquals("scratchpad_notebook", notice.get("resourceType"));
        assertFalse(ownerPage.toString().contains(NOTE_BODY));
        assertEquals(0, integrationJdbc.queryForObject("""
                SELECT COUNT(*) FROM human_notifications WHERE recipient_user_id = ?
                """, Integer.class, agentId));
    }

    private UUID insertNotebook() {
        UUID notebookId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO scratchpad_notebooks (
                    id, owner_principal_type, owner_principal_id, home_scope,
                    body_markdown, revision, ttl_days, expires_at
                ) VALUES (?, 'user', ?, 'instance', ?, 0, 7, now() + interval '7 days')
                """, notebookId, ownerId, NOTE_BODY + " " + NOTE_SECRET);
        return notebookId;
    }

    private String seededAdminToken() {
        var admin = integrationJdbc.queryForMap(
                "SELECT id, email, token_version FROM users WHERE email = 'admin@xihe.local'");
        return jwtTokenProvider.createAccessToken(
                String.valueOf(admin.get("id")), String.valueOf(admin.get("email")),
                ((Number) admin.get("token_version")).intValue());
    }

    private AuthResponse register(String label) {
        String email = "scratchpad-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        return response.getBody();
    }

    private String token(AuthResponse user) {
        return jwtTokenProvider.createAccessToken(user.getUser().getId(),
                user.getUser().getEmail(), 0);
    }

    private Map<?, ?> getJson(String path, String token) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET, path, null, token, Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        return response.getBody();
    }

    private <T> ResponseEntity<T> exchange(HttpMethod method, String path, Object body,
                                           String token, Class<T> responseType) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), responseType);
    }
}
