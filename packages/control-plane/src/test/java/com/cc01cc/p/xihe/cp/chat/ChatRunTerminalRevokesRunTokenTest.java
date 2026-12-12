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
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, result.outcome());
        assertEquals(1, revokedAtOfRun().size(), "the token row must survive the terminal transition");
        assertNotNull(revokedAtOfRun().get(0),
                "terminalize must revoke the run credential inside the terminal transaction");
        assertEquals(AgentRunTokenService.Status.REVOKED, tokens.verify(issued.token()).status());
    }
    private java.util.List<Object> revokedAtOfRun() {
        return jdbcTemplate.queryForList(
                "select revoked_at from agent_run_tokens where run_id = ?", Object.class, runId);
    }
}
