package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * task-1257: proves the H2 lane can actually drive a run to a terminal state.
 *
 * <p>Every other H2 class that touches {@code agent_run_tokens}
 * ({@code AgentRunTokenServiceTest}, {@code McpProxyRunContextTest}) creates the table itself in
 * {@code @BeforeEach}, so those two stay green with or without the {@code h2-schema.sql} shim —
 * they cannot detect a missing shim. This class deliberately does NOT create the table: it is the
 * test that goes red when the shim is removed, which is what the shim exists for.</p>
 *
 * <p>No {@code @Transactional} on purpose. {@code ChatRunTerminalService.terminalize} is
 * {@code REQUIRES_NEW}, so a test-managed outer transaction would suspend it into a separate
 * transaction that cannot see the uncommitted fixture rows and the call would answer
 * {@code NOT_FOUND} — a green run that never touched the table (the false-green shape this card is
 * meant to prevent). Seeding through the repositories commits each row, and the assertion below
 * reads the committed state, so a pass means the revocation was really written.</p>
 */
class ChatRunTerminalRevokesRunTokenTest extends AbstractH2Test {

    @Autowired private ChatRunTerminalService terminalService;
    @Autowired private AgentRunTokenService tokens;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionRepository sessions;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID sessionId;
    private UUID runId;

    @AfterEach
    void cleanup() {
        // No test transaction to roll back, so remove exactly this test's rows (random ids).
        if (runId != null) {
            jdbcTemplate.update("delete from agent_run_tokens where run_id = ?", runId);
            jdbcTemplate.update("delete from chat_runs where id = ?", runId);
        }
        if (sessionId != null) {
            jdbcTemplate.update("delete from sessions where id = ?", sessionId);
        }
    }

    @Test
    void terminalTransitionRevokesTheRunToken() {
        sessionId = UUID.randomUUID();
        runId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        Session session = new Session(workspaceId.toString(), userId.toString(), "task-1257 terminal shim");
        session.setId(sessionId);
        session.setConfigSnapshot(new ObjectMapper().createObjectNode());
        sessions.saveAndFlush(session);

        ChatRun run = new ChatRun(runId.toString(), sessionId.toString(), userId.toString(),
                workspaceId.toString(), "idem-" + runId, "0".repeat(64), "openai",
                "gpt-test", "none", "running");
        chatRuns.saveAndFlush(run);

        AgentRunTokenService.IssuedToken issued =
                tokens.issue(runId, sessionId, workspaceId, null, AgentRunTokenService.ISSUER_DISPATCH);
        assertNotNull(issued.token());
        assertEquals(1, revokedAtOfRun().size(), "issue must have written exactly one token row");
        assertNull(revokedAtOfRun().get(0), "precondition: a freshly issued token is not revoked");
        assertEquals(AgentRunTokenService.Status.VALID, tokens.verify(issued.token()).status());

        ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(
                        runId.toString(), List.of("running"), "succeeded", "success",
                        null, null, 0, 0,
                        ChatRunTerminalService.TerminalSource.STREAM, null));
        // NOT_FOUND/LOST would make the revocation assertion below vacuous, so assert the winner.
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, result.outcome());

        assertEquals(1, revokedAtOfRun().size(), "the token row must survive the terminal transition");
        assertNotNull(revokedAtOfRun().get(0),
                "terminalize must revoke the run credential inside the terminal transaction");
        assertEquals(AgentRunTokenService.Status.REVOKED, tokens.verify(issued.token()).status());
    }

    /**
     * `queryForObject` throws EmptyResultDataAccessException when there is no row, which would
     * conflate "no token row" with "row exists but not revoked". Returning the column list keeps
     * those two states distinguishable in the assertion message.
     */
    private java.util.List<Object> revokedAtOfRun() {
        return jdbcTemplate.queryForList(
                "select revoked_at from agent_run_tokens where run_id = ?", Object.class, runId);
    }
}
