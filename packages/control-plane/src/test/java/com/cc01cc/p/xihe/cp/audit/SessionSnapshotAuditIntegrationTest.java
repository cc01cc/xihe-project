package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionSnapshotAuditIntegrationTest extends AbstractIntegrationTest {
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private SessionSnapshotAudit audit;
    private int rows() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ?", Integer.class,
                SessionSnapshotAudit.ACTION);
        return count == null ? 0 : count;
    }
    @Test
    void oneRowPerFrozenSessionWithEnforcementNoneQueryable() {
        int before = rows();
        UUID userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username) VALUES (?, ?, ?, ?)",
                userId, userId + "@task542.test", "x", "task542-" + userId.toString().substring(0, 8));
        Session session = new Session(null, userId.toString(), "t");
        session.setId(UUID.randomUUID());
        audit.frozen(session.getId(), session.getWorkspaceId(), session.getUserId());
        assertEquals(0, audit.failureCount(), "fail-open 吞掉的写失败必须在这里露出来（计数=0 才说明真写成功）");
        assertEquals(before + 1, rows(), "一次冻结只增 1 行（不是 0 行、也不是每次访问一行）");
        List<String> details = jdbc.queryForList(
                "SELECT details FROM audit_logs WHERE action = ? AND resource_id = ?", String.class,
                SessionSnapshotAudit.ACTION, session.getId().toString());
        assertEquals(1, details.size(), "该会话恰好一条快照审计");
        String detail = details.get(0);
        assertNotNull(detail);
        assertTrue(detail.contains("enforcement=none"), "enforcement=none 必须可查");
        assertTrue(detail.contains("roots=0"), "无工作区时根数量照实记 0，不填空值");
        assertTrue(detail.contains("executionMode=unknown"), "查不到执行模式就记 unknown");
        assertTrue(detail.contains(SessionSnapshotAudit.SCOPE_GAP_NOTE), "缺口声明必须在记录里");
        Runnable noop = () -> { };
        noop.run();
    }
}
