package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2209: explicit TO target binding.
 *
 * <p>Three states share one contract: the Session is created without a fake binding; an explicit
 * TO target resolves its OWN model; a target without a usable connection fails with that target's
 * name AFTER the user Message is durable, never as the session-level
 * {@code API_TYPE_REBIND_REQUIRED(partial_binding)} gate.</p>
 */
class TargetBindingIntegrationTest extends AbstractIntegrationTest {

    @Autowired private SessionService sessionService;
    @Autowired private ChatSubmissionService submissionService;
    @Autowired private SessionParticipantService participants;
    @Autowired private BranchPathService branchPathService;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ProviderConnectionRepository connections;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceAgentRepository workspaceAgents;
    @Autowired private UserRepository users;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private record Fixture(User user, Workspace workspace, AgentPrincipal principal,
                           ProviderConnection connection) {}

    private Fixture fixture(String prefix, boolean ready) {
        User user = users.save(new User(prefix + "-" + UUID.randomUUID() + "@test.com",
                "hash", prefix));
        Workspace workspace = workspaceFixture.createOwnedWorkspace(prefix + " Workspace",
                user.getId().toString());
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                connections, ProviderConnection.OWNER_USER, user.getId().toString(),
                "target-" + UUID.randomUUID());
        if (!ready) {
            connection.setStatus(ProviderConnection.STATUS_UNVERIFIED);
            connection = connections.saveAndFlush(connection);
        }
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(user.getId());
        principal.setName("WorkerA");
        principal.setCreatedByUserId(user.getId().toString());
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal.setDefaultModelProvider(connection.getProviderId());
        principal.setDefaultModelName("wire-model");
        principal = principals.saveAndFlush(principal);
        workspaceAgents.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        return new Fixture(user, workspace, principal, connection);
    }

    @BeforeEach
    void tenantForCreation() {
        // SessionService resolves the visible (not necessarily READY) connection through the
        // request tenant, exactly as the HTTP creation path does.
        TenantContext.clear();
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private Session createSession(Fixture fixture) {
        TenantContext.setUserId(fixture.user().getId().toString());
        TenantContext.setWorkspaceId(fixture.workspace().getId().toString());
        return sessionService.createAgentSession(fixture.user().getId().toString(),
                fixture.workspace().getId().toString(), "target binding", null, null, null,
                fixture.principal().getId().toString());
    }

    private ChatSubmissionService.Submission submit(Fixture fixture, Session session) {
        String participantId = participants.participantIdForPrincipal(
                session.getId(), fixture.principal().getId()).orElseThrow().toString();
        String delivery = "{\"to\":[\"" + participantId + "\"],\"cc\":[]}";
        String runId = UUID.randomUUID().toString();
        String branchId = branchPathService.ensureRootBranchId(session.getId().toString());
        return submissionService.create(runId, session.getId().toString(),
                fixture.user().getId().toString(), fixture.workspace().getId().toString(),
                branchId, "idem-" + runId, "request-hash", null, null, "none", null, null,
                "lease-owner", UUID.randomUUID().toString(), "hello WorkerA", "[]", List.of(),
                participantId, delivery);
    }

    @Test
    void unverifiedTargetKeepsTheMessageAndFailsByNameInsteadOfTheSessionGate() {
        Fixture fixture = fixture("target-unverified", false);
        Session session = createSession(fixture);

        assertNull(session.getProviderConnectionId(),
                "an UNVERIFIED connection is not persisted as a model binding");
        assertNotNull(session.getContextTemplateId(),
                "the request-template pin exists even while the connection is not ready");

        CpApiException refused = assertThrows(CpApiException.class,
                () -> submit(fixture, session));

        assertEquals("PROVIDER_REQUIRED", refused.getCode());
        assertTrue(refused.getMessage().contains("WorkerA"),
                "the refusal must name the TO target: " + refused.getMessage());
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM messages WHERE session_id = CAST(? AS UUID) AND role = 'USER'",
                Long.class, session.getId().toString()),
                "the user Message is durable before the target-scoped refusal");
        assertEquals("PROVIDER_REQUIRED", jdbcTemplate.queryForObject(
                "SELECT error_code FROM chat_runs WHERE session_id = CAST(? AS UUID)",
                String.class, session.getId().toString()),
                "the failed Run carries the target-scoped code");
    }

    @Test
    void readyTargetPinsTheTemplateAndCreatesTheRun() {
        Fixture fixture = fixture("target-ready", true);
        Session session = createSession(fixture);

        assertNull(session.getProviderConnectionId(),
                "the creation default is the target intent, never a Session-wide binding");
        assertNotNull(session.getContextTemplateId());

        ChatSubmissionService.Submission submission = submit(fixture, session);

        assertEquals(fixture.connection().getId().toString(),
                submission.run().getProviderConnectionId());
        assertEquals("wire-model", submission.run().getModel());
        assertNotNull(submission.userMessage());
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM messages WHERE session_id = CAST(? AS UUID) AND role = 'USER'",
                Long.class, session.getId().toString()));
    }
}
