package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import tools.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentActingUserContextResolverPgTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private SessionRepository sessions;
    @Autowired private SessionParticipantRepository participants;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private AgentRunTokenService runTokens;
    @Autowired private AgentActingUserContextResolver resolver;
    @Autowired private AuditLogger auditLogger;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private User ownerA;
    private User ownerB;
    private Workspace workspace;
    private AgentPrincipal actingAgent;
    private Session sessionA;
    private Session sessionB;
    private AgentRunTokenService.IssuedToken tokenA;
    private AgentRunTokenService.IssuedToken tokenB;
    private AgentPrincipal otherActingAgent;
    private String auditResourceId;

    @BeforeEach
    void createRunContexts() {
        ownerA = createUser("acting-owner-a");
        ownerB = createUser("acting-owner-b");
        workspace = workspaceFixture.createOwnedWorkspace(
                "Acting-user context workspace", ownerA.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId(), ownerB.getId(), WorkspaceRole.VIEWER);

        actingAgent = createAgent("acting-agent", ownerA.getId());
        otherActingAgent = createAgent("other-acting-agent", ownerA.getId());
        sessionA = createSession(ownerA);
        sessionB = createSession(ownerB);
        tokenA = createRunToken(sessionA, ownerA, actingAgent);
        tokenB = createRunToken(sessionB, ownerB, actingAgent);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
        if (auditResourceId != null) {
            jdbc.update("DELETE FROM audit_logs WHERE action = ? AND resource_id = ?",
                    "acting_user_audit_test", auditResourceId);
        }
    }

    @Test
    void actingUserComesFromTheOwnerOfTheTokenBoundSession() {
        authenticate(tokenA);
        assertEquals(ownerA.getId(),
                resolver.resolveForPrincipal(actingAgent.getId()).orElseThrow().actingForUserId());

        authenticate(tokenB);
        assertEquals(ownerB.getId(),
                resolver.resolveForPrincipal(actingAgent.getId()).orElseThrow().actingForUserId());
    }

    @Test
    void durableAuditUsesTheVerifiedSessionOwnerIdentity() {
        authenticate(tokenA);
        UUID actingUserId = resolver.resolveForPrincipal(actingAgent.getId())
                .orElseThrow().actingForUserId();
        auditResourceId = UUID.randomUUID().toString();

        auditLogger.recordDurableChange(actingUserId.toString(), workspace.getId().toString(),
                "acting_user_audit_test", "agent_memory", auditResourceId,
                "result=allowed", actingUserId);

        UUID actorId = jdbc.queryForObject(
                "SELECT CAST(user_id AS UUID) FROM audit_logs WHERE action = ? AND resource_id = ?",
                UUID.class, "acting_user_audit_test", auditResourceId);
        UUID recordedActingUserId = jdbc.queryForObject(
                "SELECT on_behalf_of_user_id FROM audit_logs WHERE action = ? AND resource_id = ?",
                UUID.class, "acting_user_audit_test", auditResourceId);
        assertEquals(ownerA.getId(), actorId);
        assertEquals(ownerA.getId(), recordedActingUserId);
    }

    @Test
    void actingPrincipalMustMatchTheVerifiedRunPrincipal() {
        authenticate(tokenA);
        CpApiException denied = assertThrows(CpApiException.class,
                () -> resolver.resolveForPrincipal(otherActingAgent.getId()));

        assertEquals("ACTING_USER_CONTEXT_REQUIRED", denied.getCode());
    }

    @Test
    void actingUserDoesNotFallBackToAnUnauthenticatedOrCallerSuppliedIdentity() {
        SecurityContextHolder.clearContext();

        CpApiException denied = assertThrows(CpApiException.class,
                () -> resolver.resolveForPrincipal(actingAgent.getId()));

        assertEquals("ACTING_USER_CONTEXT_REQUIRED", denied.getCode());
    }

    @Test
    void tokenContextMustStillMatchItsPersistedSessionAndRun() {
        RunTokenContext verified = tokenA.context();
        RunTokenContext mismatched = new RunTokenContext(
                verified.tokenId(), verified.runId(), sessionB.getId(),
                verified.workspaceId(), verified.agentPrincipalId());
        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(mismatched));

        CpApiException denied = assertThrows(CpApiException.class,
                () -> resolver.resolveForPrincipal(actingAgent.getId()));

        assertEquals("ACTING_USER_CONTEXT_REQUIRED", denied.getCode());
    }

    @Test
    void principalPartitionKeepsTheExistingNonActingPath() {
        AgentPrincipal principalPartition = new AgentPrincipal();
        principalPartition.setName("principal-partition-agent");
        principalPartition.setCreatedByUserId(ownerA.getId().toString());
        principalPartition.setAgentOwnerUserId(ownerA.getId());
        principalPartition.setOrigin(AgentPrincipal.ORIGIN_USER);
        principalPartition.setDataPartition(AgentPrincipal.DATA_PARTITION_PRINCIPAL);
        principalPartition = principals.saveAndFlush(principalPartition);
        SecurityContextHolder.clearContext();

        assertFalse(resolver.resolveForPrincipal(principalPartition.getId()).isPresent());
    }

    private User createUser(String prefix) {
        return users.saveAndFlush(new User(
                prefix + "-" + UUID.randomUUID() + "@test.local", "hash", prefix));
    }

    private AgentPrincipal createAgent(String name, UUID ownerId) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setName(name);
        principal.setCreatedByUserId(ownerId.toString());
        principal.setAgentOwnerUserId(ownerId);
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        principal.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        return principals.saveAndFlush(principal);
    }

    private Session createSession(User owner) {
        Session session = new Session(
                workspace.getId().toString(), owner.getId().toString(), "Acting-user context");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        session = sessions.saveAndFlush(session);
        participants.saveAndFlush(new SessionParticipant(
                session.getId(), SessionParticipant.KIND_HUMAN, owner.getId(),
                SessionParticipant.ROLE_OWNER, 1,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_MUTED));
        participants.saveAndFlush(new SessionParticipant(
                session.getId(), SessionParticipant.KIND_AGENT, actingAgent.getId(),
                SessionParticipant.ROLE_PRIMARY, 10,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS));
        return session;
    }

    private AgentRunTokenService.IssuedToken createRunToken(
            Session session, User owner, AgentPrincipal principal) {
        UUID runId = UUID.randomUUID();
        ChatRun run = new ChatRun(runId.toString(), session.getId().toString(),
                owner.getId().toString(), workspace.getId().toString(),
                "acting-" + runId, "a".repeat(64), "test", "test", "none", "running");
        run.setAgentPrincipalId(principal.getId());
        chatRuns.saveAndFlush(run);
        return runTokens.issue(runId, session.getId(), workspace.getId(),
                principal.getId(), AgentRunTokenService.ISSUER_DISPATCH);
    }

    private static void authenticate(AgentRunTokenService.IssuedToken token) {
        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(token.context()));
    }
}
