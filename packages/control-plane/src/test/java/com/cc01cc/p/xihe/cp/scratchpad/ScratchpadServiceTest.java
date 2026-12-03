package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScratchpadServiceTest {

    private static final UUID OWNER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OWNER_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID WORKSPACE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID WORKSPACE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID NOTE_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private ScratchpadRepository repository;
    private JdbcTemplate jdbcTemplate;
    private AuditLogger auditLogger;
    private ScratchpadService service;

    @BeforeEach
    void setUp() {
        repository = mock(ScratchpadRepository.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        auditLogger = mock(AuditLogger.class);
        service = new ScratchpadService(repository, jdbcTemplate, auditLogger);
    }

    @Test
    void readIsScopedByOwnerTypeOwnerIdAndWorkspace() {
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), any())).thenReturn("");
        when(repository.findByIdAndOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfter(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), eq(WORKSPACE_A),
                eq("private"), any()))
                .thenReturn(Optional.empty());

        CpApiException missing = assertThrows(CpApiException.class,
                () -> service.read(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, NOTE_ID));

        assertEquals("SCRATCHPAD_NOTE_NOT_FOUND", missing.getCode());
        verify(repository).findByIdAndOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfter(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), eq(WORKSPACE_A),
                eq("private"), any());
    }

    @Test
    void sameUuidAcrossPrincipalTypesRemainsIsolated() {
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), any())).thenReturn("");
        when(repository.findByIdAndOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfter(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A),
                eq(WORKSPACE_A), eq("private"), any()))
                .thenReturn(Optional.empty());

        CpApiException missing = assertThrows(CpApiException.class,
                () -> service.read(ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A, NOTE_ID));

        assertEquals("SCRATCHPAD_NOTE_NOT_FOUND", missing.getCode());
    }

    @Test
    void staleRevisionReturnsConflictWithoutSaving() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 4);
        when(repository.findOwnedForUpdate(eq(NOTE_ID), eq(ScratchpadService.OWNER_USER),
                eq(OWNER_A), eq(WORKSPACE_A), any())).thenReturn(Optional.of(note));

        CpApiException conflict = assertThrows(CpApiException.class, () -> service.update(
                ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, NOTE_ID, 3,
                Map.of("revision", 3, "body", "updated")));

        assertEquals("SCRATCHPAD_CONFLICT", conflict.getCode());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void quotaRefusesTheNextNoteForTheSameOwner() {
        when(repository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), eq("private"), any()))
                .thenReturn((long) ScratchpadService.MAX_NOTES_PER_OWNER);

        CpApiException quota = assertThrows(CpApiException.class, () -> service.create(
                ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A,
                Map.of("title", "title", "body", "body")));

        assertEquals("SCRATCHPAD_QUOTA_EXCEEDED", quota.getCode());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void creationSetsPrivateScopeAndThirtyDayExpiry() {
        when(repository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq("private"), any()))
                .thenReturn(0L);
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> created = service.create(ScratchpadService.OWNER_AGENT_PRINCIPAL,
                OWNER_A, WORKSPACE_A, Map.of("title", "title", "body", "body"));

        assertEquals("private", created.get("scope"));
        assertEquals(OWNER_A, created.get("ownerPrincipalId"));
        assertEquals(WORKSPACE_A, created.get("workspaceId"));
        Instant expiresAt = (Instant) created.get("expiresAt");
        assertTrue(ChronoUnit.DAYS.between(Instant.now(), expiresAt) >= 29);
        verify(repository).countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq("private"), any());
        verify(jdbcTemplate).query(anyString(), any(org.springframework.jdbc.core.ResultSetExtractor.class),
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL + ":" + OWNER_A));
    }

    @Test
    void adminReadAuditsReasonAndReturnsNoteOnlyAfterExpiryAndWorkspaceChecks() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_B, WORKSPACE_A, 0);
        when(repository.findById(NOTE_ID)).thenReturn(Optional.of(note));

        Map<String, Object> result = service.adminRead(WORKSPACE_A, NOTE_ID, "incident review", OWNER_A.toString());

        assertEquals("secret body", result.get("body"));
        verify(auditLogger).recordDurableChange(OWNER_A.toString(), WORKSPACE_A.toString(),
                "scratchpad_admin_read", "scratchpad_note", NOTE_ID.toString(), "reason=incident review");
    }

    @Test
    void adminReadRequiresReasonBeforeReadingOrAuditing() {
        CpApiException invalid = assertThrows(CpApiException.class,
                () -> service.adminRead(WORKSPACE_A, NOTE_ID, "  ", OWNER_A.toString()));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(repository, never()).findById(any());
        verify(auditLogger, never()).recordDurableChange(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    private static ScratchpadNote note(String ownerType, UUID owner, UUID workspace, long revision) {
        ScratchpadNote note = new ScratchpadNote();
        note.setId(NOTE_ID);
        note.setOwnerPrincipalType(ownerType);
        note.setOwnerPrincipalId(owner);
        note.setWorkspaceId(workspace);
        note.setScope("private");
        note.setTitle("title");
        note.setBody("secret body");
        note.setRevision(revision);
        note.setExpiresAt(Instant.now().plus(1, ChronoUnit.DAYS));
        return note;
    }
}
