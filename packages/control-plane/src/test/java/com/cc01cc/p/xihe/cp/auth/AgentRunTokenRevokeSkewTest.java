package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentRunTokenRevokeSkewTest extends AbstractIntegrationTest {
    @Autowired private UserRepository users;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private SessionRepository sessions;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private AgentRunTokenService tokens;
    @Autowired private JdbcTemplate jdbcTemplate;
    private record Fixture(UUID userId, UUID workspaceId, UUID sessionId, UUID runId) {}
    private Fixture fixture() {
        User user = users.save(new User("skew-" + UUID.randomUUID() + "@test.com", "hash", "Skew probe"));
        Workspace workspace = workspaces.saveAndFlush(
                TestDataFactory.directAttachWorkspace("skew-" + UUID.randomUUID().toString().substring(0, 8)));
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), "skew session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(new ObjectMapper().createObjectNode());
        sessions.saveAndFlush(session);
        UUID runId = UUID.randomUUID();
        chatRuns.saveAndFlush(new ChatRun(runId.toString(), session.getId().toString(), user.getId().toString(),
                workspace.getId().toString(), "idem-" + runId, "0".repeat(64), "openai", "gpt-test", "none", "running"));
        tokens.issue(runId, session.getId(), workspace.getId(), null, AgentRunTokenService.ISSUER_DISPATCH);
        jdbcTemplate.update("update agent_run_tokens set issued_at = CURRENT_TIMESTAMP + interval '5 seconds',"
                + " expires_at = CURRENT_TIMESTAMP + interval '1 day' where run_id = ?", runId);
        return new Fixture(user.getId(), workspace.getId(), session.getId(), runId);
    }
    @Test
    void rawCurrentTimestampStillViolatesTheInvariant() {
        Fixture f = fixture();
        assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update(
                "update agent_run_tokens set revoked_at = CURRENT_TIMESTAMP where run_id = ?", f.runId()),
                "the pre-fix SQL must still be rejected by ck_agent_run_tokens_revoke_after_issue");
    }
    @Test
    void revokeClampsToIssueStampSoTheInvariantHolds() {
        Fixture f = fixture();
        assertEquals(1, tokens.revokeForRun(f.runId()), "the run has exactly one live token to revoke");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "select count(*) from agent_run_tokens where run_id = ? and revoked_at < issued_at",
                        Integer.class, f.runId()),
                "revoked_at must never precede issued_at, even when the DB clock trails the JVM");
        assertEquals(1, jdbcTemplate.queryForObject(
                        "select count(*) from agent_run_tokens where run_id = ? and revoked_at = issued_at",
                        Integer.class, f.runId()),
                "with the DB clock behind, the revocation is clamped up to the issue stamp");
    }
}
