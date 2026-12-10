package com.cc01cc.p.xihe.cp.chat.service;


import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.policy.SessionConfigWriteGuard;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-2207: toolMode derivation, freeze document and the revision fence. */
class SessionGrantServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID USER = UUID.randomUUID();
    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID PRINCIPAL = UUID.randomUUID();

    private final SessionGrantRepository grants = mock(SessionGrantRepository.class);
    private final ChatRunGrantRepository runGrants = mock(ChatRunGrantRepository.class);
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final SessionService sessionService = mock(SessionService.class);
    private final SessionConfigWriteGuard writeGuard = mock(SessionConfigWriteGuard.class);
    private final SessionGrantPools pools = mock(SessionGrantPools.class);
    private final SessionGrantValidator validator = mock(SessionGrantValidator.class);
    private final AuditLogger audit = mock(AuditLogger.class);

    private final SessionGrantService service = new SessionGrantService(grants, runGrants, sessions,
            sessionService, writeGuard, pools, validator, audit, JSON);
    private final SessionGrantContinuationService continuation =
            new SessionGrantContinuationService(runGrants);

    @Test
    void noWorkspaceDerivesNone() {
        assertEquals("none", service.effectiveToolMode("s", USER.toString(), null).mode());
        assertEquals("no_workspace", service.effectiveToolMode("s", USER.toString(), null).source());
    }

    @Test
    void workspaceDefaultPoolDerivesWorkspace() {
        Session session = session();
        when(sessionService.requireCurrent(session.getId().toString(), USER.toString(),
                WORKSPACE.toString())).thenReturn(session);
        when(grants.findById(session.getId())).thenReturn(Optional.empty());
        stubEmptyGrant(session);
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of("github"));

        SessionGrantService.ToolModeResolution mode =
                service.effectiveToolMode(session.getId().toString(), USER.toString(), WORKSPACE.toString());
        assertEquals("workspace", mode.mode());
        assertEquals("workspace", mode.source());
    }

    @Test
    void explicitEmptyGrantKeepsTheWorkspaceBuiltinFace() {
        Session session = session();
        SessionGrantRow row = new SessionGrantRow();
        row.setSessionId(session.getId());
        row.setRevision(2);
        row.setMcpServers(JSON.createArrayNode());
        row.setToolNames(JSON.createArrayNode());
        row.setSkillIds(JSON.createArrayNode());
        row.setCredentialIds(JSON.createArrayNode());
        when(sessionService.requireCurrent(session.getId().toString(), USER.toString(),
                WORKSPACE.toString())).thenReturn(session);
        when(grants.findById(session.getId())).thenReturn(Optional.of(row));
        stubEmptyGrant(session);
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of("github"));

        SessionGrantService.ToolModeResolution mode =
                service.effectiveToolMode(session.getId().toString(), USER.toString(), WORKSPACE.toString());
        assertEquals("workspace", mode.mode());
        assertEquals("session_grant", mode.reason());
    }

    @Test
    void emptyExternalPoolsKeepTheWorkspaceBuiltinFace() {
        Session session = session();
        when(sessionService.requireCurrent(session.getId().toString(), USER.toString(),
                WORKSPACE.toString())).thenReturn(session);
        when(grants.findById(session.getId())).thenReturn(Optional.empty());
        stubEmptyGrant(session);
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of());

        SessionGrantService.ToolModeResolution mode =
                service.effectiveToolMode(session.getId().toString(), USER.toString(), WORKSPACE.toString());
        assertEquals("workspace", mode.mode());
        assertEquals("workspace", mode.source());
    }

    @Test
    void writeRejectsStaleRevision() {
        Session session = session();
        SessionGrantRow row = new SessionGrantRow();
        row.setSessionId(session.getId());
        row.setRevision(3);
        when(sessionService.requireReadable(session.getId().toString(), USER.toString(),
                WORKSPACE.toString())).thenReturn(session);
        when(grants.findById(session.getId())).thenReturn(Optional.of(row));

        CpApiException failure = assertThrows(CpApiException.class, () -> service.write(
                session.getId().toString(), USER.toString(), WORKSPACE.toString(),
                new SessionGrantService.Selection(null, null, null, null), "2"));
        assertEquals("SESSION_GRANT_STALE", failure.getCode());
        verify(grants, never()).save(any());
    }

    @Test
    void writeDelegatesBoundsToValidator() {
        Session session = session();
        when(sessionService.requireReadable(session.getId().toString(), USER.toString(),
                WORKSPACE.toString())).thenReturn(session);
        when(grants.findById(session.getId())).thenReturn(Optional.empty());
        stubEmptyGrant(session);
        org.mockito.Mockito.doThrow(new CpApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "TOOL_GRANT_OUT_OF_BOUNDS", "ghost"))
                .when(validator).validate(org.mockito.ArgumentMatchers.eq(session),
                        any(), any());

        CpApiException failure = assertThrows(CpApiException.class, () -> service.write(
                session.getId().toString(), USER.toString(), WORKSPACE.toString(),
                new SessionGrantService.Selection(List.of("ghost"), null, null, null), "0"));
        assertEquals("TOOL_GRANT_OUT_OF_BOUNDS", failure.getCode());
        verify(grants, never()).save(any());
    }

    @Test
    void freezeWritesTheResolvedDocument() {
        Session session = session();
        when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
        when(grants.findById(session.getId())).thenReturn(Optional.empty());
        when(runGrants.findById(any())).thenReturn(Optional.empty());
        stubEmptyGrant(session);
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of("github"));

        UUID run = UUID.randomUUID();
        SessionGrantService.FrozenGrant frozen =
                service.freezeForRun(run.toString(), session.getId().toString(), null);
        assertEquals(0L, frozen.revision());
        JsonNode document = frozen.document();
        assertEquals("github", document.path("mcpServers").get(0).asText());
        assertTrue(document.path("toolNames").isNull());
        assertEquals("workspace", document.path("sources").path("mcpServers").asText());

        ArgumentCaptor<ChatRunGrantRow> captor = ArgumentCaptor.forClass(ChatRunGrantRow.class);
        verify(runGrants).save(captor.capture());
        assertEquals(run, captor.getValue().getRunId());
        assertEquals(session.getId(), captor.getValue().getSessionId());
    }

    @Test
    void continuationInheritsTheSourceGrantVerbatim() {
        UUID childRun = UUID.randomUUID();
        UUID sourceRun = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        ChatRunGrantRow parent = new ChatRunGrantRow();
        parent.setRunId(sourceRun);
        parent.setSessionId(session);
        parent.setRevision(7);
        parent.setGrantDocument(JSON.readTree("""
                {"mcpServers":["github"],"toolNames":["read"],"skillIds":[],"credentialIds":[]}
                """));
        when(runGrants.findById(childRun)).thenReturn(Optional.empty());
        when(runGrants.findById(sourceRun)).thenReturn(Optional.of(parent));

        SessionGrantService.FrozenGrant inherited =
                continuation.inheritForRun(childRun.toString(), sourceRun.toString());

        assertEquals(session.toString(), inherited.sessionId());
        assertEquals(7, inherited.revision());
        assertEquals(parent.getGrantDocument(), inherited.document());
        ArgumentCaptor<ChatRunGrantRow> captor = ArgumentCaptor.forClass(ChatRunGrantRow.class);
        verify(runGrants).save(captor.capture());
        assertEquals(childRun, captor.getValue().getRunId());
        assertEquals(parent.getGrantDocument(), captor.getValue().getGrantDocument());
    }

    @Test
    void frozenLimitsNarrowToolsAndCredentials() {
        String runId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        ChatRunGrantRow row = new ChatRunGrantRow();
        row.setRunId(UUID.fromString(runId));
        row.setSessionId(UUID.fromString(sessionId));
        row.setRevision(1);
        row.setGrantDocument(JSON.readTree("""
                {"mcpServers":["github"],"toolNames":["read"],"templateToolNames":null,
                 "skillIds":[],"credentialIds":["00000000-0000-4000-8000-000000000001"]}
                """));
        when(runGrants.findById(UUID.fromString(runId))).thenReturn(Optional.of(row));

        SessionGrantService.GrantLimits limits = service.limits(runId, sessionId).orElseThrow();
        assertTrue(limits.restricted());
        assertTrue(service.allowsTool(limits, "read", "github"));
        assertFalse(service.allowsTool(limits, "write", "github"));
        assertFalse(service.allowsTool(limits, "read", "slack"));
        assertFalse(service.allowsTool(limits, "read", null));
        assertFalse(service.allowsSkill(limits, UUID.randomUUID()));
        assertTrue(service.allowsCredential(limits,
                UUID.fromString("00000000-0000-4000-8000-000000000001")));
        assertFalse(service.allowsCredential(limits, UUID.randomUUID()));
    }

    @Test
    void runBoundCallWithoutFrozenGrantFailsClosed() {
        String runId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        when(runGrants.findById(UUID.fromString(runId))).thenReturn(Optional.empty());

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.limits(runId, sessionId));

        assertEquals("SESSION_GRANT_NOT_FROZEN", failure.getCode());
        verify(grants, never()).findById(any());
    }

    private void stubEmptyGrant(Session session) {
        when(pools.sessionPrincipal(session)).thenReturn(PRINCIPAL);
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of());
        when(pools.boundSkillIds(PRINCIPAL, USER, WORKSPACE)).thenReturn(List.of());
        when(pools.skillsAfterTemplateBaseline(List.of(), PRINCIPAL, USER, WORKSPACE))
                .thenReturn(List.of());
        when(pools.toolBaseline(PRINCIPAL)).thenReturn(
                new SessionGrantPools.ToolBaseline(Set.of(), Set.of(), false, false));
        when(pools.usableCredentialIds(PRINCIPAL, USER.toString(), WORKSPACE)).thenReturn(List.of());
    }

    private static Session session() {
        Session session = new Session();
        session.setId(UUID.randomUUID());
        session.setUserId(USER.toString());
        session.setWorkspaceId(WORKSPACE.toString());
        return session;
    }
}
