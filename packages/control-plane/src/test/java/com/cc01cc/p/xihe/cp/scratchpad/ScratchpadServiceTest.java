package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

class ScratchpadServiceTest extends AbstractReusableIntegrationTest {

    private static final UUID OWNER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OWNER_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID WORKSPACE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID WORKSPACE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID NOTE_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private ScratchpadRepository unitRepository;
    private JdbcTemplate unitJdbc;
    private AuditLogger unitAudit;
    private HumanNotificationStore unitNotifications;
    private ScratchpadService unitService;

    @BeforeEach
    void setUp() {
        unitRepository = mock(ScratchpadRepository.class);
        unitJdbc = mock(JdbcTemplate.class);
        unitAudit = mock(AuditLogger.class);
        unitNotifications = mock(HumanNotificationStore.class);
        unitService = new ScratchpadService(unitRepository, unitJdbc, unitAudit, unitNotifications);
    }

    @Test
    void humanListIsPrincipalOwnedAndSpansWorkspaceContexts() {
        when(unitRepository.listOwned(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any()))
                .thenReturn(List.of(
                        note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 0),
                        note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_B, 0)));

        List<Map<String, Object>> result = unitService.list(
                ScratchpadService.OWNER_USER, OWNER_A, null, false);

        assertEquals(2, result.size());
        assertEquals("instance", result.getFirst().get("homeScope"));
        verify(unitRepository).listOwned(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any());
    }

    @Test
    void agentReadRejectsANoteFromAnotherWorkspaceContext() {
        when(unitRepository.findOwned(eq(NOTE_ID), eq(ScratchpadService.OWNER_AGENT_PRINCIPAL),
                eq(OWNER_A), any()))
                .thenReturn(Optional.of(note(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A, 0)));

        CpApiException missing = assertThrows(CpApiException.class,
                () -> unitService.readAgent(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL,
                        OWNER_A, WORKSPACE_B, NOTE_ID.toString()));

        assertEquals("SCRATCHPAD_NOTE_NOT_FOUND", missing.getCode());
    }

    @Test
    void agentSearchAlwaysPassesTheCurrentWorkspaceContext() {
        when(unitRepository.searchOwned(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq(WORKSPACE_A),
                any(), eq("draft"), any(Pageable.class)))
                .thenReturn(List.of(note(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A, 0)));

        List<Map<String, Object>> result = unitService.searchAgent(
                ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A,
                Map.of("query", "draft"));

        assertEquals(1, result.size());
        verify(unitRepository).searchOwned(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq(WORKSPACE_A),
                any(), eq("draft"), any(Pageable.class));
    }

    @Test
    void sameUuidAcrossPrincipalTypesRemainsIsolated() {
        when(unitRepository.findOwned(eq(NOTE_ID), eq(ScratchpadService.OWNER_AGENT_PRINCIPAL),
                eq(OWNER_A), any())).thenReturn(Optional.empty());

        CpApiException missing = assertThrows(CpApiException.class,
                () -> unitService.read(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, NOTE_ID));

        assertEquals("SCRATCHPAD_NOTE_NOT_FOUND", missing.getCode());
    }

    @Test
    void staleRevisionReturnsConflictWithoutSaving() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 4);
        when(unitRepository.findOwnedForUpdate(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any()))
                .thenReturn(Optional.of(note));

        CpApiException conflict = assertThrows(CpApiException.class, () -> unitService.update(
                ScratchpadService.OWNER_USER, OWNER_A, NOTE_ID, 3, null,
                Map.of("revision", 3, "body", "updated")));

        assertEquals("SCRATCHPAD_CONFLICT", conflict.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void quotaRefusesTheNextNoteForTheSameOwner() {
        when(unitRepository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), eq("private"), any()))
                .thenReturn((long) ScratchpadService.MAX_NOTES_PER_OWNER);

        CpApiException quota = assertThrows(CpApiException.class, () -> unitService.create(
                ScratchpadService.OWNER_USER, OWNER_A, null,
                Map.of("title", "title", "body", "body")));

        assertEquals("SCRATCHPAD_QUOTA_EXCEEDED", quota.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void creationSetsInstanceHomeAndKeepsWorkspaceAsContextOnly() {
        when(unitRepository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq("private"), any()))
                .thenReturn(0L);
        when(unitRepository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> created = unitService.create(
                ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A,
                Map.of("title", "title", "body", "body"));

        assertEquals("instance", created.get("homeScope"));
        assertEquals(WORKSPACE_A, created.get("contextWorkspaceId"));
        assertEquals("private", created.get("scope"));
        assertEquals(OWNER_A, created.get("ownerPrincipalId"));
        assertFalse(created.containsKey("workspaceId"));
        assertEquals(7, created.get("ttlDays"));
        Instant expiresAt = (Instant) created.get("expiresAt");
        assertTrue(ChronoUnit.DAYS.between(Instant.now(), expiresAt) >= 6);
        verify(unitJdbc).query(anyString(),
                any(org.springframework.jdbc.core.ResultSetExtractor.class),
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL + ":" + OWNER_A));
    }

    @Test
    void creationUsesTheRequestedTtlAndDefaultsToSevenDays() {
        when(unitRepository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> created = unitService.create(
                ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A,
                Map.of("title", "title", "body", "body", "ttlDays", 14));

        assertEquals(14, created.get("ttlDays"));
        assertTrue(ChronoUnit.DAYS.between(Instant.now(), (Instant) created.get("expiresAt")) >= 13);
    }

    @Test
    void editingSlidesTheExpiryWindowButKeepsTheConfiguredTtl() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 0);
        note.setTtlDays((short) 3);
        note.setExpiresAt(Instant.now().plus(1, ChronoUnit.HOURS));
        when(unitRepository.findOwnedForUpdate(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any()))
                .thenReturn(Optional.of(note));
        when(unitRepository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> updated = unitService.update(
                ScratchpadService.OWNER_USER, OWNER_A, NOTE_ID, 0, null,
                Map.of("revision", 0, "body", "edited"));

        assertEquals(3, updated.get("ttlDays"));
        assertEquals(1L, updated.get("revision"));
        assertTrue(ChronoUnit.DAYS.between(Instant.now(), (Instant) updated.get("expiresAt")) >= 2);
    }

    @Test
    void recoveryMovesAnExpiredNoteBackIntoTheActiveWindow() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 2);
        note.setTtlDays((short) 3);
        note.setExpiresAt(Instant.now().minus(1, ChronoUnit.DAYS));
        when(unitRepository.findOwnedForRecoveryForUpdate(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), any(), any()))
                .thenReturn(Optional.of(note));
        when(unitRepository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> recovered = unitService.recover(
                ScratchpadService.OWNER_USER, OWNER_A, NOTE_ID, Map.of("ttlDays", 7));

        assertEquals(7, recovered.get("ttlDays"));
        assertEquals(3L, recovered.get("revision"));
        assertTrue(ChronoUnit.DAYS.between(Instant.now(), (Instant) recovered.get("expiresAt")) >= 6);
    }

    @Test
    void quotaAlsoRefusesOwnerBytesAboveOneMebibyte() {
        when(unitRepository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), eq("private"), any()))
                .thenReturn(1L);
        when(unitRepository.sumPayloadBytes(eq(ScratchpadService.OWNER_USER), eq(OWNER_A), any()))
                .thenReturn((long) ScratchpadService.MAX_TOTAL_BYTES - 1);

        CpApiException quota = assertThrows(CpApiException.class, () -> unitService.create(
                ScratchpadService.OWNER_USER, OWNER_A, null,
                Map.of("title", "t", "body", "two")));

        assertEquals("SCRATCHPAD_QUOTA_EXCEEDED", quota.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void recoverableListUsesTheOwnerAndRecoveryCutoff() {
        when(unitRepository.listRecoverable(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any(), any()))
                .thenReturn(List.of(note(
                        ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_B, 0)));

        List<Map<String, Object>> result = unitService.list(
                ScratchpadService.OWNER_USER, OWNER_A, null, true);

        assertEquals(1, result.size());
        verify(unitRepository).listRecoverable(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any(), any());
    }

    @Test
    void clientCannotChooseTheOwner() {
        CpApiException invalid = assertThrows(CpApiException.class, () -> unitService.create(
                ScratchpadService.OWNER_USER, OWNER_A, null,
                Map.of("title", "title", "body", "body",
                        "ownerPrincipalId", OWNER_B.toString())));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(unitRepository, never()).saveAndFlush(any());
    }

    @Test
    void adminReadIsInstanceScopedAuditedAndDoesNotRequireWorkspace() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_B, WORKSPACE_A, 0);
        when(unitRepository.findById(NOTE_ID)).thenReturn(Optional.of(note));
        when(unitAudit.recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_note", NOTE_ID.toString(), "reason=incident review"))
                .thenReturn(NOTE_ID);

        Map<String, Object> result = unitService.adminRead(
                NOTE_ID, "incident review", OWNER_A.toString());

        assertEquals("secret body", result.get("body"));
        verify(unitAudit).recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_note", NOTE_ID.toString(), "reason=incident review");
        verify(unitNotifications).insertSecurityAccess(
                eq(NOTE_ID), eq(OWNER_B), eq("instance_admin_access"), eq(OWNER_A), isNull(),
                eq("scratchpad_note"), eq(NOTE_ID.toString()), eq("incident review"),
                any(Instant.class));
        assertFalse(result.toString().contains("scratchpad_admin_read"));
    }

    @Test
    void adminReadRequiresReasonBeforeReadingOrAuditing() {
        CpApiException invalid = assertThrows(CpApiException.class,
                () -> unitService.adminRead(NOTE_ID, "  ", OWNER_A.toString()));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(unitRepository, never()).findById(any());
        verify(unitAudit, never()).recordDurableChange(
                anyString(), any(), anyString(), anyString(), anyString(), anyString());
        verify(unitNotifications, never()).insertSecurityAccess(
                any(), any(), anyString(), any(), any(), anyString(), anyString(), anyString(),
                any());
    }

    @Test
    void adminReadNoticeFailureWithholdsBodyAndLeavesNoNotice() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_B, WORKSPACE_A, 0);
        when(unitRepository.findById(NOTE_ID)).thenReturn(Optional.of(note));
        when(unitAudit.recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_note", NOTE_ID.toString(), "reason=incident review"))
                .thenReturn(NOTE_ID);
        when(unitNotifications.insertSecurityAccess(
                eq(NOTE_ID), eq(OWNER_B), eq("instance_admin_access"), eq(OWNER_A), isNull(),
                eq("scratchpad_note"), eq(NOTE_ID.toString()), eq("incident review"),
                any(Instant.class)))
                .thenThrow(new IllegalStateException("notice write failed"));

        assertThrows(IllegalStateException.class,
                () -> unitService.adminRead(NOTE_ID, "incident review", OWNER_A.toString()));
        verify(unitNotifications).insertSecurityAccess(
                eq(NOTE_ID), eq(OWNER_B), eq("instance_admin_access"), eq(OWNER_A), isNull(),
                eq("scratchpad_note"), eq(NOTE_ID.toString()), eq("incident review"),
                any(Instant.class));
    }

    @Test
    void adminReadAuditDetailIsMetadataOnly() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_B, WORKSPACE_A, 0);
        when(unitRepository.findById(NOTE_ID)).thenReturn(Optional.of(note));
        when(unitAudit.recordDurableChange(anyString(), isNull(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(NOTE_ID);

        unitService.adminRead(NOTE_ID, "incident review", OWNER_A.toString());

        verify(unitAudit).recordDurableChange(
                eq(OWNER_A.toString()), isNull(), eq("scratchpad_admin_read"),
                eq("scratchpad_note"), eq(NOTE_ID.toString()), contains("reason=incident review"));
        verify(unitAudit, never()).recordDurableChange(
                any(), any(), any(), any(), any(), contains("secret body"));
    }

    private static ScratchpadNote note(String ownerType, UUID owner, UUID contextWorkspace,
                                       long revision) {
        ScratchpadNote note = new ScratchpadNote();
        note.setId(NOTE_ID);
        note.setOwnerPrincipalType(ownerType);
        note.setOwnerPrincipalId(owner);
        note.setHomeScope(ScratchpadService.HOME_SCOPE_INSTANCE);
        note.setContextWorkspaceId(contextWorkspace);
        note.setScope("private");
        note.setTitle("title");
        note.setBody("secret body");
        note.setRevision(revision);
        note.setTtlDays((short) ScratchpadService.DEFAULT_TTL_DAYS);
        note.setExpiresAt(Instant.now().plus(1, ChronoUnit.DAYS));
        return note;
    }

    private static final String NOTE_BODY = "owner-note-body-2002";
    private static final String NOTE_SECRET = "owner-note-secret-2002";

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
        UUID noteId = insertNote();

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/scratchpad/notes/" + noteId + "/admin-read?reason=incident+review",
                null, adminToken, Map.class);
        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertEquals(NOTE_BODY + " " + NOTE_SECRET, read.getBody().get("body"));

        Map<?, ?> ownerPage = getJson("/api/v1/user-notifications/security-access", ownerToken);
        List<?> ownerItems = (List<?>) ownerPage.get("items");
        assertEquals(1, ownerItems.size());
        Map<?, ?> ownerNotice = (Map<?, ?>) ownerItems.getFirst();
        assertEquals("instance_admin_access", ownerNotice.get("notificationType"));
        assertEquals("scratchpad_note", ownerNotice.get("resourceType"));
        assertEquals(noteId.toString(), ownerNotice.get("resourceId"));
        assertTrue(ownerNotice.get("reason").toString().contains("incident"));
        assertFalse(ownerPage.toString().contains(NOTE_BODY));
        assertFalse(ownerPage.toString().contains(NOTE_SECRET));

        Map<?, ?> actorPage = getJson("/api/v1/user-notifications/security-access", adminToken);
        List<?> actorItems = (List<?>) actorPage.get("items");
        assertFalse(actorItems.toString().contains(noteId.toString()));

        String auditDetail = integrationJdbc.queryForObject("""
                SELECT details FROM audit_logs
                WHERE action = 'scratchpad_admin_read' AND resource_id = ?
                """, String.class, noteId.toString());
        assertFalse(auditDetail.contains(NOTE_BODY));
        assertFalse(auditDetail.contains(NOTE_SECRET));
    }

    @Test
    void adminReadNoticeFailureRollsBackAuditAndWithholdsBody() {
        UUID noteId = insertNote();
        integrationJdbc.execute("""
                CREATE FUNCTION task2002_reject_admin_notice() RETURNS trigger AS $$
                BEGIN
                    IF NEW.audit_log_id IS NOT NULL THEN
                        RAISE EXCEPTION 'task2002 notice persistence failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        integrationJdbc.execute("""
                CREATE TRIGGER task2002_reject_admin_notice
                BEFORE INSERT ON human_notifications
                FOR EACH ROW EXECUTE FUNCTION task2002_reject_admin_notice()
                """);
        try {
            ResponseEntity<String> read = exchangeLenient(HttpMethod.GET,
                    "/api/v1/scratchpad/notes/" + noteId
                            + "/admin-read?reason=incident+review",
                    adminToken, String.class);
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, read.getStatusCode());
            assertFalse(String.valueOf(read.getBody()).contains(NOTE_BODY));
            assertFalse(String.valueOf(read.getBody()).contains(NOTE_SECRET));
            Integer auditRows = integrationJdbc.queryForObject("""
                    SELECT COUNT(*) FROM audit_logs
                    WHERE action = 'scratchpad_admin_read' AND resource_id = ?
                    """, Integer.class, noteId.toString());
            assertEquals(0, auditRows);
            Integer noticeRows = integrationJdbc.queryForObject("""
                    SELECT COUNT(*) FROM human_notifications
                    WHERE security_resource_type = 'scratchpad_note'
                      AND security_resource_id = ?
                    """, Integer.class, noteId.toString());
            assertEquals(0, noticeRows);
        } finally {
            integrationJdbc.execute(
                    "DROP TRIGGER task2002_reject_admin_notice ON human_notifications");
            integrationJdbc.execute("DROP FUNCTION task2002_reject_admin_notice()");
        }
        assertTrue(integrationNotifications.securityAccessPage(ownerId, false, null, 10).stream()
                .noneMatch(row -> noteId.toString().equals(row.resourceId())));
    }

    @Test
    void adminReadAgentNoteNotifiesTheAccountableHumanOwner() {
        UUID agentId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO agent_principals (
                    id, name, created_by_user_id, agent_owner_user_id, data_partition
                ) VALUES (?, ?, CAST(? AS UUID), ?, 'principal')
                """, agentId, "task2002-agent-" + agentId.toString().substring(0, 8),
                ownerId.toString(), ownerId);
        UUID noteId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO scratchpad_notes (
                    id, owner_principal_type, owner_principal_id, home_scope,
                    context_workspace_id, title, body, expires_at
                ) VALUES (?, 'agent_principal', ?, 'instance', NULL, ?, ?, now() + interval '7 days')
                """, noteId, agentId, "agent-title-2002", NOTE_BODY + " " + NOTE_SECRET);

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/scratchpad/notes/" + noteId + "/admin-read?reason=agent+incident",
                null, adminToken, Map.class);
        assertEquals(HttpStatus.OK, read.getStatusCode());

        Map<?, ?> ownerPage = getJson("/api/v1/user-notifications/security-access", ownerToken);
        List<?> items = (List<?>) ownerPage.get("items");
        Map<?, ?> notice = items.stream()
                .map(Map.class::cast)
                .filter(item -> noteId.toString().equals(item.get("resourceId")))
                .findFirst()
                .orElseThrow();
        assertEquals("instance_admin_access", notice.get("notificationType"));
        assertEquals("scratchpad_note", notice.get("resourceType"));
        assertFalse(ownerPage.toString().contains(NOTE_BODY));
        assertFalse(ownerPage.toString().contains(NOTE_SECRET));
        assertEquals(0, integrationJdbc.queryForObject("""
                SELECT COUNT(*) FROM human_notifications WHERE recipient_user_id = ?
                """, Integer.class, agentId));
    }

    private UUID insertNote() {
        String title = "title-2002";
        String body = NOTE_BODY + " " + NOTE_SECRET;
        UUID noteId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO scratchpad_notes (
                    id, owner_principal_type, owner_principal_id, home_scope,
                    context_workspace_id, title, body, expires_at
                ) VALUES (?, 'user', ?, 'instance', NULL, ?, ?, now() + interval '7 days')
                """, noteId, ownerId, title, body);
        return noteId;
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

    private <T> ResponseEntity<T> exchangeLenient(HttpMethod method, String path, String token,
                                                  Class<T> responseType) {
        restClient.setLenientStatusHandling(true);
        try {
            return exchange(method, path, null, token, responseType);
        } finally {
            restClient.setLenientStatusHandling(true);
        }
    }
}
