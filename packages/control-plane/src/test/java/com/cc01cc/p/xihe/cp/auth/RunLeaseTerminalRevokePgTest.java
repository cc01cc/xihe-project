package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.ChatRunTerminalService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-2281: the terminal transaction is the authoritative Lease revocation.
 * Runs on PostgreSQL because H2 cannot express the terminal service's SQL.
 */
class RunLeaseTerminalRevokePgTest extends AbstractIntegrationTest {

    @Autowired private AgentRunTokenService leases;
    @Autowired private ChatRunTerminalService terminalService;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionRepository sessions;
    @Autowired private UserRepository users;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void terminalCommitRevokesAndASecondTerminalizationIsIdempotent() {
        String email = "lease-terminal-" + UUID.randomUUID() + "@test.com";
        restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Lease Terminal"),
                AuthResponse.class);
        User user = users.findByEmail(email).orElseThrow();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(user.getId());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(),
                WorkspaceRole.OWNER);

        UUID sessionId = UUID.randomUUID();
        Session session = new Session(workspace.getId().toString(), user.getId().toString(),
                "lease terminal");
        session.setId(sessionId);
        session.setConfigSnapshot(new ObjectMapper().createObjectNode());
        sessions.saveAndFlush(session);

        UUID runId = UUID.randomUUID();
        chatRuns.saveAndFlush(new ChatRun(runId.toString(), sessionId.toString(),
                user.getId().toString(), workspace.getId().toString(), "idem-" + runId,
                "0".repeat(64), "openai", "gpt-test", "none", "running"));

        AgentRunTokenService.IssuedToken issued = leases.issue(runId, sessionId,
                workspace.getId(), null, AgentRunTokenService.ISSUER_DISPATCH);
        assertEquals(AgentRunTokenService.Status.VALID, leases.verify(issued.token()).status());

        ChatRunTerminalService.TerminalResult first = terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(
                        runId.toString(), List.of("running"), "succeeded", "success",
                        null, null, 0, 0, ChatRunTerminalService.TerminalSource.STREAM, null));
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, first.outcome());
        assertEquals(AgentRunTokenService.Status.REVOKED, leases.verify(issued.token()).status());
        Object revokedAt = revokedAt(runId);
        assertNotNull(revokedAt);

        ChatRunTerminalService.TerminalResult second = terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(
                        runId.toString(), List.of("running"), "succeeded", "success",
                        null, null, 0, 0, ChatRunTerminalService.TerminalSource.STREAM, null));
        assertEquals(ChatRunTerminalService.Outcome.LOST, second.outcome());
        assertEquals(revokedAt, revokedAt(runId), "revocation is idempotent");
        assertEquals(0, leases.revokeForRun(runId));
    }

    private Object revokedAt(UUID runId) {
        List<Object> values = jdbc.queryForList(
                "select revoked_at from agent_run_tokens where run_id = ?", Object.class, runId);
        return values.isEmpty() ? null : values.get(0);
    }
}
