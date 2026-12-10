package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobStartService;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobTriggerActionAdapter;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.operation.repository.WorkspaceJobRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-1711: a Workspace Job terminal fact fans out to task-1708's fixed Action. */
class TriggerJobTerminalIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JobStateService jobStateService;
    @Autowired private WorkspaceJobRepository workspaceJobs;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private TriggerEventStore eventStore;
    @Autowired private TriggerDeliveryStore deliveryStore;
    @Autowired private TriggerFanoutService fanout;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private String userId;
    private String workspaceId;
    private String sessionId;

    @BeforeEach
    void setUp() {
        String email = "job-terminal-" + UUID.randomUUID().toString().substring(0, 8)
                + "@test.com";
        RegisterRequest register = new RegisterRequest(
                email, TestDataFactory.PASSWORD, "JobTerminalTest");
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        assertTrue(response.getStatusCode().is2xxSuccessful());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        workspaceId = workspaceFixture.ensureOwnedWorkspace(user.getId()).getId().toString();

        Session session = new Session(workspaceId, userId, "Job Terminal Session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        sessionId = sessionRepository.save(session).getId().toString();
    }

    @Test
    void jobTerminalFansOutToStartWorkspaceJobWithDeliveryIdempotency() throws Exception {
        UUID ownerId = UUID.fromString(userId);
        TriggerRecords.Subscription subscription = subscription(ownerId);
        deliveryStore.insertSubscription(subscription);

        WorkspaceJob row = startRunningJob();
        UUID rootEventId = UUID.randomUUID();
        UUID causationEventId = UUID.randomUUID();
        ObjectNode triggerContext = objectMapper.createObjectNode()
                .put("rootEventId", rootEventId.toString())
                .put("causationEventId", causationEventId.toString())
                .put("automationDepth", 2);
        row.setTriggerContext(triggerContext);
        workspaceJobs.saveAndFlush(row);
        jobStateService.upsertByIdOrThrow(row.getId(), Map.of(
                "status", "succeeded", "exitCode", 0));

        fanout.fanOutOnce();
        UUID eventId = jdbc.queryForObject(
                "SELECT id FROM trigger_events WHERE event_key = ?",
                UUID.class, "job.terminal:" + row.getId());
        TriggerRecords.DeliveryClaim claim =
                deliveryStore.claimDue("job-terminal-test", 30_000L, 10).getFirst();
        TriggerRecords.EventFact event = eventStore.findById(eventId).orElseThrow();
        TriggerRecords.Subscription claimedSubscription =
                deliveryStore.findSubscription(claim.subscriptionId()).orElseThrow();
        assertEquals(TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                claimedSubscription.actionKind());
        assertEquals(row.getId().toString(), event.payload().path("jobId").asText());
        assertEquals(sessionId, event.payload().path("sessionId").asText());
        assertEquals(rootEventId, event.rootEventId());
        assertEquals(causationEventId, event.causationEventId());
        assertEquals(2, event.automationDepth());

        WorkspaceJobStartService jobs = mock(WorkspaceJobStartService.class);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        WorkspaceBackendPolicy backendPolicy = mock(WorkspaceBackendPolicy.class);
        GrantAuthorizationService grants = mock(GrantAuthorizationService.class);
        TriggerRecipientResolver recipients = mock(TriggerRecipientResolver.class);
        Workspace workspace = new Workspace();
        workspace.setId(UUID.fromString(workspaceId));
        workspace.setName("job-terminal-test");
        workspace.setExecutionMode("docker");
        UUID spawnedJob = UUID.randomUUID();
        when(recipients.ownerCanRead(any())).thenReturn(true);
        when(workspaces.requireAccessibleWorkspace(workspaceId, userId)).thenReturn(workspace);
        when(grants.allowsUserOnly(any())).thenReturn(true);
        when(jobs.startForWorkspace(eq(workspaceId), eq(userId), any(), anyString(),
                eq(workspace), any())).thenReturn(new WorkspaceJobStartService.StartOutcome(
                Map.of("jobId", spawnedJob.toString()), false));

        TriggerStartWorkspaceJobAction action = new TriggerStartWorkspaceJobAction(
                new WorkspaceJobTriggerActionAdapter(
                        jobs, workspaces, backendPolicy, grants), recipients);
        TriggerActionExecutor.ActionOutcome outcome = action.execute(
                new TriggerRecords.DeliveryContext(
                        claim, event, claimedSubscription, Instant.now().plusSeconds(30)));

        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        ArgumentCaptor<WorkspaceJobStartService.StartRequest> request =
                ArgumentCaptor.forClass(WorkspaceJobStartService.StartRequest.class);
        ArgumentCaptor<String> idempotencyKey = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<TriggerRecords.Origin> origin =
                ArgumentCaptor.forClass(TriggerRecords.Origin.class);
        verify(jobs).startForWorkspace(eq(workspaceId), eq(userId), request.capture(),
                idempotencyKey.capture(), eq(workspace), origin.capture());
        verify(backendPolicy).requireOperationAllowed(workspace);
        assertEquals("automation", request.getValue().source());
        assertEquals(sessionId, request.getValue().sessionId());
        assertEquals("automation:" + claim.id(), idempotencyKey.getValue());
        assertEquals(new TriggerRecords.Origin(rootEventId, eventId, 3), origin.getValue());
    }

    private TriggerRecords.Subscription subscription(UUID ownerId) {
        ObjectNode actionSpec = objectMapper.createObjectNode()
                .put("command", "node")
                .put("scope", "workspace");
        actionSpec.putArray("args").add("check.mjs");
        return new TriggerRecords.Subscription(
                UUID.randomUUID(),
                UUID.fromString(workspaceId),
                "user",
                ownerId,
                TriggerTypes.EventType.JOB_TERMINAL,
                objectMapper.createObjectNode(),
                TriggerTypes.HandlerKind.AUTOMATION,
                TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                actionSpec,
                true,
                Instant.now().minusSeconds(1),
                0,
                "user",
                ownerId);
    }

    private WorkspaceJob startRunningJob() throws Exception {
        String toolCallId = UUID.randomUUID().toString();
        String runtimeJobId = UUID.randomUUID().toString();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", runtimeJobId)));
        result.put("isError", false);
        String response = objectMapper.writeValueAsString(Map.of("result", result));

        jobStateService.applyToolResult(
                new JobStateService.ToolJobProvenance(
                        workspaceId, userId, sessionId, null, toolCallId),
                "start_background_process", response);
        return workspaceJobs.findByToolCallId(UUID.fromString(toolCallId)).orElseThrow();
    }
}
