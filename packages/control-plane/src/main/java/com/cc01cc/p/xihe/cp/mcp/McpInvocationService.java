package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.mcp.entity.McpAttempt;
import com.cc01cc.p.xihe.cp.mcp.entity.McpDispatchHistory;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.policy.SafePolicySummary;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpAttemptRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpDispatchHistoryRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.run.RunRootGrants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class McpInvocationService {
    private static final Logger logger = LoggerFactory.getLogger(McpInvocationService.class);
    private static final List<String> TERMINAL_STATUSES = List.of(
            McpInvocation.STATUS_COMPLETED, McpInvocation.STATUS_FAILED,
            McpInvocation.STATUS_UNKNOWN, McpInvocation.STATUS_CANCELLED);
    public enum McpDispatchVerdict { COMPLETED, TOOL_ERROR, PROTOCOL_ERROR, UNDECIDABLE }
    private final McpInvocationRepository invocations;
    private final McpAttemptRepository attempts;
    private final McpDispatchHistoryRepository history;
    private final ChatRunRepository chatRuns;
    private final DbLockTimeout dbLockTimeout;
    private final McpBudgetChargeService budgetChargeService;
    private final TerminalSandboxRegistry terminalSandboxes;
    private final RunRootGrants runRootGrants;
    private final TransactionTemplate newTransaction;
    public McpInvocationService(McpInvocationRepository invocations,
                                McpAttemptRepository attempts,
                                McpDispatchHistoryRepository history,
                                ChatRunRepository chatRuns,
                                DbLockTimeout dbLockTimeout,
                                PlatformTransactionManager transactionManager) {
        this(invocations, attempts, history, chatRuns, dbLockTimeout, null, null, null,
                transactionManager);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public McpInvocationService(McpInvocationRepository invocations,
                                McpAttemptRepository attempts,
                                McpDispatchHistoryRepository history,
                                ChatRunRepository chatRuns,
                                DbLockTimeout dbLockTimeout,
                                McpBudgetChargeService budgetChargeService,
                                TerminalSandboxRegistry terminalSandboxes,
                                RunRootGrants runRootGrants,
                                PlatformTransactionManager transactionManager) {
        this.invocations = invocations;
        this.attempts = attempts;
        this.history = history;
        this.chatRuns = chatRuns;
        this.dbLockTimeout = dbLockTimeout;
        this.budgetChargeService = budgetChargeService;
        this.terminalSandboxes = terminalSandboxes;
        this.runRootGrants = runRootGrants;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public record SpawnInvocationView(UUID id, String runId, String source, String toolName,
                                      String toolCallId, String argumentsPreview) {}
    @Transactional(readOnly = true)
    public boolean hasInvocationForSession(String sessionId) {
        return invocations.existsBySessionId(sessionId);
    }
    @Transactional(readOnly = true)
    public Optional<SpawnInvocationView> findSpawnInvocation(String parentRunId, String toolCallId) {
        return invocations
                .findByRunIdAndToolCallIdAndSource(parentRunId, toolCallId, McpInvocation.SOURCE_AGENT)
                .map(invocation -> new SpawnInvocationView(
                        invocation.getId(), invocation.getRunId(), invocation.getSource(),
                        invocation.getToolName(), invocation.getToolCallId(),
                        invocation.getArgumentsPreview()));
    }
    @Transactional(readOnly = true)
    public boolean existsAgentInvocation(String toolCallId) {
        return invocations.findBySourceAndToolCallId(McpInvocation.SOURCE_AGENT, toolCallId).isPresent();
    }
    public record InvocationContextView(String status, String sessionId, String userId,
                                        String workspaceId, String runId, String toolName) {}
    @Transactional(readOnly = true)
    public Optional<InvocationContextView> findAgentInvocationContext(String runId, String toolCallId) {
        return invocations
                .findByRunIdAndToolCallIdAndSource(runId, toolCallId, McpInvocation.SOURCE_AGENT)
                .map(invocation -> new InvocationContextView(
                        invocation.getStatus(), invocation.getSessionId(), invocation.getUserId(),
                        invocation.getWorkspaceId(), invocation.getRunId(), invocation.getToolName()));
    }
    @Transactional
    public void deleteSessionHistories(String sessionId) {
        history.deleteBySessionId(sessionId);
        attempts.deleteBySessionId(sessionId);
        invocations.deleteBySessionId(sessionId);
    }
    private record InvocationScope(String runId, String sessionId, String workspaceId, String userId) {}
    public Map<String, String> toolNamesByCallForRun(String runId) {
        Map<String, String> toolNamesByCall = new LinkedHashMap<>();
        for (McpInvocation invocation : invocations.findByRunIdOrderByCreatedAtAsc(runId)) {
            if (invocation.getToolCallId() != null && invocation.getToolName() != null) {
                toolNamesByCall.putIfAbsent(
                        invocation.getToolCallId().toLowerCase(java.util.Locale.ROOT),
                        invocation.getToolName());
            }
        }
        return Map.copyOf(toolNamesByCall);
    }
    public Optional<UUID> openAgentInvocation(String runId, String toolCallId, String toolName,
                                              String requestId, String argumentsPreview) {
        InvocationScope scope = agentScope(runId).orElse(null);
        if (scope == null) {
            return Optional.empty();
        }
        String canonicalToolCallId = canonicalUuidString(toolCallId);
        if (canonicalToolCallId == null) {
            logger.info("[LIFECYCLE] service=cp event=mcp_invocation_open_skipped runId={} reason=invalid_tool_call_id",
                    scope.runId());
            return Optional.empty();
        }
        Optional<UUID> existing = findAgentInvocationId(scope.runId(), canonicalToolCallId);
        if (existing.isPresent()) {
            return existing;
        }
        try {
            return newTransaction.execute(status -> {
                dbLockTimeout.apply();
                return Optional.of(create(scope.runId(), scope.sessionId(), scope.workspaceId(),
                        scope.userId(), canonicalToolCallId, toolName,
                        McpInvocation.SOURCE_AGENT, requestId, argumentsPreview).getId());
            });
        } catch (RuntimeException openFailure) {
            Optional<UUID> winner = findAgentInvocationId(scope.runId(), canonicalToolCallId);
            if (winner.isPresent()) {
                return winner;
            }
            logger.error("[LIFECYCLE] service=cp event=mcp_invocation_open_failed runId={} toolCallId={} failureType={}",
                    scope.runId(), canonicalToolCallId, openFailure.getClass().getName());
            return Optional.empty();
        }
    }
    private Optional<UUID> findAgentInvocationId(String runId, String canonicalToolCallId) {
        return invocations
                .findByRunIdAndToolCallIdAndSource(runId, canonicalToolCallId, McpInvocation.SOURCE_AGENT)
                .map(McpInvocation::getId);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<UUID> openDirectUserInvocation(String sessionId, String workspaceId, String userId,
                                                   String toolCallId, String toolName,
                                                   String requestId, String argumentsPreview) {
        try {
            dbLockTimeout.apply();
            String canonicalToolCallId = canonicalUuidString(toolCallId);
            if (canonicalToolCallId == null || workspaceId == null || userId == null) {
                return Optional.empty();
            }
            McpInvocation invocation = create(null, canonicalUuidString(sessionId), workspaceId, userId,
                    canonicalToolCallId, toolName, McpInvocation.SOURCE_DIRECT_USER,
                    requestId, argumentsPreview);
            return Optional.of(invocation.getId());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=mcp_invocation_direct_user_failed tool={} failureType={}",
                    toolName, e.getClass().getName(), e);
            return Optional.empty();
        }
    }
    private McpInvocation create(String runId, String sessionId, String workspaceId, String userId,
                                 String toolCallId, String toolName, String source,
                                 String requestId, String argumentsPreview) {
        McpInvocation invocation = new McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setRunId(runId);
        invocation.setSessionId(sessionId);
        invocation.setWorkspaceId(workspaceId);
        invocation.setUserId(userId);
        invocation.setToolCallId(toolCallId);
        invocation.setToolName(toolName == null || toolName.isBlank() ? "unknown" : toolName);
        invocation.setSource(source);
        invocation.setRequestId(canonicalUuidString(requestId));
        invocation.setArgumentsPreview(boundedPreview(argumentsPreview));
        invocation.setStatus(McpInvocation.STATUS_ACTIVE);
        invocations.saveAndFlush(invocation);
        appendHistory(invocation.getId(), null, McpDispatchHistory.EVENT_INVOCATION_OPENED,
                null, McpInvocation.STATUS_ACTIVE, "system", null);
        logger.info("[LIFECYCLE] service=cp event=mcp_invocation_opened invocationId={} source={} runId={} toolCallId={}",
                invocation.getId(), source, runId, toolCallId);
        return invocation;
    }
    private Optional<InvocationScope> agentScope(String runId) {
        Optional<UUID> runUuid = canonicalUuid(runId);
        if (runUuid.isEmpty()) {
            return Optional.empty();
        }
        Optional<ChatRun> run = chatRuns.findById(runUuid.get());
        if (run.isEmpty()) {
            logger.info("[LIFECYCLE] service=cp event=mcp_invocation_open_skipped runId={} reason=run_missing", runId);
            return Optional.empty();
        }
        ChatRun row = run.get();
        return Optional.of(new InvocationScope(row.getId().toString(), row.getSessionId(),
                row.getWorkspaceId(), row.getUserId()));
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<UUID> startDispatchAttempt(UUID invocationId, String requestId) {
        return startAttemptFor(invocationId, McpAttempt.STAGE_CP_FORWARD, "cp", requestId);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<UUID> startAgentToolAttempt(UUID invocationId, String requestId) {
        return startAttemptFor(invocationId, McpAttempt.STAGE_AGENT_TOOL, "agent", requestId);
    }
    private Optional<UUID> startAttemptFor(UUID invocationId, String stage, String module,
                                           String requestId) {
        if (invocationId == null) {
            return Optional.empty();
        }
        dbLockTimeout.apply();
        if (invocations.findById(invocationId).isEmpty()) {
            return Optional.empty();
        }
        String canonicalRequestId = canonicalUuidString(requestId);
        if (canonicalRequestId != null) {
            Optional<McpAttempt> existing = attempts.findByInvocationIdAndStageAndRequestId(
                    invocationId, stage, canonicalRequestId);
            if (existing.isPresent()) {
                return Optional.of(existing.get().getId());
            }
        }
        try {
            return Optional.of(startAttempt(invocationId, stage, module, canonicalRequestId).getId());
        } catch (DataIntegrityViolationException race) {
            return canonicalRequestId == null ? Optional.empty()
                    : attempts.findByInvocationIdAndStageAndRequestId(invocationId, stage,
                            canonicalRequestId).map(McpAttempt::getId);
        }
    }
    private McpAttempt startAttempt(UUID invocationId, String stage, String module, String requestId) {
        McpAttempt attempt = new McpAttempt();
        attempt.setId(UUID.randomUUID());
        attempt.setInvocationId(invocationId);
        attempt.setStage(stage);
        attempt.setModule(module);
        attempt.setRequestId(requestId);
        attempt.setRetryNo(attempts.findMaxRetryNo(invocationId, stage) + 1);
        attempt.setStatus(McpAttempt.STATUS_STARTED);
        attempt.setStartedAt(Instant.now());
        attempts.saveAndFlush(attempt);
        appendHistory(invocationId, attempt.getId(), McpDispatchHistory.EVENT_ATTEMPT_STARTED,
                null, McpAttempt.STATUS_STARTED, "system", null);
        logger.info("[LIFECYCLE] service=cp event=mcp_attempt_started invocationId={} attemptId={} stage={} retryNo={}",
                invocationId, attempt.getId(), stage, attempt.getRetryNo());
        return attempt;
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finishDispatchAttempt(UUID invocationId, UUID attemptId, int httpStatus,
                                      String errorCode, McpDispatchVerdict verdict) {
        if (attemptId == null) {
            return;
        }
        dbLockTimeout.apply();
        boolean succeeded = httpStatus >= 200 && httpStatus < 300 && errorCode == null;
        boolean unknown = errorCode != null && errorCode.endsWith("_UNKNOWN");
        String targetStatus = unknown ? McpAttempt.STATUS_UNKNOWN
                : succeeded ? McpAttempt.STATUS_SUCCEEDED : McpAttempt.STATUS_FAILED;
        try {
            attempts.finishStarted(attemptId, targetStatus, httpStatus, errorCode, null,
                    null, Instant.now(), Instant.now());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=mcp_attempt_finish_failed attemptId={} failureType={}",
                    attemptId, e.getClass().getName(), e);
            return;
        }
        String event = switch (targetStatus) {
            case McpAttempt.STATUS_SUCCEEDED -> McpDispatchHistory.EVENT_ATTEMPT_SUCCEEDED;
            case McpAttempt.STATUS_UNKNOWN -> McpDispatchHistory.EVENT_ATTEMPT_UNKNOWN;
            default -> McpDispatchHistory.EVENT_ATTEMPT_FAILED;
        };
        appendHistory(invocationId, attemptId, event, McpAttempt.STATUS_STARTED, targetStatus,
                "cp", null);
        if (unknown) {
            settle(invocationId, McpInvocation.STATUS_UNKNOWN, errorCode);
        } else if (!succeeded) {
            settle(invocationId, McpInvocation.STATUS_FAILED, errorCode);
        } else if (verdict == McpDispatchVerdict.TOOL_ERROR) {
            settle(invocationId, McpInvocation.STATUS_FAILED, "MCP_RESULT_IS_ERROR");
        } else if (verdict == McpDispatchVerdict.PROTOCOL_ERROR) {
            settle(invocationId, McpInvocation.STATUS_FAILED, "MCP_PROTOCOL_ERROR");
        } else {
            settle(invocationId, McpInvocation.STATUS_COMPLETED, null);
        }
    }
    public void beginTerminalSandbox(UUID invocationId) {
        TerminalSandboxRegistry registry = requireTerminalRegistry();
        McpInvocation invocation = invocations.findById(invocationId)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                        "MCP_INVOCATION_NOT_FOUND",
                        "terminal_start requires a durable MCP invocation"));
        registry.begin(new TerminalSandboxRegistry.BeginContext(invocation.getId(), invocation.getRunId(),
                invocation.getWorkspaceId(), invocation.getUserId(), invocation.getSessionId()));
    }
    public void activateTerminalSandbox(UUID invocationId, String responseBody) {
        TerminalSandboxRegistry registry = terminalRegistryOrNull();
        if (registry != null) {
            registry.activate(invocationId, responseBody);
        }
    }
    public void failTerminalSandbox(UUID invocationId, String reason, boolean unknown) {
        TerminalSandboxRegistry registry = terminalRegistryOrNull();
        if (registry != null) {
            registry.fail(invocationId, reason, unknown);
        }
    }
    public void closeTerminalSandbox(UUID invocationId, String responseBody) {
        TerminalSandboxRegistry registry = terminalRegistryOrNull();
        if (registry == null || invocationId == null) {
            return;
        }
        McpInvocation invocation = invocations.findById(invocationId).orElse(null);
        if (invocation == null) {
            return;
        }
        UUID runId = canonicalUuid(invocation.getRunId()).orElse(null);
        if (runId != null) {
            registry.closeByRun(runId, responseBody);
        }
    }
    private TerminalSandboxRegistry requireTerminalRegistry() {
        if (terminalSandboxes == null) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "TERMINAL_REGISTRY_UNAVAILABLE",
                    "terminal registry is unavailable");
        }
        return terminalSandboxes;
    }
    private TerminalSandboxRegistry terminalRegistryOrNull() {
        return terminalSandboxes;
    }
    public Optional<String> rootGrantsHeaderForRun(String runId) {
        return runRootGrants == null ? Optional.empty() : runRootGrants.headerForRun(runId);
    }
    public Optional<String> workingRootIdForRun(String runId) {
        Optional<UUID> runUuid = canonicalUuid(runId);
        if (runUuid.isEmpty()) {
            return Optional.empty();
        }
        return chatRuns.findById(runUuid.get())
                .map(ChatRun::getWorkingRoot)
                .map(root -> root.getRootId())
                .filter(java.util.Objects::nonNull)
                .map(UUID::toString);
    }
    public Optional<String> rootGrantsHeaderForCall(String runId, String toolName,
                                                    tools.jackson.databind.JsonNode arguments) {
        if (runRootGrants == null) {
            return Optional.empty();
        }
        return runRootGrants.headerForCall(runId, toolName, arguments);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finishAgentToolAttempt(UUID invocationId, UUID attemptId, boolean failed) {
        if (attemptId == null) {
            return;
        }
        dbLockTimeout.apply();
        String targetStatus = failed ? McpAttempt.STATUS_FAILED : McpAttempt.STATUS_SUCCEEDED;
        try {
            attempts.finishStarted(attemptId, targetStatus, failed ? 500 : 200,
                    failed ? "TOOL_FAILED" : null, null, null, Instant.now(), Instant.now());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=mcp_attempt_finish_failed attemptId={} failureType={}",
                    attemptId, e.getClass().getName(), e);
            return;
        }
        appendHistory(invocationId, attemptId,
                failed ? McpDispatchHistory.EVENT_ATTEMPT_FAILED : McpDispatchHistory.EVENT_ATTEMPT_SUCCEEDED,
                McpAttempt.STATUS_STARTED, targetStatus, "agent", null);
        settle(invocationId, failed ? McpInvocation.STATUS_FAILED : McpInvocation.STATUS_COMPLETED,
                failed ? "TOOL_FAILED" : null);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void settle(UUID invocationId, String status, String errorCode) {
        if (invocationId == null || !TERMINAL_STATUSES.contains(status)) {
            return;
        }
        dbLockTimeout.apply();
        McpInvocation invocation = invocations.findByIdForUpdate(invocationId).orElse(null);
        if (invocation == null || !McpInvocation.STATUS_ACTIVE.equals(invocation.getStatus())) {
            return;
        }
        invocation.setStatus(status);
        invocation.setErrorCode(errorCode);
        invocation.setFinishedAt(Instant.now());
        invocations.save(invocation);
        appendHistory(invocationId, null, McpDispatchHistory.EVENT_INVOCATION_SETTLED,
                McpInvocation.STATUS_ACTIVE, status, "system", null);
        logger.info("[LIFECYCLE] service=cp event=mcp_invocation_settled invocationId={} status={}",
                invocationId, status);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int settleStrandedForRun(String runId, String status, String errorCode) {
        if (runId == null || runId.isBlank() || !TERMINAL_STATUSES.contains(status)) {
            return 0;
        }
        dbLockTimeout.apply();
        int settled = 0;
        for (McpInvocation stranded : invocations.findByRunIdAndStatus(runId, McpInvocation.STATUS_ACTIVE)) {
            McpInvocation invocation = invocations.findByIdForUpdate(stranded.getId()).orElse(null);
            if (invocation == null || !McpInvocation.STATUS_ACTIVE.equals(invocation.getStatus())) {
                continue;
            }
            invocation.setStatus(status);
            invocation.setErrorCode(errorCode);
            invocation.setFinishedAt(Instant.now());
            invocations.save(invocation);
            appendHistory(invocation.getId(), null, McpDispatchHistory.EVENT_INVOCATION_SETTLED,
                    McpInvocation.STATUS_ACTIVE, status, "system", null);
            settled++;
        }
        return settled;
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordLateTermination(UUID invocationId, UUID attemptId, boolean confirmed) {
        dbLockTimeout.apply();
        McpInvocation invocation = invocations.findByIdForUpdate(invocationId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "MCP_INVOCATION_NOT_FOUND", "MCP invocation not found"));
        McpAttempt target = attemptId != null
                ? attempts.findById(attemptId).orElse(null)
                : attempts.findFirstByInvocationIdAndStatusOrderByStartedAtDesc(
                        invocationId, McpAttempt.STATUS_UNKNOWN).orElse(null);
        String fromStatus = target != null ? target.getStatus() : invocation.getStatus();
        String toStatus = confirmed ? McpAttempt.STATUS_LATE_CONFIRMED : "late_unconfirmed";
        if (target != null && McpAttempt.STATUS_UNKNOWN.equals(target.getStatus()) && confirmed) {
            attempts.confirmLate(target.getId(), Instant.now(), Instant.now());
        }
        if (confirmed && McpInvocation.STATUS_UNKNOWN.equals(invocation.getStatus())) {
            invocation.setStatus(McpInvocation.STATUS_COMPLETED);
            invocation.setFinishedAt(Instant.now());
            invocations.save(invocation);
        }
        appendHistory(invocationId, target != null ? target.getId() : null,
                McpDispatchHistory.EVENT_ATTEMPT_LATE_CONFIRMED, fromStatus, toStatus,
                "runtime", "{\"confirmed\":" + confirmed + "}");
        if (budgetChargeService != null) {
            budgetChargeService.releaseOnConfirmedTermination(invocationId, confirmed);
        }
        logger.info("[LIFECYCLE] service=cp event=mcp_late_termination invocationId={} attemptId={} confirmed={} fromStatus={}",
                invocationId, target != null ? target.getId() : null, confirmed, fromStatus);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void attachPolicySummary(UUID invocationId, String policySummaryJson) {
        if (invocationId == null || policySummaryJson == null || policySummaryJson.isBlank()) {
            return;
        }
        if (SafePolicySummary.parse(policySummaryJson).isEmpty()) {
            logger.warn("[LIFECYCLE] service=cp event=mcp_invocation_policy_summary_rejected invocationId={} reason=unsafe_shape",
                    invocationId);
            return;
        }
        dbLockTimeout.apply();
        McpInvocation invocation = invocations.findById(invocationId).orElse(null);
        if (invocation == null || (invocation.getPolicySummary() != null
                && !invocation.getPolicySummary().isBlank())) {
            return;
        }
        invocation.setPolicySummary(policySummaryJson);
        invocations.save(invocation);
    }
    public Optional<UUID> findAgentInvocation(String runId, String toolCallId) {
        Optional<UUID> runUuid = canonicalUuid(runId);
        Optional<UUID> toolCallUuid = canonicalUuid(toolCallId);
        if (runUuid.isEmpty() || toolCallUuid.isEmpty()) {
            return Optional.empty();
        }
        return invocations.findByRunIdAndToolCallIdAndSource(runUuid.get().toString(),
                toolCallUuid.get().toString(), McpInvocation.SOURCE_AGENT)
                .map(McpInvocation::getId);
    }
    public List<McpDispatchHistory> historyFor(UUID invocationId) {
        return history.findByInvocationIdOrderBySequenceAsc(invocationId);
    }
    private void appendHistory(UUID invocationId, UUID attemptId, String eventType,
                               String fromStatus, String toStatus, String actorType, String payload) {
        try {
            McpDispatchHistory row = new McpDispatchHistory();
            row.setId(UUID.randomUUID());
            row.setInvocationId(invocationId);
            row.setAttemptId(attemptId);
            row.setSequence(history.findMaxSequence(invocationId) + 1);
            row.setEventType(eventType);
            row.setFromStatus(fromStatus);
            row.setToStatus(toStatus);
            row.setActorType(actorType);
            row.setPayload(payload);
            history.save(row);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=mcp_dispatch_history_failed invocationId={} eventType={} failureType={}",
                    invocationId, eventType, e.getClass().getName(), e);
        }
    }
    private static Optional<UUID> canonicalUuid(String raw) {
        String canonical = canonicalUuidString(raw);
        if (canonical == null) {
            return Optional.empty();
        }
        return Optional.of(UUID.fromString(canonical));
    }
    private static String canonicalUuidString(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    private static String boundedPreview(String raw) {
        if (raw == null) {
            return null;
        }
        return raw.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                ? raw
                : raw.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
    }
}
