package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.operation.repository.WorkspaceJobRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Domain-owned MCP tool result materialization and Workspace Job state transitions. */
class JobStateServiceIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired private JobStateService jobStateService;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private WorkspaceJobRepository workspaceJobs;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private String userId;
    private String workspaceId;
    private String sessionId;

    @BeforeEach
    void setUp() {
        String email = "job-state-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        RegisterRequest register = new RegisterRequest(email, TestDataFactory.PASSWORD, "JobStateTest");
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        workspaceId = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId)).getId().toString();

        Session session = new Session(workspaceId, userId, "Job State Session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        sessionId = sessionRepository.save(session).getId().toString();
    }

    private JobStateService.ToolJobProvenance provenance(String toolCallId) {
        return new JobStateService.ToolJobProvenance(workspaceId, userId, sessionId, null, toolCallId);
    }

    private String toolResult(String text, boolean isError) throws Exception {
        var root = objectMapper.createObjectNode();
        var result = root.putObject("result");
        result.putArray("content").addObject().put("type", "text").put("text", text);
        result.put("isError", isError);
        return objectMapper.writeValueAsString(root);
    }

    private String jobInfoJson(String jobId, String status, Integer exitCode, Long timeoutSecs)
            throws Exception {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("jobId", jobId);
        job.put("status", status);
        if (exitCode != null) {
            job.put("exitCode", exitCode);
        }
        job.put("createdAt", "2026-09-18T00:00:00Z");
        if (timeoutSecs != null) {
            job.put("timeoutSecs", timeoutSecs);
        }
        return objectMapper.writeValueAsString(job);
    }

    private WorkspaceJob startJob(String toolCallId, String runtimeJobId) throws Exception {
        jobStateService.applyToolResult(provenance(toolCallId), "start_background_process",
                toolResult(runtimeJobId, false));
        return workspaceJobs.findByToolCallId(UUID.fromString(toolCallId)).orElseThrow();
    }

    @Test
    void startResultCreatesRunningArchiveUnderCanonicalWorkspaceJobId() throws Exception {
        String toolCallId = UUID.randomUUID().toString();
        String runtimeJobId = UUID.randomUUID().toString();
        WorkspaceJob row = startJob(toolCallId, runtimeJobId);

        JobStateService.JobArchive archive = jobStateService.findByJobId(row.getId()).orElseThrow();
        assertEquals(runtimeJobId, archive.jobId());
        assertEquals(workspaceId, archive.workspaceId());
        assertEquals("session", archive.scope());
        assertEquals("running", archive.status());
        assertNull(archive.endedAt());
        assertEquals(UUID.fromString(toolCallId), row.getToolCallId());
    }

    @Test
    void terminalTransitionFillsExitCodeAndCannotRegress() throws Exception {
        String toolCallId = UUID.randomUUID().toString();
        String runtimeJobId = UUID.randomUUID().toString();
        WorkspaceJob row = startJob(toolCallId, runtimeJobId);
        jobStateService.applyToolResult(provenance(toolCallId), "get_background_process",
                toolResult(jobInfoJson(runtimeJobId, "succeeded", 3, 600L), false));

        jobStateService.applyToolResult(provenance(toolCallId), "get_background_process",
                toolResult(jobInfoJson(runtimeJobId, "running", null, null), false));
        JobStateService.JobArchive archive = jobStateService.findByJobId(row.getId()).orElseThrow();
        assertEquals("succeeded", archive.status());
        assertEquals(3, archive.exitCode());
        assertEquals(600L, archive.timeoutSecs());
        assertNotNull(archive.endedAt());
    }

    @Test
    void runningDoesNotPublishJobTerminal() throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());

        jobStateService.upsertByIdOrThrow(row.getId(), Map.of(
                "status", JobStateService.STATUS_RUNNING,
                "startedAt", "2026-09-18T00:00:01Z"));

        assertEquals(0, terminalEventCount(row.getId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"succeeded", "cancelled", "timeout", "orphaned", "interrupted"})
    void firstTerminalPublishesExactlyOneJobTerminalAndReplayDoesNot(String status)
            throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        Map<String, Object> terminal = new LinkedHashMap<>();
        terminal.put("status", status);
        if ("cancelled".equals(status)) {
            terminal.put("cancelReason", JobStateService.REASON_USER_CANCEL);
        }
        if (JobStateService.STATUS_INTERRUPTED.equals(status)) {
            terminal.put("errorCode", "RUNTIME_RESTART");
        }

        jobStateService.upsertByIdOrThrow(row.getId(), terminal);

        assertEquals(1, terminalEventCount(row.getId()));
        JsonNode payload = terminalEventPayload(row.getId());
        assertEquals(row.getId().toString(), payload.path("jobId").asText());
        assertEquals(status, payload.path("status").asText());
        assertEquals("session", payload.path("scope").asText());
        assertEquals(sessionId, payload.path("sessionId").asText());
        assertTrue(payload.path("endedAt").asText().endsWith("Z"));
        assertEquals("workspace_job", jdbc.queryForObject(
                "SELECT source_kind FROM trigger_events WHERE event_key = ?",
                String.class, "job.terminal:" + row.getId()));
        assertEquals("system", jdbc.queryForObject(
                "SELECT actor_kind FROM trigger_events WHERE event_key = ?",
                String.class, "job.terminal:" + row.getId()));
        assertEquals("workspace", jdbc.queryForObject(
                "SELECT visibility FROM trigger_events WHERE event_key = ?",
                String.class, "job.terminal:" + row.getId()));
        if ("cancelled".equals(status)) {
            assertEquals(JobStateService.REASON_USER_CANCEL,
                    payload.path("cancelReason").asText());
        }
        if (JobStateService.STATUS_INTERRUPTED.equals(status)) {
            assertEquals("RUNTIME_RESTART", payload.path("errorCode").asText());
        }

        jobStateService.upsertByIdOrThrow(row.getId(), Map.of("status", status, "exitCode", 9));

        assertEquals(1, terminalEventCount(row.getId()));
        assertEquals(9, jobStateService.findByJobId(row.getId()).orElseThrow().exitCode());
        assertNull(terminalEventPayload(row.getId()).get("exitCode"));
    }

    @Test
    void terminalEventFailureRollsBackJobAndHistory() throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        String eventKey = "job.terminal:" + row.getId();
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION task1711_fail_job_terminal() RETURNS trigger AS $$
                BEGIN
                    IF NEW.event_key = '%s' THEN
                        RAISE EXCEPTION 'task-1711 forced event failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """.formatted(eventKey));
        jdbc.execute("""
                CREATE TRIGGER task1711_fail_job_terminal
                BEFORE INSERT ON trigger_events
                FOR EACH ROW EXECUTE FUNCTION task1711_fail_job_terminal()
                """);
        try {
            assertThrows(RuntimeException.class,
                    () -> jobStateService.upsertById(row.getId(), Map.of("status", "succeeded")));

            assertEquals("running", jdbc.queryForObject(
                    "SELECT status FROM workspace_jobs WHERE id = ?", String.class, row.getId()));
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM workspace_job_history"
                            + " WHERE job_id = ? AND to_status = 'succeeded'",
                    Integer.class, row.getId()));
            assertEquals(0, terminalEventCount(row.getId()));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS task1711_fail_job_terminal ON trigger_events");
            jdbc.execute("DROP FUNCTION IF EXISTS task1711_fail_job_terminal()");
        }
    }

    @Test
    void reconciliationTerminalUsesTheSameEventPath() throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        JsonNode runtimeJob = objectMapper.readTree(
                jobInfoJson(row.getRuntimeJobId(), "succeeded", 4, 60L));

        jobStateService.syncJobInfoById(row.getId(), workspaceId, runtimeJob);

        assertEquals(1, terminalEventCount(row.getId()));
        assertEquals("succeeded", terminalEventPayload(row.getId()).path("status").asText());
        assertEquals(4, terminalEventPayload(row.getId()).path("exitCode").asInt());
    }

    @Test
    void runtimeRestartSweepUsesTheSameEventPath() throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        jobStateService.upsertByIdOrThrow(row.getId(), Map.of(
                "status", JobStateService.STATUS_RUNNING,
                "runtimeBootId", "old-boot"));

        assertEquals(1, jobStateService.markInterruptedForRuntimeRestart(workspaceId, "new-boot"));

        assertEquals(1, terminalEventCount(row.getId()));
        assertEquals(JobStateService.STATUS_INTERRUPTED,
                terminalEventPayload(row.getId()).path("status").asText());
        assertEquals("RUNTIME_RESTART",
                terminalEventPayload(row.getId()).path("errorCode").asText());
    }

    @Test
    void workspaceOrphanSweepUsesTheSameEventPath() throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());

        assertEquals(1, jobStateService.markOrphanedForWorkspace(workspaceId, null));

        assertEquals(1, terminalEventCount(row.getId()));
        assertEquals("orphaned", terminalEventPayload(row.getId()).path("status").asText());
        assertEquals("destroy_orphan",
                terminalEventPayload(row.getId()).path("cancelReason").asText());
    }

    @Test
    void explicitWorkspaceScopeUpdatesTheDomainRowAndProjection() throws Exception {
        WorkspaceJob row = startJob(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        jobStateService.upsertById(row.getId(), Map.of("scope", JobStateService.SCOPE_WORKSPACE));

        WorkspaceJob updated = workspaceJobs.findById(row.getId()).orElseThrow();
        assertEquals("workspace", updated.getScope());
        assertTrue(updated.getState().replace(" ", "").contains("\"scope\":\"workspace\""));
        List<Map<String, Object>> jobs = jobStateService.listView(workspaceId);
        assertTrue(jobs.stream().anyMatch(job -> row.getId().toString().equals(job.get("jobId"))
                && workspaceId.equals(job.get("workspaceId"))
                && "workspace".equals(job.get("scope"))));
    }

    @Test
    void missingDomainOwnerDoesNotMaterializeAJob() throws Exception {
        String toolCallId = UUID.randomUUID().toString();
        JobStateService.ToolJobProvenance incomplete = new JobStateService.ToolJobProvenance(
                workspaceId, null, sessionId, null, toolCallId);

        jobStateService.applyToolResult(incomplete, "start_background_process",
                toolResult(UUID.randomUUID().toString(), false));

        assertTrue(workspaceJobs.findByToolCallId(UUID.fromString(toolCallId)).isEmpty());
    }

    private int terminalEventCount(UUID jobId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_events WHERE event_key = ?",
                Integer.class, "job.terminal:" + jobId);
    }

    private JsonNode terminalEventPayload(UUID jobId) throws Exception {
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM trigger_events WHERE event_key = ?",
                String.class, "job.terminal:" + jobId);
        return objectMapper.readTree(payload);
    }
}
