package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * The three visibility states of a workspace-level binding: bound / creator / other.
 *
 * <p>A newly created agent principal has no ownerUserId (create does not auto-assign one) and no
 * workspace binding, while the bind endpoint requires the subject to be visible in the workspace —
 * and visibility is produced by the binding itself. The deadlock is resolved by widening visibility
 * (the creator may bind first) only; the atom gate still comes first, so being the creator never
 * substitutes for MANAGE_WORKSPACE_AGENTS.</p>
 */
class AgentPrincipalBindingAuthorityTest {

    private static final String ACTION_WORKSPACE = ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS;
    private static final String ACTION_INSTANCE = ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS;

    private RequesterAuthority requesterAuthority;
    private AgentPrincipalService agentPrincipalService;
    private AgentPrincipalRepository agentPrincipalRepository;
    private AgentPrincipalBindingAuthority authority;
    private UUID actor;
    private UUID principalId;
    private UUID workspaceId;

    @BeforeEach
    void setUp() {
        requesterAuthority = mock(RequesterAuthority.class);
        agentPrincipalService = mock(AgentPrincipalService.class);
        agentPrincipalRepository = mock(AgentPrincipalRepository.class);
        authority = new AgentPrincipalBindingAuthority(
                requesterAuthority, agentPrincipalService, agentPrincipalRepository);
        actor = UUID.randomUUID();
        principalId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
        TenantContext.setUserId(actor.toString());
    }

    @AfterEach
    void tearDown() {
        TenantContext.setUserId(null);
    }

    private AgentPrincipal principalCreatedBy(String createdBy) {
        // LEAD 2026-12-07: a null createdBy is a legitimate fixture shape (system/orphan agent);
        // UUID.fromString(null) throws before the authority is even exercised.
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(
                createdBy == null ? primaryUserId() : UUID.fromString(createdBy));
        principal.setName("bl352subject");
        principal.setCreatedByUserId(createdBy);
        return principal;
    }

    private UUID primaryUserId() {
        return actor;
    }

    private AgentPrincipalService.WorkspaceAgentView view(UUID id) {
        return new AgentPrincipalService.WorkspaceAgentView(
                id, "bl352subject", null, null, Instant.now(), AgentPrincipal.ORIGIN_USER,
                null, true, false, null, null,
                List.of(), "explicit", null, null);
    }

    private CpApiException expectProblem(HttpStatus status, String code) {
        return assertThrows(CpApiException.class, () -> authority.require(principalId.toString(), workspaceId.toString()));
    }

    @Test
    @DisplayName("instance tier：持有 MANAGE_AGENT_PRINCIPALS 且无 workspace 上下文 ⇒ 放行")
    void instanceTierIsEnoughWithoutWorkspace() {
        when(requesterAuthority.holdsActionAtom(ACTION_INSTANCE)).thenReturn(true);
        when(agentPrincipalRepository.findById(principalId))
                .thenReturn(java.util.Optional.of(principalCreatedBy(null)));

        var caller = authority.require(principalId.toString(), null);

        assertFalse(caller.instanceTier() == false, "instance tier must be reported");
        assertEquals(actor, caller.actorUuid());
    }

    @Test
    @DisplayName("bound：主体已绑定该工作区 ⇒ 放行")
    void boundPrincipalIsVisible() {
        when(requesterAuthority.holdsActionAtom(actor, ACTION_WORKSPACE, workspaceId)).thenReturn(true);
        when(agentPrincipalService.listWorkspaceAgents(anyString(), any(UUID.class)))
                .thenReturn(List.of(view(principalId)));

        var caller = authority.require(principalId.toString(), workspaceId.toString());

        assertEquals(workspaceId, caller.workspaceId());
    }

    @Test
    @DisplayName("creator：创建者即使未绑定也可见（BL-352 首绑权）")
    void creatorIsVisibleEvenWhenUnbound() {
        when(requesterAuthority.holdsActionAtom(actor, ACTION_WORKSPACE, workspaceId)).thenReturn(true);
        when(agentPrincipalService.listWorkspaceAgents(anyString(), any(UUID.class))).thenReturn(List.of());
        when(agentPrincipalRepository.findById(principalId))
                .thenReturn(java.util.Optional.of(principalCreatedBy(actor.toString())));

        var caller = authority.require(principalId.toString(), workspaceId.toString());

        assertEquals(principalId, caller.principalId());
    }

    @Test
    @DisplayName("其他 + 有原子但未绑定、非创建者 ⇒ 404（不放宽给同工作区其他管理员）")
    void nonCreatorUnboundIsNotFound() {
        when(requesterAuthority.holdsActionAtom(actor, ACTION_WORKSPACE, workspaceId)).thenReturn(true);
        when(agentPrincipalService.listWorkspaceAgents(anyString(), any(UUID.class))).thenReturn(List.of());
        when(agentPrincipalRepository.findById(principalId))
                .thenReturn(java.util.Optional.of(principalCreatedBy(UUID.randomUUID().toString())));

        CpApiException exception = expectProblem(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND");
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", exception.getCode());
    }

    @Test
    @DisplayName("creator 但无 MANAGE_WORKSPACE_AGENTS ⇒ 403（原子门在前，创建者不是特权）")
    void creatorWithoutAtomIsForbidden() {
        when(requesterAuthority.holdsActionAtom(actor, ACTION_WORKSPACE, workspaceId)).thenReturn(false);
        when(requesterAuthority.holdsActionAtom(ACTION_INSTANCE)).thenReturn(false);

        CpApiException exception = expectProblem(HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertEquals("FORBIDDEN", exception.getCode());
    }
}
