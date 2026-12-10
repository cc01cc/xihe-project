package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** D-2002: the one admission predicate — principal state plus optional workspace reach. */
class AgentAvailabilityGuardTest {

    private static final UUID WORKSPACE = UUID.randomUUID();

    private AgentPrincipalRepository principals;
    private WorkspaceAgentRepository workspaceAgents;
    private GrantPresetBindingRepository roleBindings;
    private AgentAvailabilityGuard guard;

    @BeforeEach
    void setUp() {
        principals = mock(AgentPrincipalRepository.class);
        workspaceAgents = mock(WorkspaceAgentRepository.class);
        roleBindings = mock(GrantPresetBindingRepository.class);
        guard = new AgentAvailabilityGuard(principals, workspaceAgents, roleBindings);
        when(workspaceAgents.findById(any())).thenReturn(Optional.empty());
        when(roleBindings.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                any(), any(), any(), any())).thenReturn(false);
    }

    @Test
    void disabledRowIsAConflictAndMissingRowIs404() {
        UUID id = UUID.randomUUID();
        AgentPrincipal disabled = principal(id);
        disabled.setDisabledAt(Instant.now());
        when(principals.findById(id)).thenReturn(Optional.of(disabled));

        CpApiException conflict = assertThrows(CpApiException.class, () -> guard.requireActive(id));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("AGENT_PRINCIPAL_DISABLED", conflict.getCode());
        assertFalse(guard.isActive(id));

        UUID unknown = UUID.randomUUID();
        when(principals.findById(unknown)).thenReturn(Optional.empty());
        CpApiException missing = assertThrows(CpApiException.class, () -> guard.requireActive(unknown));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatus());
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", missing.getCode());
    }

    @Test
    void workspaceReachAcceptsAnExplicitBinding() {
        UUID id = UUID.randomUUID();
        when(principals.findById(id)).thenReturn(Optional.of(principal(id)));
        when(workspaceAgents.findById(new WorkspaceAgentId(id, WORKSPACE)))
                .thenReturn(Optional.of(mock(WorkspaceAgent.class)));

        assertDoesNotThrow(() -> guard.requireActiveBinding(id, WORKSPACE));
        assertTrue(guard.isActiveBinding(id, WORKSPACE));
    }

    @Test
    void workspaceReachAlsoAcceptsARoleBinding() {
        UUID id = UUID.randomUUID();
        when(principals.findById(id)).thenReturn(Optional.of(principal(id)));
        when(roleBindings.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, id, "workspace", WORKSPACE))
                .thenReturn(true);

        assertDoesNotThrow(() -> guard.requireActiveBinding(id, WORKSPACE));
    }

    @Test
    void unboundWorkspaceIsForbiddenAndNullWorkspaceStaysInstanceScoped() {
        UUID id = UUID.randomUUID();
        when(principals.findById(id)).thenReturn(Optional.of(principal(id)));

        CpApiException forbidden = assertThrows(CpApiException.class,
                () -> guard.requireActiveBinding(id, WORKSPACE));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());
        assertEquals("FORBIDDEN", forbidden.getCode());
        assertFalse(guard.isActiveBinding(id, WORKSPACE));

        assertDoesNotThrow(() -> guard.requireActiveBinding(id, null));
        assertTrue(guard.isActiveBinding(id, null));
    }

    private static AgentPrincipal principal(UUID id) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(id);
        principal.setAgentOwnerUserId(UUID.randomUUID());
        return principal;
    }
}
