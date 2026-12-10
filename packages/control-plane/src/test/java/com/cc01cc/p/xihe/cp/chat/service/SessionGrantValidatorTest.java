package com.cc01cc.p.xihe.cp.chat.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-2207: an out-of-bounds Session selection is refused, never truncated. Each case names the
 * layer it violated so the UI can point at the right control.
 */
class SessionGrantValidatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID USER = UUID.randomUUID();
    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID PRINCIPAL = UUID.randomUUID();
    private static final UUID ALLOWED_SKILL = UUID.randomUUID();

    private final SessionGrantPools pools = mock(SessionGrantPools.class);
    private final AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
    private final SessionGrantValidator validator = new SessionGrantValidator(pools, principals);

    @Test
    void rejectsServerOutsideWorkspacePool() {
        Session session = session();
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of("github"));
        when(pools.sessionPrincipal(session)).thenReturn(PRINCIPAL);
        when(pools.toolBaseline(PRINCIPAL)).thenReturn(emptyBaseline());

        CpApiException failure = assertThrows(CpApiException.class, () -> validator.validate(
                session, new SessionGrantService.Selection(List.of("ghost"), null, null, null),
                List.of("ghost")));
        assertEquals("TOOL_GRANT_OUT_OF_BOUNDS", failure.getCode());
    }

    @Test
    void rejectsServerOutsideTemplateBaseline() {
        Session session = session();
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of("github", "slack"));
        when(pools.sessionPrincipal(session)).thenReturn(PRINCIPAL);
        when(pools.toolBaseline(PRINCIPAL)).thenReturn(
                new SessionGrantPools.ToolBaseline(Set.of("github"), Set.of(), true, false));

        CpApiException failure = assertThrows(CpApiException.class, () -> validator.validate(
                session, new SessionGrantService.Selection(List.of("slack"), null, null, null),
                List.of("slack")));
        assertEquals("AGENT_TEMPLATE_TOOL_BOUND_EXCEEDED", failure.getCode());
    }

    @Test
    void rejectsSkillOutsideBoundSet() {
        Session session = session();
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of());
        when(pools.sessionPrincipal(session)).thenReturn(PRINCIPAL);
        when(pools.toolBaseline(PRINCIPAL)).thenReturn(emptyBaseline());
        when(pools.boundSkillIds(PRINCIPAL, USER, WORKSPACE)).thenReturn(List.of(ALLOWED_SKILL));
        when(pools.skillsAfterTemplateBaseline(List.of(ALLOWED_SKILL), PRINCIPAL, USER, WORKSPACE))
                .thenReturn(List.of(ALLOWED_SKILL));

        UUID other = UUID.randomUUID();
        CpApiException failure = assertThrows(CpApiException.class, () -> validator.validate(
                session, new SessionGrantService.Selection(null, null, List.of(other), null),
                List.of()));
        assertEquals("SKILL_GRANT_OUT_OF_BOUNDS", failure.getCode());
    }

    @Test
    void rejectsCredentialOutsideUsableSet() {
        Session session = session();
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of());
        when(pools.sessionPrincipal(session)).thenReturn(PRINCIPAL);
        when(pools.toolBaseline(PRINCIPAL)).thenReturn(emptyBaseline());
        when(pools.usableCredentialIds(PRINCIPAL, USER.toString(), WORKSPACE)).thenReturn(List.of());

        CpApiException failure = assertThrows(CpApiException.class, () -> validator.validate(
                session, new SessionGrantService.Selection(null, null, null,
                        List.of(UUID.randomUUID())), List.of()));
        assertEquals("CREDENTIAL_GRANT_OUT_OF_BOUNDS", failure.getCode());
    }

    @Test
    void rejectsModelOutsidePrincipalAllowList() {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setAllowedModels(JSON.readTree("""
                [{"provider":"openai","model":"gpt-5"}]
                """));
        when(principals.findById(PRINCIPAL)).thenReturn(Optional.of(principal));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> validator.requireModelAllowed(PRINCIPAL.toString(), "openai", "gpt-9"));
        assertEquals("MODEL_NOT_ALLOWED_BY_PRINCIPAL", failure.getCode());
    }

    @Test
    void acceptsSelectionInsideEveryBound() {
        Session session = session();
        when(pools.workspacePool(WORKSPACE)).thenReturn(List.of("github"));
        when(pools.sessionPrincipal(session)).thenReturn(PRINCIPAL);
        when(pools.toolBaseline(PRINCIPAL)).thenReturn(emptyBaseline());
        when(pools.boundSkillIds(PRINCIPAL, USER, WORKSPACE)).thenReturn(List.of(ALLOWED_SKILL));
        when(pools.skillsAfterTemplateBaseline(List.of(ALLOWED_SKILL), PRINCIPAL, USER, WORKSPACE))
                .thenReturn(List.of(ALLOWED_SKILL));
        when(pools.usableCredentialIds(PRINCIPAL, USER.toString(), WORKSPACE))
                .thenReturn(List.of());

        assertDoesNotThrow(() -> validator.validate(session,
                new SessionGrantService.Selection(List.of("github"), null,
                        List.of(ALLOWED_SKILL), List.of()), List.of("github")));
    }

    private static SessionGrantPools.ToolBaseline emptyBaseline() {
        return new SessionGrantPools.ToolBaseline(Set.of(), Set.of(), false, false);
    }

    private static Session session() {
        Session session = new Session();
        session.setId(UUID.randomUUID());
        session.setUserId(USER.toString());
        session.setWorkspaceId(WORKSPACE.toString());
        return session;
    }
}
