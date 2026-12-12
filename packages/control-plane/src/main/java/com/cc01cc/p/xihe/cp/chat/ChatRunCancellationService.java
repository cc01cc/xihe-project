package com.cc01cc.p.xihe.cp.chat;

import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeExecutionClient;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@Service
public class ChatRunCancellationService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunCancellationService.class);
    public static final List<String> NON_TERMINAL_STATUSES = List.of(
            "accepted", "queued", "running", "streaming", "awaiting_approval", "awaiting_child",
            "dispatching", "cancelling");
    private static final Duration CANCEL_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SPAWN_DESCENDANT_WAIT = Duration.ofSeconds(2);
    private final HttpClient agentHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    private final ChatRunRepository chatRunRepository;
    private final SessionRepository sessionRepository;
    private final McpInvocationRepository mcpInvocationRepository;
    private final RuntimeExecutionClient runtimeExecutionClient;
    private final ChatRunTerminalService terminalService;
    private final RunDispatchQueue dispatchQueue;
    private final DbLockTimeout dbLockTimeout;
    private final TransactionTemplate transactionTemplate;
    private final Map<String, CountDownLatch> releaseWaiters = new ConcurrentHashMap<>();
    @Value("${cp.agent-url:http://localhost:12632/chat}")
    private String agentUrl;
    @Value("${cp.agent-api-token:}")
    private String agentApiToken;
    public ChatRunCancellationService(
            ObjectMapper objectMapper,
            EntityManager entityManager,
            ChatRunRepository chatRunRepository,
            SessionRepository sessionRepository,
            McpInvocationRepository mcpInvocationRepository,
            RuntimeExecutionClient runtimeExecutionClient,
            ChatRunTerminalService terminalService,
            DbLockTimeout dbLockTimeout,
            PlatformTransactionManager transactionManager,
            RunDispatchQueue dispatchQueue) {
        this.objectMapper = objectMapper;
        this.entityManager = entityManager;
        this.chatRunRepository = chatRunRepository;
        this.sessionRepository = sessionRepository;
        this.mcpInvocationRepository = mcpInvocationRepository;
        this.runtimeExecutionClient = runtimeExecutionClient;
        this.terminalService = terminalService;
        this.dbLockTimeout = dbLockTimeout;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.dispatchQueue = dispatchQueue;
    }
    String buildAgentCancelUrl(String runId) {
        return URI.create(agentUrl).resolve("/internal/v1/agent/runs/" + runId + "/cancel").toString();
    }
    public void cancel(String runId, String workspaceId, String reason) {
        forwardCancelToAgent(runId, workspaceId, reason);
        logger.info("[LIFECYCLE] service=cp event=run_cancel_requested runId={} reason={}", runId, reason);
        try {
            settleCancellation(runId, workspaceId);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_cancel_settle_failed runId={} error={}",
                    runId, e.getMessage(), e);
        }
    }
    public enum CancelOutcome {
        CLAIMED,
        ALREADY_CANCELLING,
        NOT_CANCELLABLE,
        NOT_FOUND
    }
    public record CancelClaim(CancelOutcome outcome, String status) {}
    public CancelClaim cancelForCurrentOwner(String runId, String userId, String workspaceId, String reason) {
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElse(null);
        if (run == null) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Chat run not found");
        }
        if (!userId.equals(run.getUserId()) || !workspaceId.equals(run.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Chat run does not belong to current user/workspace");
        }
        return cancelSerialized(runId, run.getSessionId(), userId, workspaceId, reason);
    }
    public CancelClaim claimCancellation(String runId,
                                         String expectedSessionId,
                                         String expectedUserId,
                                         String expectedWorkspaceId) {
        UUID id = UUID.fromString(runId);
        return transactionTemplate.execute(status -> {
            dbLockTimeout.apply();
            ChatRun locator = chatRunRepository.findById(id).orElse(null);
            if (locator == null) {
                return new CancelClaim(CancelOutcome.NOT_FOUND, null);
            }
            UUID sessionId = UUID.fromString(locator.getSessionId());
            Session session = sessionRepository.findByIdForUpdate(sessionId).orElse(null);
            if (session == null) {
                return new CancelClaim(CancelOutcome.NOT_FOUND, null);
            }
            entityManager.refresh(session);
            ChatRun current = chatRunRepository.findByIdForUpdate(id).orElse(null);
            if (current == null) {
                return new CancelClaim(CancelOutcome.NOT_FOUND, null);
            }
            entityManager.refresh(current);
            if (!sessionId.equals(UUID.fromString(current.getSessionId()))
                    || (expectedSessionId != null && !expectedSessionId.equals(sessionId.toString()))
                    || !session.getUserId().equals(current.getUserId())
                    || !session.getWorkspaceId().equals(current.getWorkspaceId())
                    || (expectedUserId != null && !expectedUserId.equals(session.getUserId()))
                    || (expectedWorkspaceId != null && !expectedWorkspaceId.equals(session.getWorkspaceId()))) {
                return new CancelClaim(CancelOutcome.NOT_FOUND, null);
            }
            int updated = chatRunRepository.markCancelling(id, ChatRunRepository.ACTIVE_LEASE_STATUSES);
            if (updated == 1) {
                return new CancelClaim(CancelOutcome.CLAIMED, "cancelling");
            }
            if ("cancelling".equals(current.getStatus())) {
                return new CancelClaim(CancelOutcome.ALREADY_CANCELLING, "cancelling");
            }
            return new CancelClaim(CancelOutcome.NOT_CANCELLABLE, current.getStatus());
        });
    }
    public CancelClaim cancelSerialized(String runId,
                                        String expectedSessionId,
                                        String expectedUserId,
                                        String workspaceId,
                                        String reason) {
        CancelClaim claim = claimCancellation(runId, expectedSessionId, expectedUserId, workspaceId);
        if (claim.outcome() == CancelOutcome.NOT_CANCELLABLE
                || claim.outcome() == CancelOutcome.NOT_FOUND) {
            return claim;
        }
        if (claim.outcome() == CancelOutcome.CLAIMED) {
            cancel(runId, workspaceId, reason);
        }
        try {
            List<String> descendantRunIds = cancelSpawnDescendants(
                    runId, expectedUserId, workspaceId, reason);
            if (!descendantRunIds.isEmpty()) {
                String rootSessionId = chatRunRepository.findById(UUID.fromString(runId))
                        .map(ChatRun::getSessionId)
                        .orElse(null);
                awaitTerminalDelivery(rootSessionId, descendantRunIds, SPAWN_DESCENDANT_WAIT);
            }
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=spawn_cancel_propagation_failed rootRunId={} reason={} error={}",
                    runId, reason, e.getMessage(), e);
        }
        return claim;
    }
    public List<String> cancelSpawnDescendants(String rootRunId,
                                               String expectedUserId,
                                               String workspaceId,
                                               String reason) {
        List<String> cancelledRunIds = new ArrayList<>();
        Deque<Session> pending = new ArrayDeque<>(sessionRepository
                .findBySpawnedFromRunIdAndKind(UUID.fromString(rootRunId), Session.KIND_SPAWN));
        Set<UUID> visited = new HashSet<>();
        while (!pending.isEmpty()) {
            Session child = pending.poll();
            if (!visited.add(child.getId())) {
                continue;
            }
            cancelledRunIds.addAll(cancelInFlightForSession(
                    child.getId().toString(), expectedUserId, workspaceId, reason));
            pending.addAll(sessionRepository.findBySpawnedFromSessionIdAndKind(child.getId(), Session.KIND_SPAWN));
        }
        if (!cancelledRunIds.isEmpty()) {
            logger.info("[LIFECYCLE] service=cp event=spawn_cancel_propagation rootRunId={} sessions={} runs={} reason={}",
                    rootRunId, visited.size(), cancelledRunIds.size(), reason);
        }
        return cancelledRunIds;
    }
    public List<String> cancelInFlightForSession(String sessionId,
                                                 String expectedUserId,
                                                 String workspaceId,
                                                 String reason) {
        List<ChatRun> runs = chatRunRepository.findBySessionIdAndStatusIn(sessionId, NON_TERMINAL_STATUSES);
        if (runs.isEmpty()) {
            return List.of();
        }
        List<String> runIds = new ArrayList<>(runs.size());
        for (ChatRun run : runs) {
            String runId = run.getId().toString();
            runIds.add(runId);
            releaseWaiters.computeIfAbsent(runId, ignored -> new CountDownLatch(1));
        }
        for (ChatRun run : runs) {
            String runId = run.getId().toString();
            CancelClaim claim = claimCancellation(runId, sessionId, expectedUserId, workspaceId);
            if (claim.outcome() == CancelOutcome.CLAIMED) {
                cancel(runId, workspaceId, reason);
            } else if (claim.outcome() == CancelOutcome.ALREADY_CANCELLING) {
                logger.info("[LIFECYCLE] service=cp event=session_delete_run_already_cancelling sessionId={} runId={}",
                        sessionId, runId);
            } else {
                logger.info("[LIFECYCLE] service=cp event=session_delete_run_claim_skipped sessionId={} runId={} outcome={} status={}",
                        sessionId, runId, claim.outcome(), claim.status());
            }
        }
        return runIds;
    }
    public boolean awaitTerminalDelivery(String sessionId, List<String> runIds, Duration timeout) {
        if (runIds == null || runIds.isEmpty()) {
            return true;
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        List<String> pending = new ArrayList<>();
        try {
            for (String runId : runIds) {
                boolean released = leaseReleased(runId);
                if (!released) {
                    long remaining = deadline - System.nanoTime();
                    CountDownLatch latch = releaseWaiters.get(runId);
                    if (latch != null && remaining > 0) {
                        try {
                            released = latch.await(remaining, TimeUnit.NANOSECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    if (!released) {
                        released = releaseWaiters.get(runId) == null;
                    }
                }
                if (!released) {
                    pending.add(runId);
                }
            }
        } finally {
            runIds.forEach(releaseWaiters::remove);
        }
        if (!pending.isEmpty()) {
            logger.warn("[LIFECYCLE] service=cp event=session_delete_sse_wait_timeout sessionId={} runId={} runCount={} waitTimeoutMs={}",
                    sessionId, pending, pending.size(), timeout.toMillis());
            return false;
        }
        return true;
    }
    void onRunReleased(String runId) {
        CountDownLatch latch = releaseWaiters.get(runId);
        if (latch != null && releaseWaiters.remove(runId, latch)) {
            latch.countDown();
        }
    }
    private boolean leaseReleased(String runId) {
        return chatRunRepository.findById(UUID.fromString(runId))
                .map(run -> run.getLeaseOwner() == null || run.getLeaseOwner().isBlank())
                .orElse(true);
    }
    private void forwardCancelToAgent(String runId, String workspaceId, String reason) {
        try {
            String cancelUrl = buildAgentCancelUrl(runId);
            var agentRequest = HttpRequest.newBuilder()
                    .uri(URI.create(cancelUrl))
                    .header("Authorization", "Bearer " + agentApiToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(Map.of("reason", reason, "workspaceId", workspaceId))))
                    .timeout(CANCEL_TIMEOUT)
                    .build();
            agentHttpClient.send(agentRequest, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=cancel_forward_failed runId={} error={}", runId, e.getMessage());
        }
    }
    private void settleCancellation(String runId, String workspaceId) {
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElse(null);
        if (run == null) {
            logger.warn("[LIFECYCLE] service=cp event=run_cancel_settle_missing runId={}", runId);
            return;
        }
        for (McpInvocation invocation : mcpInvocationRepository.findByRunIdAndStatus(
                runId, McpInvocation.STATUS_ACTIVE)) {
            RuntimeExecutionClient.CancelOutcome outcome =
                    runtimeExecutionClient.cancel(workspaceId, invocation.getToolCallId());
            if (outcome.found() && "already_finished".equals(outcome.status())) {
                logger.info("[LIFECYCLE] service=cp event=runtime_cancel_already_finished runId={} invocationId={}",
                        runId, invocation.getId());
                continue;
            }
            logger.info("[LIFECYCLE] service=cp event=runtime_cancel_requested runId={} invocationId={} confirmed={} unreachable={}",
                    runId, invocation.getId(), outcome.confirmed(), outcome.unreachable());
        }
        ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(runId, List.of("cancelling"),
                        "cancelled", "cancelled", null, null, run.getTokenCount(), run.getAssistantChars(),
                        ChatRunTerminalService.TerminalSource.CANCELLATION, null, null));
        if (!result.committed()) {
            logger.warn("[LIFECYCLE] service=cp event=run_cancel_transition_ignored runId={} outcome={} status={}",
                    runId, result.outcome(), result.currentStatus());
            return;
        }
        logger.info("[LIFECYCLE] service=cp event=run_cancelled runId={}", runId);
        if (dispatchQueue.remove(runId)) {
            logger.info("[LIFECYCLE] service=cp event=chat_run_queue_removed_on_cancel runId={}", runId);
        }
    }
}
