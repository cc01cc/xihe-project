package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob;
import com.cc01cc.p.xihe.cp.runtime.RuntimeJobClient;
import com.cc01cc.p.xihe.cp.run.RunRootGrantsService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceEnvPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN-0465 T1.2：start 编排在 `workspace_jobs` 域上的契约——
 * 幂等重读（V36 语义）→ 原子 domain row → 派发 → 失败收口。
 *
 * <p>PLAN-0470 #26：Workspace access/executionMode 由编排入口先行解析并作为参数
 * 传入；本单测直接传 executionMode，不再 mock WorkspaceService。</p>
 */
class WorkspaceJobStartServiceTest {

    private static final String WORKSPACE_ID = "11111111-1111-1111-1111-111111111111";
    /** 0465：domain 行 user_id 为 UUID 列，userId 必须是合法 UUID。 */
    private static final String USER_ID = "33333333-3333-3333-3333-333333333333";

    private JobStateService jobStateService;
    private RuntimeJobClient runtimeJobClient;
    private ApplicationContext applicationContext;
    private WorkspaceEnvPolicy envPolicy;
    private WorkspaceJobStartService service;

    @BeforeEach
    void setUp() {
        jobStateService = Mockito.mock(JobStateService.class);
        runtimeJobClient = Mockito.mock(RuntimeJobClient.class);
        applicationContext = Mockito.mock(ApplicationContext.class);
        envPolicy = new WorkspaceEnvPolicy("NODE_ENV", "", "32", "4096");
        service = new WorkspaceJobStartService(jobStateService,
                runtimeJobClient, applicationContext, envPolicy);
        when(applicationContext.getBean(WorkspaceJobStartService.class)).thenReturn(service);

        // Default: no idempotent row exists, and the domain row is inserted.
        when(jobStateService.findForReplay(any(), any(), any(), any()))
                .thenReturn(Optional.empty());
    }

    private static WorkspaceJobStartService.StartRequest request() {
        return new WorkspaceJobStartService.StartRequest("echo", List.of("hi"), null, 0L,
                "workspace", null, null, "ui", null);
    }

    private static Workspace workspaceWithEnv(String executionMode, String key, String value) {
        Workspace workspace = new Workspace();
        workspace.setExecutionMode(executionMode);
        workspace.setSandboxSpec("{\"env\":{\"vars\":{\"" + key + "\":\"" + value
                + "\"},\"secretRefs\":[]}}");
        return workspace;
    }

    private static Workspace workspaceForMode(String executionMode) {
        Workspace workspace = new Workspace();
        workspace.setExecutionMode(executionMode);
        return workspace;
    }

    private WorkspaceJobStartService.StartOutcome start(
            WorkspaceJobStartService.StartRequest request, String key, String executionMode) {
        return service.startForWorkspace(WORKSPACE_ID, USER_ID, request, key,
                workspaceForMode(executionMode));
    }

    /** 捕获 insertJob 原子双写产出的 domain 行（其 id 即 wire jobId）。 */
    private UUID captureCreatedRowId() {
        ArgumentCaptor<WorkspaceJob> row = ArgumentCaptor.forClass(WorkspaceJob.class);
        verify(jobStateService).createJob(row.capture(), any());
        assertNotNull(row.getValue().getId());
        return row.getValue().getId();
    }

