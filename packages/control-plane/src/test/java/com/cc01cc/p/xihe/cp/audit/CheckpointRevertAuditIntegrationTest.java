package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class CheckpointRevertAuditIntegrationTest extends AbstractIntegrationTest {
    private static final String SLICE_REF = "slice-548";
    @MockitoBean
    private RuntimeCheckpointClient runtime;
    @Autowired
    private RunCheckpointService service;
    @Autowired
    private RunCheckpointRepository checkpoints;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private JdbcTemplate jdbc;
    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }
    @Test
    void revertWritesOneAuditRowQueryableByResult() {
        UUID userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username) VALUES (?, ?, ?, ?)",
                userId, userId + "@task548.test", "x", "task548-" + userId.toString().substring(0, 8));
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(userId);
        String workspaceId = workspace.getId().toString();
        UUID rootId = workspace.getDefaultWorkingRootId();
        RunCheckpoint row = new RunCheckpoint();
        row.setId(UUID.randomUUID());
        row.setSourceRunId(UUID.randomUUID().toString());
        row.setWorkspaceId(workspaceId);
        row.setState(RunCheckpoint.STATE_CAPTURED);
        row.setRootId(rootId.toString());
        row.setSliceRef(SLICE_REF);
        row.setChangedFiles("[]");
        row.setCapturedAt(Instant.now());
        row.setSourceSessionId(UUID.randomUUID().toString());
        row.setOpaqueNestedRepos("[]");
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        checkpoints.save(row);
        RuntimeCheckpointClient.RevertResult ok = new RuntimeCheckpointClient.RevertResult(
                RuntimeCheckpointClient.Outcome.OK, SLICE_REF,
                new RuntimeCheckpointClient.ExecuteCounts(2, 1, 0),
                List.of(new RuntimeCheckpointClient.ExecuteEntry("src/a.txt", "restored", null)),
                5L, List.of(), List.of(), Map.of(), null);
        when(runtime.revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn(ok);
        TenantContext.setUserId(userId.toString());
        service.revert(workspaceId, SLICE_REF, List.of(), false, List.of());
        String where = " WHERE action = '" + CheckpointRevertAudit.ACTION + "' AND resource_id = '"
                + row.getId() + "'";
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM audit_logs" + where, Integer.class);
        assertEquals(1, rows, "一次回滚恰好一条审计，不是 0 条也不重复");
        String details = jdbc.queryForObject("SELECT details FROM audit_logs" + where, String.class);
        assertNotNull(details);
        assertTrue(details.startsWith("result=rolled_back"), "result 前缀可筛：" + details);
        assertTrue(details.contains("restored=2") && details.contains("deleted=1"),
                "结果计数要能回答「回滚结果」：" + details);
        String actor = jdbc.queryForObject("SELECT user_id::text FROM audit_logs" + where, String.class);
        assertEquals(userId.toString(), actor, "谁发起的回滚");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs" + where + " AND created_at IS NULL", Integer.class),
                "何时由 created_at 给出");
        Integer filterable = jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action = '"
                + CheckpointRevertAudit.ACTION + "' AND details LIKE 'result=rolled_back%'", Integer.class);
        assertTrue(filterable >= 1, "按 result=rolled_back 必须筛得到这一行");
    }
}
