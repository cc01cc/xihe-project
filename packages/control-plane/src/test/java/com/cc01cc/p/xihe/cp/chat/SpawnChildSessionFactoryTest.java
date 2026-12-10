package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1880: every targetSessionId reuse violation is refused before a child Run exists.
 *
 * <p>The real factory is unit-tested because the web of provenance checks (tree, workspace, owner,
 * kind, PRIMARY principal) is exactly the part that must not drift when the controller/coordinator
 * changes. Each refusal also has to leave an {@code agent_spawn_refused} audit row.</p>
 */
class SpawnChildSessionFactoryTest {

    private static final String WORKSPACE = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_WORKSPACE = "22222222-2222-4222-8222-222222222222";
    private static final String USER = "33333333-3333-4333-8333-333333333333";
    private static final String OTHER_USER = "44444444-4444-4444-8444-444444444444";
    private static final UUID ROOT = UUID.randomUUID();
    private static final UUID CHILD_PRINCIPAL = UUID.randomUUID();

    private final SessionRepository sessions = mock(SessionRepository.class);
    private final EntityManager entityManager = mock(EntityManager.class);
    private final SessionParticipantService participants = mock(SessionParticipantService.class);
    private final AgentPrincipalService agentPrincipals = mock(AgentPrincipalService.class);
    private final SessionConfigSnapshotService snapshots = mock(SessionConfigSnapshotService.class);
    private final SessionAllowedConfigService allowedConfig = mock(SessionAllowedConfigService.class);
    private final DelegationBudgetService budget = mock(DelegationBudgetService.class);
    private final SpawnAuditWriter audit = mock(SpawnAuditWriter.class);

    private final SpawnChildSessionFactory factory = new SpawnChildSessionFactory(sessions,
            entityManager, participants, agentPrincipals, snapshots, allowedConfig, budget, audit);

    private Session parent;
    private ChatRun parentRun;
    private Session target;
    private SpawnAgents.SpawnArguments arguments;

    @BeforeEach
    void setUp() {
        parent = session(WORKSPACE, USER, null);
        parentRun = new ChatRun(UUID.randomUUID().toString(), parent.getId().toString(), USER,
                WORKSPACE, "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test",
                "workspace", "running");
        target = session(WORKSPACE, USER, Session.KIND_SPAWN);
        arguments = new SpawnAgents.SpawnArguments("reuse child", null,
                target.getId().toString(), SpawnAgents.CONTEXT_MODE_CONTINUE, List.of(), null);
        when(sessions.findByIdForUpdate(target.getId())).thenReturn(Optional.of(target));
        when(budget.rootSessionIdOf(parent)).thenReturn(ROOT.toString());
        when(budget.rootSessionIdOf(target)).thenReturn(ROOT.toString());
        when(participants.defaultToPrincipalIdFor(target.getId()))
                .thenReturn(Optional.of(CHILD_PRINCIPAL));
    }

    @Test
    void resolvesAnExistingChildWhenEveryProvenanceCheckPasses() {
        assertSame(target, factory.resolveReuseTarget(target.getId().toString(), parent, parentRun,
                CHILD_PRINCIPAL.toString(), arguments));
    }

    @Test
    void refusesAnUnknownTarget() {
        UUID missing = UUID.randomUUID();
        assertRefused(missing.toString(), "SPAWN_TARGET_SESSION_NOT_FOUND",
                "target_session_not_found");
    }

    @Test
    void refusesAnArchivedTarget() {
        target.setArchived(true);
        assertRefused(target.getId().toString(), "SPAWN_TARGET_SESSION_ARCHIVED",
                "target_session_archived");
    }

    @Test
    void refusesTheParentItself() {
        when(sessions.findByIdForUpdate(parent.getId())).thenReturn(Optional.of(parent));
        assertRefused(parent.getId().toString(), "SPAWN_TARGET_IS_PARENT",
                "target_session_is_parent");
    }

    @Test
    void refusesANonSpawnSession() {
        target.setKind("fork");
        assertRefused(target.getId().toString(), "SPAWN_TARGET_NOT_CHILD",
                "target_session_not_spawn_child");
    }

    @Test
    void refusesAWorkspaceMismatch() {
        target.setWorkspaceId(OTHER_WORKSPACE);
        assertRefused(target.getId().toString(), "SPAWN_TARGET_OUT_OF_TREE",
                "target_session_owner_mismatch");
    }

    @Test
    void refusesAnOwnerMismatch() {
        target.setUserId(OTHER_USER);
        assertRefused(target.getId().toString(), "SPAWN_TARGET_OUT_OF_TREE",
                "target_session_owner_mismatch");
    }

    @Test
    void refusesAnOutOfTreeTarget() {
        when(budget.rootSessionIdOf(target)).thenReturn(UUID.randomUUID().toString());
        assertRefused(target.getId().toString(), "SPAWN_TARGET_OUT_OF_TREE",
                "target_session_out_of_tree");
    }

    @Test
    void refusesAnAgentPrincipalMismatch() {
        when(participants.defaultToPrincipalIdFor(target.getId()))
                .thenReturn(Optional.of(UUID.randomUUID()));
        assertRefused(target.getId().toString(), "SPAWN_TARGET_PRINCIPAL_MISMATCH",
                "target_principal_mismatch");
    }

    private void assertRefused(String targetId, String code, String auditReason) {
        CpApiException refused = assertThrows(CpApiException.class,
                () -> factory.resolveReuseTarget(targetId, parent, parentRun,
                        CHILD_PRINCIPAL.toString(), arguments));
        assertEquals(code, refused.getCode());
        verify(audit).refused(eq(parentRun), eq(arguments), eq(auditReason));
    }

    private static Session session(String workspaceId, String userId, String kind) {
        Session session = new Session(workspaceId, userId, "session");
        session.setId(UUID.randomUUID());
        session.setKind(kind);
        return session;
    }
}
