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

/**
 * task-1383：`AgentRunTokenService.revokeForRun` 的时钟差回归（真 PG，不用环境抖动当判据）。
 *
 * <p>根因（task-1383 实测）：{@code issue()} 的 {@code issued_at} 取自 **JVM 时钟**，而
 * {@code revokeForRun()} 用的是 **数据库 {@code CURRENT_TIMESTAMP}**。Docker Desktop 下测试 PG 的
 * 时钟比 JVM 慢（实测 −2597 ms，见 {@code ClockSkewProbeTest}），于是一次**顺序**的
 * issue→revoke 也会让 {@code revoked_at} 落在 {@code issued_at} 之前，撞 V190 的
 * {@code ck_agent_run_tokens_revoke_after_issue}。这不是「偶发」，是两钟不一致的必然结果。
 *
 * <p>本类不用真实时钟差（那取决于机器），而是**确定性地**把 {@code issued_at} 推到数据库时钟的
 * 未来 5 秒来模拟「JVM 领先 DB」，因此：
 * <ul>
 *   <li>{@link #rawCurrentTimestampStillViolatesTheInvariant()} 用**修复前的那条 SQL** 断言约束
 *       仍会红 —— 这是「改前必红」的反证，且它证明下面的绿不是因为约束不存在；</li>
 *   <li>{@link #revokeClampsToIssueStampSoTheInvariantHolds()} 调真服务，断言撤销落在签发之后。</li>
 * </ul>
 */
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

        // 确定性模拟「JVM 时钟领先 DB 时钟」：issued_at 落在数据库时间的未来，revoked_at 取 now() 必然更早。
        jdbcTemplate.update("update agent_run_tokens set issued_at = CURRENT_TIMESTAMP + interval '5 seconds',"
                + " expires_at = CURRENT_TIMESTAMP + interval '1 day' where run_id = ?", runId);
        return new Fixture(user.getId(), workspace.getId(), session.getId(), runId);
    }

    @Test
    void rawCurrentTimestampStillViolatesTheInvariant() {
        Fixture f = fixture();

        // 修复前的写法：CURRENT_TIMESTAMP 会早于 issued_at ⇒ V190 的 CHECK 必须拦（证明约束真的在生效）。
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