    @Test
    void rejectsMissingIdempotencyKey() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> start(request(), " ", "docker"));
        assertEquals("IDEMPOTENCY_KEY_REQUIRED", error.getCode());
    }

    /** PLAN-0489 T1.3（0486 §4）：SOURCES 收编 'scheduled'，normalizeSource 不得再回落 ui。 */
    @Test
    void scheduledSourceIsAcceptedWithoutUiFallback() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(true, true, false, "job-1", null));
        when(jobStateService.wireViewById(any()))
                .thenReturn(Optional.of(Map.of("jobId", "domain-s", "status", "running")));

        start(
                new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                        "workspace", null, null, "scheduled", null), "key-s", "docker");

        ArgumentCaptor<WorkspaceJob> row = ArgumentCaptor.forClass(WorkspaceJob.class);
        verify(jobStateService).createJob(row.capture(), any());
        assertEquals("scheduled", row.getValue().getSource());
    }

    @Test
    void rejectsBlankCommand() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> start(
                        new WorkspaceJobStartService.StartRequest(" ", List.of(), null, 0L,
                                "workspace", null, null, "ui", null), "key-1", "docker"));
        assertEquals("INVALID_REQUEST", error.getCode());
    }

    @Test
    void windowsHostDispatchUsesRuntimeWithoutFallback() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(true, true, false, "host-job", null));
        when(jobStateService.wireViewById(any()))
                .thenReturn(Optional.of(Map.of("jobId", "domain-1", "status", "running")));

        WorkspaceJobStartService.StartOutcome outcome =
                start(request(), "key-1", "windows-host");

        assertFalse(outcome.replayed());
        assertEquals("domain-1", outcome.job().get("jobId"));
        // Runtime receives the canonical domain jobId, not the runtime handle.
        ArgumentCaptor<String> jobKey = ArgumentCaptor.forClass(String.class);
        verify(runtimeJobClient).startJob(eq(WORKSPACE_ID), jobKey.capture(), eq("echo"),
                any(), any(), any(), any(), any());
        UUID domainKey = UUID.fromString(jobKey.getValue());
        assertNotNull(domainKey);
        assertNotEquals("host-job", jobKey.getValue());
        assertEquals(captureCreatedRowId(), domainKey,
                "dispatch key must be the created workspace_jobs.id");
    }

    @Test
    void scopedRunPassesTheFrozenRootsToRuntime() {
        RunRootGrantsService runRootGrants = Mockito.mock(RunRootGrantsService.class);
        List<Map<String, String>> grants = List.of(
                Map.of("rootId", WORKSPACE_ID, "access", "read"));
        when(runRootGrants.workingRootIdForRun("run-1"))
                .thenReturn(Optional.of(WORKSPACE_ID));
        when(runRootGrants.forCall(eq("run-1"), eq("execute_command"), any()))
                .thenReturn(Optional.of(grants));
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any(),
                eq(grants), eq(WORKSPACE_ID)))
                .thenReturn(new RuntimeJobClient.JobStartResult(true, true, false, "scoped-job", null));
        when(jobStateService.wireViewById(any()))
                .thenReturn(Optional.of(Map.of("jobId", "domain-scoped", "status", "running")));

        WorkspaceJobStartService scoped = new WorkspaceJobStartService(
                jobStateService, runtimeJobClient, applicationContext, envPolicy, runRootGrants);
        when(applicationContext.getBean(WorkspaceJobStartService.class)).thenReturn(scoped);

        scoped.startForWorkspace(
                WORKSPACE_ID, USER_ID,
                new WorkspaceJobStartService.StartRequest("echo", List.of("hi"), null, 0L,
                        "run", null, "run-1", "ui", null),
                "key-scoped", workspaceForMode("windows-mxc"));

        verify(runtimeJobClient).startJob(
                eq(WORKSPACE_ID), any(), eq("echo"), any(), any(), any(), any(), any(),
                eq(grants), eq(WORKSPACE_ID));
    }

    @Test
    void runScopedJobWithoutFrozenWorkingRootFailsClosedBeforeDispatch() {
        RunRootGrantsService runRootGrants = Mockito.mock(RunRootGrantsService.class);
        when(runRootGrants.workingRootIdForRun("run-1")).thenReturn(Optional.empty());

        WorkspaceJobStartService scoped = new WorkspaceJobStartService(
                jobStateService, runtimeJobClient, applicationContext, envPolicy, runRootGrants);
        when(applicationContext.getBean(WorkspaceJobStartService.class)).thenReturn(scoped);

        CpApiException error = assertThrows(CpApiException.class, () ->
                scoped.startForWorkspace(
                        WORKSPACE_ID, USER_ID,
                        new WorkspaceJobStartService.StartRequest("echo", List.of("hi"), null, 0L,
                                "run", null, "run-1", "ui", null),
                        "key-scoped-missing", workspaceForMode("windows-host")));

        assertEquals("WORKING_ROOT_REQUIRED", error.getCode());
        verify(jobStateService, never()).createJob(any(), any());
        verify(runtimeJobClient, never()).startJob(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    @Test
    void idempotentReplayReturnsExistingProjectionWithoutDispatch() {
        WorkspaceJob existing = new WorkspaceJob();
        existing.setId(UUID.randomUUID());
        existing.setWorkspaceId(UUID.fromString(WORKSPACE_ID));
        existing.setInputHash(WorkspaceJobStartService.inputHash("echo", List.of("hi"), null, 0L));
        Map<String, Object> projection = Map.of("jobId", existing.getId().toString(),
                "status", "running");
        when(jobStateService.findForReplay(eq(USER_ID), eq(WORKSPACE_ID), any(), any()))
                .thenReturn(Optional.of(existing));
        when(jobStateService.wireView(existing)).thenReturn(projection);

        WorkspaceJobStartService.StartOutcome outcome =
                start(request(), "key-1", "docker");

        assertTrue(outcome.replayed());
        assertEquals(projection, outcome.job());
        verify(runtimeJobClient, never()).startJob(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void sameKeyDifferentInputHashIsRejected() {
        WorkspaceJob existing = new WorkspaceJob();
        existing.setId(UUID.randomUUID());
        existing.setWorkspaceId(UUID.fromString(WORKSPACE_ID));
        existing.setInputHash("different-hash");
        when(jobStateService.findForReplay(any(), any(), any(), any()))
                .thenReturn(Optional.of(existing));

        CpApiException error = assertThrows(CpApiException.class,
                () -> start(request(), "key-1", "docker"));

        assertEquals("JOB_IDEMPOTENCY_CONFLICT", error.getCode());
        verify(runtimeJobClient, never()).startJob(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void successfulDispatchMarksRunningAndStoresBootId() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(true, true, false, "job-1", null));
        when(runtimeJobClient.runtimeBootId()).thenReturn("boot-1");
        when(jobStateService.wireViewById(any()))
                .thenReturn(Optional.of(Map.of("jobId", "domain-2", "status", "running")));

        WorkspaceJobStartService.StartOutcome outcome =
                start(request(), "key-1", "docker");

        assertFalse(outcome.replayed());
        UUID jobId = captureCreatedRowId();

        // 原子双写：pending 初态在 insertJob 内落库（history start）。
        ArgumentCaptor<Map> create = ArgumentCaptor.forClass(Map.class);
        verify(jobStateService).createJob(any(), create.capture());
        assertEquals(JobStateService.STATUS_PENDING, create.getValue().get("status"));
        assertEquals("workspace", create.getValue().get("scope"));
        assertEquals("docker", create.getValue().get("backendKind"));

        // 派发回填 running 到同一 domain 行。
        ArgumentCaptor<Map> running = ArgumentCaptor.forClass(Map.class);
        verify(jobStateService).upsertById(eq(jobId), running.capture());
        assertEquals(JobStateService.STATUS_RUNNING, running.getValue().get("status"));
        assertEquals("job-1", running.getValue().get("jobId"));
        assertEquals("boot-1", running.getValue().get("runtimeBootId"));
        assertNotNull(running.getValue().get("startedAt"));
    }

    @Test
    void unreachableRuntimeMarksInterruptedAndFails() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(false, false, false, null, null));

        CpApiException error = assertThrows(CpApiException.class,
                () -> start(request(), "key-1", "docker"));

        assertEquals("RUNTIME_UNAVAILABLE", error.getCode());
        assertEquals(502, error.getStatus().value());
        UUID jobId = captureCreatedRowId();
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(jobStateService).upsertByIdOrThrow(eq(jobId), captor.capture());
        assertEquals(JobStateService.STATUS_INTERRUPTED, captor.getValue().get("status"));
        assertEquals("RUNTIME_UNAVAILABLE", captor.getValue().get("errorCode"));
    }

    @Test
    void terminalEventFailureIsNotSwallowedDuringStartFailure() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(false, false, false, null, null));
        doThrow(new IllegalStateException("job.terminal insert failed"))
                .when(jobStateService).upsertByIdOrThrow(any(), any());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> start(request(), "key-1", "docker"));

        assertEquals("job.terminal insert failed", error.getMessage());
    }

    @Test
    void runtimeBackendPendingFailsDurableJobWithoutFallback() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(true, false, true, null,
                        "JOB_BACKEND_LAUNCH_PENDING"));

        CpApiException error = assertThrows(CpApiException.class,
                () -> start(request(), "key-1", "windows-mxc"));

        assertEquals("JOB_BACKEND_LAUNCH_PENDING", error.getCode());
        UUID jobId = captureCreatedRowId();
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(jobStateService).upsertByIdOrThrow(eq(jobId), captor.capture());
        assertEquals(JobStateService.STATUS_INTERRUPTED, captor.getValue().get("status"));
    }

    @Test
    void inputHashDiffersWhenCommandArgsOrTimeoutChange() {
        String base = WorkspaceJobStartService.inputHash("echo", List.of("a"), null, 0L);
        assertEquals(base, WorkspaceJobStartService.inputHash("echo", List.of("a"), null, 0L));
        assertFalse(base.equals(WorkspaceJobStartService.inputHash("echo", List.of("b"), null, 0L)));
        assertFalse(base.equals(WorkspaceJobStartService.inputHash("echo", List.of("a"), null, 5L)));
    }

    @Test
    void workspaceDeclarationAndAllowedRequestOverrideReachRuntimeWithExplicitAllowlist() {
        when(runtimeJobClient.startJob(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RuntimeJobClient.JobStartResult(true, true, false, "job-1", null));
        when(jobStateService.wireViewById(any()))
                .thenReturn(Optional.of(Map.of("jobId", "domain-env", "status", "running")));

        service.startForWorkspace(WORKSPACE_ID, USER_ID,
                new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                        "workspace", null, null, "ui", Map.of("NODE_ENV", "request")),
                "key-env", workspaceWithEnv("windows-host", "NODE_ENV", "declared"));

        ArgumentCaptor<Map<String, String>> env = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<List<String>> allowlist = ArgumentCaptor.forClass(List.class);
        verify(runtimeJobClient).startJob(eq(WORKSPACE_ID), any(), eq("echo"), any(), any(), any(),
                env.capture(), allowlist.capture());
        assertEquals("request", env.getValue().get("NODE_ENV"));
        assertEquals(List.of("NODE_ENV"), allowlist.getValue());
    }

    @Test
    void undeclaredRequestEnvFailsBeforeJobInsertOrRuntimeDispatch() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> service.startForWorkspace(WORKSPACE_ID, USER_ID,
                        new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                                "workspace", null, null, "ui", Map.of("UNAUTHORIZED", "x")),
                        "key-env-bad", workspaceWithEnv("windows-host", "NODE_ENV", "declared")));

        assertEquals(WorkspaceEnvPolicy.CODE_KEY_NOT_DECLARED, error.getCode());
        verify(jobStateService, never()).createJob(any(), any());
        verify(runtimeJobClient, never()).startJob(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void sameIdempotencyKeyWithDifferentEnvConflictsBeforeDispatch() {
        WorkspaceJob existing = new WorkspaceJob();
        existing.setId(UUID.randomUUID());
        existing.setWorkspaceId(UUID.fromString(WORKSPACE_ID));
        existing.setInputHash(WorkspaceJobStartService.inputHash("echo", List.of("hi"), null, 0L,
                Map.of("NODE_ENV", "old")));
        when(jobStateService.findForReplay(any(), any(), any(), any()))
                .thenReturn(Optional.of(existing));

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.startForWorkspace(WORKSPACE_ID, USER_ID,
                        new WorkspaceJobStartService.StartRequest("echo", List.of("hi"), null, 0L,
                                "workspace", null, null, "ui", Map.of("NODE_ENV", "new")),
                        "key-env-idem", workspaceWithEnv("windows-host", "NODE_ENV", "declared")));

        assertEquals("JOB_IDEMPOTENCY_CONFLICT", error.getCode());
        verify(runtimeJobClient, never()).startJob(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void secretRefsFailClosedInsteadOfBeingDropped() {
        Workspace workspace = new Workspace();
        workspace.setExecutionMode("windows-host");
        workspace.setSandboxSpec("{\"env\":{\"vars\":{},\"secretRefs\":["
                + "{\"key\":\"TOKEN\",\"credentialId\":\"11111111-1111-1111-1111-111111111111\","
                + "\"field\":\"token\"}]}}");

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.startForWorkspace(WORKSPACE_ID, USER_ID, request(),
                        "key-secret", workspace));

        assertEquals(WorkspaceEnvPolicy.CODE_SECRET_REFS_UNSUPPORTED, error.getCode());
        verify(jobStateService, never()).createJob(any(), any());
        verify(runtimeJobClient, never()).startJob(any(), any(), any(), any(), any(), any(), any(), any());
    }
}
