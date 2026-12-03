package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;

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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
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
    void humanListIsPrincipalOwnedAndSpansWorkspaceContexts() {
        when(repository.listOwned(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any()))
                .thenReturn(List.of(
                        note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 0),
                        note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_B, 0)));

        List<Map<String, Object>> result = service.list(
                ScratchpadService.OWNER_USER, OWNER_A, null, false);

        assertEquals(2, result.size());
        assertEquals("instance", result.getFirst().get("homeScope"));
        verify(repository).listOwned(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any());
    }

    @Test
    void agentReadRejectsANoteFromAnotherWorkspaceContext() {
        when(repository.findOwned(eq(NOTE_ID), eq(ScratchpadService.OWNER_AGENT_PRINCIPAL),
                eq(OWNER_A), any()))
                .thenReturn(Optional.of(note(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A, 0)));

        CpApiException missing = assertThrows(CpApiException.class,
                () -> service.readAgent(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL,
                        OWNER_A, WORKSPACE_B, NOTE_ID.toString()));

        assertEquals("SCRATCHPAD_NOTE_NOT_FOUND", missing.getCode());
    }

    @Test
    void agentSearchAlwaysPassesTheCurrentWorkspaceContext() {
        when(repository.searchOwned(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq(WORKSPACE_A),
                any(), eq("draft"), any(Pageable.class)))
                .thenReturn(List.of(note(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A, 0)));

        List<Map<String, Object>> result = service.searchAgent(
                ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, WORKSPACE_A,
                Map.of("query", "draft"));

        assertEquals(1, result.size());
        verify(repository).searchOwned(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq(WORKSPACE_A),
                any(), eq("draft"), any(Pageable.class));
    }

    @Test
    void sameUuidAcrossPrincipalTypesRemainsIsolated() {
        when(repository.findOwned(eq(NOTE_ID), eq(ScratchpadService.OWNER_AGENT_PRINCIPAL),
                eq(OWNER_A), any())).thenReturn(Optional.empty());

        CpApiException missing = assertThrows(CpApiException.class,
                () -> service.read(
                        ScratchpadService.OWNER_AGENT_PRINCIPAL, OWNER_A, NOTE_ID));

        assertEquals("SCRATCHPAD_NOTE_NOT_FOUND", missing.getCode());
    }

    @Test
    void staleRevisionReturnsConflictWithoutSaving() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_A, 4);
        when(repository.findOwnedForUpdate(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any()))
                .thenReturn(Optional.of(note));

        CpApiException conflict = assertThrows(CpApiException.class, () -> service.update(
                ScratchpadService.OWNER_USER, OWNER_A, NOTE_ID, 3, null,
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
                ScratchpadService.OWNER_USER, OWNER_A, null,
                Map.of("title", "title", "body", "body")));

        assertEquals("SCRATCHPAD_QUOTA_EXCEEDED", quota.getCode());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void creationSetsInstanceHomeAndKeepsWorkspaceAsContextOnly() {
        when(repository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL), eq(OWNER_A), eq("private"), any()))
                .thenReturn(0L);
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> created = service.create(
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
        verify(jdbcTemplate).query(anyString(),
                any(org.springframework.jdbc.core.ResultSetExtractor.class),
                eq(ScratchpadService.OWNER_AGENT_PRINCIPAL + ":" + OWNER_A));
    }

    @Test
    void creationUsesTheRequestedTtlAndDefaultsToSevenDays() {
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> created = service.create(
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
        when(repository.findOwnedForUpdate(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any()))
                .thenReturn(Optional.of(note));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> updated = service.update(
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
        when(repository.findOwnedForRecoveryForUpdate(
                eq(NOTE_ID), eq(ScratchpadService.OWNER_USER), eq(OWNER_A), any(), any()))
                .thenReturn(Optional.of(note));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        Map<String, Object> recovered = service.recover(
                ScratchpadService.OWNER_USER, OWNER_A, NOTE_ID, Map.of("ttlDays", 7));

        assertEquals(7, recovered.get("ttlDays"));
        assertEquals(3L, recovered.get("revision"));
        assertTrue(ChronoUnit.DAYS.between(Instant.now(), (Instant) recovered.get("expiresAt")) >= 6);
    }

    @Test
    void quotaAlsoRefusesOwnerBytesAboveOneMebibyte() {
        when(repository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), eq("private"), any()))
                .thenReturn(1L);
        when(repository.sumPayloadBytes(eq(ScratchpadService.OWNER_USER), eq(OWNER_A), any()))
                .thenReturn((long) ScratchpadService.MAX_TOTAL_BYTES - 1);

        CpApiException quota = assertThrows(CpApiException.class, () -> service.create(
                ScratchpadService.OWNER_USER, OWNER_A, null,
                Map.of("title", "t", "body", "two")));

        assertEquals("SCRATCHPAD_QUOTA_EXCEEDED", quota.getCode());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void recoverableListUsesTheOwnerAndRecoveryCutoff() {
        when(repository.listRecoverable(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any(), any()))
                .thenReturn(List.of(note(
                        ScratchpadService.OWNER_USER, OWNER_A, WORKSPACE_B, 0)));

        List<Map<String, Object>> result = service.list(
                ScratchpadService.OWNER_USER, OWNER_A, null, true);

        assertEquals(1, result.size());
        verify(repository).listRecoverable(
                eq(ScratchpadService.OWNER_USER), eq(OWNER_A), isNull(), any(), any());
    }

    @Test
    void clientCannotChooseTheOwner() {
        CpApiException invalid = assertThrows(CpApiException.class, () -> service.create(
                ScratchpadService.OWNER_USER, OWNER_A, null,
                Map.of("title", "title", "body", "body",
                        "ownerPrincipalId", OWNER_B.toString())));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void adminReadIsInstanceScopedAuditedAndDoesNotRequireWorkspace() {
        ScratchpadNote note = note(ScratchpadService.OWNER_USER, OWNER_B, WORKSPACE_A, 0);
        when(repository.findById(NOTE_ID)).thenReturn(Optional.of(note));

        Map<String, Object> result = service.adminRead(
                NOTE_ID, "incident review", OWNER_A.toString());

        assertEquals("secret body", result.get("body"));
        verify(auditLogger).recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_note", NOTE_ID.toString(), "reason=incident review");
    }

    @Test
    void adminReadRequiresReasonBeforeReadingOrAuditing() {
        CpApiException invalid = assertThrows(CpApiException.class,
                () -> service.adminRead(NOTE_ID, "  ", OWNER_A.toString()));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(repository, never()).findById(any());
        verify(auditLogger, never()).recordDurableChange(
                anyString(), any(), anyString(), anyString(), anyString(), anyString());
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
}
