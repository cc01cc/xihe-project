package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.SpawnAuthorization;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.SpawnInvocation;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.SpawnResult;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.Submission;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class SpawnSubmissionCoordinator {
    private static final Logger logger = LoggerFactory.getLogger(SpawnSubmissionCoordinator.class);
    private final ChatRunRepository chatRunRepository;
    private final SessionRepository sessionRepository;
    private final DbLockTimeout dbLockTimeout;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    private final McpInvocationService mcpInvocationService;
    private final DelegationBudgetService delegationBudgetService;
    private final ApprovalService approvalService;
    private final SessionParticipantService sessionParticipantService;
    private final BranchPathService branchPathService;
    private final com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence;
    private final SpawnChildSessionFactory childSessionFactory;
    private final SpawnContextSeeder contextSeeder;
    private final SpawnAuditWriter spawnAuditWriter;
    private final SpawnChildJoinProjection childJoinProjection;
    private final com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetDelegationGate targetDelegation;
    final com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetDelegationGate targetDelegationGate() {
        return targetDelegation;
    }
    private com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit sessionSnapshotAudit;
    @Autowired(required = false)
    private DerivedStateHintPublisher derivedStateHints;
    public SpawnSubmissionCoordinator(ChatRunRepository chatRunRepository,
                                      SessionRepository sessionRepository,
                                      DbLockTimeout dbLockTimeout,
                                      ObjectMapper objectMapper,
                                      EntityManager entityManager,
                                      McpInvocationService mcpInvocationService,
                                      DelegationBudgetService delegationBudgetService,
                                      ApprovalService approvalService,
                                      SessionParticipantService sessionParticipantService,
                                      BranchPathService branchPathService,
                                      com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence,
                                      SpawnChildSessionFactory childSessionFactory,
                                      SpawnContextSeeder contextSeeder,
                                      SpawnAuditWriter spawnAuditWriter,
                                      SpawnChildJoinProjection childJoinProjection,
                                      com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetDelegationGate targetDelegation) {
        this.chatRunRepository = chatRunRepository;
        this.sessionRepository = sessionRepository;
        this.dbLockTimeout = dbLockTimeout;
        this.objectMapper = objectMapper;
        this.entityManager = entityManager;
        this.mcpInvocationService = mcpInvocationService;
        this.delegationBudgetService = delegationBudgetService;
        this.approvalService = approvalService;
        this.sessionParticipantService = sessionParticipantService;
        this.branchPathService = branchPathService;
        this.persistence = persistence;
        this.childSessionFactory = childSessionFactory;
        this.contextSeeder = contextSeeder;
        this.spawnAuditWriter = spawnAuditWriter;
        this.childJoinProjection = childJoinProjection;
        this.targetDelegation = targetDelegation;
    }
    @Autowired(required = false)
    public void setSessionSnapshotAudit(com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit audit) {
        this.sessionSnapshotAudit = audit;
    }
    ChatSubmissionService.Submission persistPublic(String origin, String runId, String sessionId, String userId,
                                                   String workspaceId, String requestedBranchId,
                                                   String idempotencyKey, String requestHash, String provider,
                                                   String model, String toolMode, String providerConnectionId,
                                                   Long connectionRevision, String leaseOwner, String requestId,
                                                   String content, String attachmentsJson,
                                                   List<String> attachmentIds, String responderParticipantId,
                                                   boolean followUpAdmission,
                                                   String messageVisibility, String deliveryJson,
                                                   String preResolvedBranchId, Message preexistingUserMessage) {
        com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence.Persisted persisted =
                persistence.persist(origin, runId, sessionId, userId, workspaceId, requestedBranchId,
                        idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                        connectionRevision, leaseOwner, requestId, content, attachmentsJson,
                        attachmentIds, responderParticipantId, followUpAdmission, messageVisibility, deliveryJson,
                        preResolvedBranchId, preexistingUserMessage);
        RunPrincipalStampDiagnostics.logIfDerivedNull(logger, persisted.run());
        return new ChatSubmissionService.Submission(persisted.run(), persisted.userMessage());
    }
    @Transactional(readOnly = true)
    public SpawnInvocation prepareSpawnInvocation(String parentRunId, String toolCallId) {
        SpawnAgents.requireUuid(parentRunId, "parentRunId");
        SpawnAgents.requireUuid(toolCallId, "toolCallId");
        ChatRun parentRun = chatRunRepository.findById(UUID.fromString(parentRunId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        Session parentSession = sessionRepository.findById(UUID.fromString(parentRun.getSessionId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        if (parentSession.isArchived()
                || !parentSession.getUserId().equals(parentRun.getUserId())
                || !parentSession.getWorkspaceId().equals(parentRun.getWorkspaceId())) {
            throw SpawnAgents.spawnProvenanceConflict("Spawn parent Session and Run do not match");
        }
        requireWorkspaceSpawn(parentRun, parentSession);
        McpInvocationService.SpawnInvocationView invocation = requireSpawnInvocation(parentRunId, toolCallId);
        validateSpawnInvocation(parentRunId, invocation);
        SpawnAgents.SpawnArguments arguments = SpawnAgents.deriveSpawnArguments(invocation.argumentsPreview(), objectMapper, logger);
        contextSeeder.validateRefs(arguments);
        if (!SpawnAgents.isExecutableContextMode(arguments.contextMode())) {
            spawnAuditWriter.refused(parentRun, arguments, "context_mode_unsupported");
            throw SpawnAgents.contextModeUnsupported(arguments.contextMode());
        }
        return new SpawnInvocation(parentRunId, toolCallId, parentSession.getId().toString(),
                invocation.id(), parentRun.getUserId(), parentRun.getWorkspaceId(),
                SpawnAgents.uuidStr(parentRun.getAgentPrincipalId()), SpawnAgents.authorizationBody(arguments, objectMapper),
                arguments.targetAgentPrincipalId());
    }
    public void validateSpawnMcpArguments(SpawnInvocation invocation, String mcpBody) {
        if (mcpBody == null || mcpBody.isBlank()) {
            throw SpawnAgents.invalidSpawnArguments();
        }
        try {
            JsonNode request = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(mcpBody);
            JsonNode params = request == null ? null : request.get("params");
            JsonNode requestArguments = params == null ? null : params.get("arguments");
            if (request == null || !"tools/call".equals(request.path("method").asText())
                    || params == null || !ChatSubmissionService.SPAWN_TOOL_NAME.equals(params.path("name").asText())
                    || requestArguments == null || !requestArguments.isObject()) {
                throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_ARGUMENTS_CHANGED",
                        "MCP spawn arguments do not match the durable Agent tool call");
            }
            SpawnAgents.SpawnArguments fromRequest = SpawnAgents.deriveSpawnArguments(
                    requestArguments.toString(), objectMapper, logger);
            if (!SpawnAgents.authorizationBody(fromRequest, objectMapper)
                    .equals(invocation.authorizationBody())) {
                throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_ARGUMENTS_CHANGED",
                        "MCP spawn arguments do not match the durable Agent tool call");
            }
        } catch (JacksonException e) {
            logger.warn("[LIFECYCLE] service=cp event=spawn_mcp_arguments_rejected failureType={}",
                    e.getClass().getSimpleName());
            throw SpawnAgents.invalidSpawnArguments();
        }
    }
    @Transactional
    public SpawnResult createSpawnFromParent(String parentRunId, String toolCallId,
                                            SpawnAuthorization authorization) {
        SpawnAgents.requireUuid(parentRunId, "parentRunId");
        SpawnAgents.requireUuid(toolCallId, "toolCallId");
        if (authorization == null || authorization.authorizationBody() == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Spawn authorization is required");
        }
        SpawnAgents.LockedSpawnParent lockedParent = lockSpawnParent(parentRunId, null, null, null,
                () -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        ChatRun parentRun = lockedParent.run();
        Session parentSession = lockedParent.session();
        requireWorkspaceSpawn(parentRun, parentSession);
        SessionRunConcurrencyGate.requireActiveParentRunForSpawn(parentRun);
        McpInvocationService.SpawnInvocationView invocation = requireSpawnInvocation(parentRunId, toolCallId);
        validateSpawnInvocation(parentRunId, invocation);
        SpawnAgents.SpawnArguments arguments = SpawnAgents.deriveSpawnArguments(invocation.argumentsPreview(), objectMapper, logger);
        contextSeeder.validateRefs(arguments);
        if (!SpawnAgents.isExecutableContextMode(arguments.contextMode())) {
            spawnAuditWriter.refused(parentRun, arguments, "context_mode_unsupported");
            throw SpawnAgents.contextModeUnsupported(arguments.contextMode());
        }
        String content = arguments.prompt();
        String authorizationBody = SpawnAgents.authorizationBody(arguments, objectMapper);
        if (!authorizationBody.equals(authorization.authorizationBody())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_ARGUMENTS_CHANGED",
                    "Durable spawn arguments changed after authorization");
        }
        String requestHash = ChatRequestHash.calculate(objectMapper, content, parentRun.getProvider(),
                parentRun.getModel(), parentRun.getToolMode(), List.of(), Map.of());
        String idempotencyKey = toolCallId;
        ChatRun existingSpawn = chatRunRepository
                .findByUserIdAndIdempotencyKeyAndOrigin(parentRun.getUserId(), idempotencyKey,
                        ChatRun.ORIGIN_SPAWN)
                .orElse(null);
        if (existingSpawn != null) {
            if (!requestHash.equals(existingSpawn.getRequestHash())) {
                throw SpawnAgents.idempotencyConflict();
            }
            if (!parentRunId.equals(existingSpawn.getWaitingOnRunId())
                    || !toolCallId.equals(existingSpawn.getWaitingToolCallId())) {
                throw SpawnAgents.spawnProvenanceConflict("Existing child run is not linked from its parent spawn call");
            }
            Session existingSession = sessionRepository
                    .findByIdForUpdate(UUID.fromString(existingSpawn.getSessionId()))
                    .orElseThrow(() -> new IllegalStateException("Spawn session is missing"));
            entityManager.refresh(existingSession);
            return new SpawnResult(existingSession.getId().toString(), existingSpawn.getId().toString(),
                    SpawnAgents.childAgentPrincipalIdFor(arguments, parentRun), parentRun.getWorkspaceId());
        }
        SpawnAgents.requireExplicitTargetAccepts(targetDelegation, arguments, parentRun,
                parentSession, toolCallId);
        requireParentInteractionSurface(parentSession, parentRun, arguments);
        requireDelegationBudget(parentSession, parentRun, toolCallId);
        if (authorization.approvalGrantId() != null
                && !approvalService.consumeApprovedGrant(authorization.approvalGrantId(), parentRun.getUserId(),
                        parentRun.getWorkspaceId(), parentSession.getId().toString(), ChatSubmissionService.SPAWN_TOOL_NAME,
                        authorizationBody)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "APPROVAL_GRANT_INVALID",
                    "Spawn approval grant is invalid or no longer usable");
        }
        String childAgentPrincipalId = SpawnAgents.childAgentPrincipalIdFor(arguments, parentRun);
        Session childSession;
        int injectedAmount = 0;
        if (SpawnAgents.CONTEXT_MODE_FORK.equals(arguments.contextMode())) {
            Session sourceSession = arguments.targetSessionId() == null
                    ? parentSession
                    : childSessionFactory.resolveReuseTarget(arguments.targetSessionId(), parentSession,
                            parentRun, childAgentPrincipalId, arguments);
            childSession = childSessionFactory.createFresh(sourceSession, parentSession, parentRun,
                    childAgentPrincipalId);
            String forkAnchor = arguments.targetSessionId() == null
                    ? parentRun.getUserMessageId() : null;
            injectedAmount = contextSeeder.seedFork(sourceSession, childSession,
                    forkAnchor, parentRun.getUserId(), parentRun.getWorkspaceId());
        } else if (SpawnAgents.CONTEXT_MODE_REFS.equals(arguments.contextMode())) {
            childSession = childSessionFactory.createFresh(parentSession, parentRun, childAgentPrincipalId);
            try {
                injectedAmount = contextSeeder.seedRefs(childSession, parentRun, arguments);
            } catch (CpApiException refused) {
                if ("SPAWN_CONTEXT_REFS_UNRESOLVED".equals(refused.getCode())) {
                    spawnAuditWriter.refused(parentRun, arguments, "context_refs_unresolved");
                }
                throw refused;
            }
        } else {
            childSession = arguments.targetSessionId() == null
                    ? childSessionFactory.createFresh(parentSession, parentRun, childAgentPrincipalId)
                    : childSessionFactory.resolveReuseTarget(arguments.targetSessionId(), parentSession,
                            parentRun, childAgentPrincipalId, arguments);
        }
        String requestId = UUID.randomUUID().toString();
        String childRunId = UUID.randomUUID().toString();
        String childBranchId = branchPathService.ensureRootBranchId(childSession.getId().toString());
        String runProvider = childSession.getModelProvider() != null
                ? childSession.getModelProvider() : parentRun.getProvider();
        String runModel = childSession.getModelName() != null
                ? childSession.getModelName() : parentRun.getModel();
        String runConnectionId = childSession.getProviderConnectionId() != null
                ? childSession.getProviderConnectionId() : parentRun.getProviderConnectionId();
        Long runConnectionRevision = childSession.getConnectionRevision() != null
                ? childSession.getConnectionRevision() : parentRun.getConnectionRevision();
        Submission created = persistPublic(ChatRun.ORIGIN_SPAWN, childRunId, childSession.getId().toString(),
                parentRun.getUserId(), parentRun.getWorkspaceId(), childBranchId, idempotencyKey,
                requestHash,
                runProvider, runModel, parentRun.getToolMode(),
                runConnectionId, runConnectionRevision, null, requestId,
                content, "[]", List.of(), childSessionFactory.responderParticipantId(
                        childSession.getId(), childAgentPrincipalId), false,
                Message.VISIBILITY_USER, null,
                null, null);
        ChatRun childRun = created.run();
        childRun.setWaitingOnRunId(parentRun.getId().toString());
        childRun.setWaitingToolCallId(invocation.toolCallId());
        chatRunRepository.save(childRun);
        childJoinProjection.register(parentRun, childRun, invocation.toolCallId());
        parentRun.setStatus(com.cc01cc.p.xihe.cp.chat.RunWakeupService.AWAITING_CHILD_STATUS);
        if (parentRun.getAwaitingChildRunId() == null) {
            parentRun.setAwaitingChildRunId(childRun.getId().toString());
            parentRun.setAwaitingChildToolCallId(invocation.toolCallId());
        }
        chatRunRepository.save(parentRun);
        publishSpawnedHint(parentSession.getId().toString(), childSession.getId().toString(),
                childRun.getId().toString());
        spawnAuditWriter.created(parentRun, parentSession, childSession, created.run(),
                childAgentPrincipalId, arguments, authorization.approvalGrantId(), injectedAmount);
        return new SpawnResult(childSession.getId().toString(), created.run().getId().toString(),
                childAgentPrincipalId, parentRun.getWorkspaceId());
    }
    private void requireParentInteractionSurface(Session parentSession, ChatRun parentRun,
                                                 SpawnAgents.SpawnArguments arguments) {
        if (arguments.targetAgentPrincipalId() == null && parentRun.getAgentPrincipalId() == null) {
            throw parentPrincipalMissing();
        }
        if (sessionParticipantService.responderPrincipalIdFor(parentSession.getId(), null) == null) {
            throw com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission.agentSessionForbidden();
        }
    }
    private void requireDelegationBudget(Session parentSession, ChatRun parentRun, String toolCallId) {
        delegationBudgetService.requireWithinBudget(parentSession, parentRun, toolCallId);
    }
    static CpApiException parentPrincipalMissing() {
        return new CpApiException(HttpStatus.CONFLICT, "SPAWN_PARENT_PRINCIPAL_MISSING",
                "Parent Session has no agent principal; spawn would persist a NULL-principal run");
    }
    void publishSpawnedHint(String parentSessionId, String childSessionId, String childRunId) {
        if (derivedStateHints != null) {
            derivedStateHints.publishSpawned(parentSessionId, childSessionId, childRunId);
        }
    }
    SpawnAgents.LockedSpawnParent lockSpawnParent(String parentRunId,
                                              String expectedParentSessionId,
                                              String expectedUserId,
                                              String expectedWorkspaceId,
                                              Supplier<CpApiException> missingParent) {
        dbLockTimeout.apply();
        UUID parentRunUuid = UUID.fromString(parentRunId);
        ChatRun locator = chatRunRepository.findById(parentRunUuid).orElseThrow(missingParent);
        UUID parentSessionUuid = UUID.fromString(locator.getSessionId());
        Session parentSession = sessionRepository.findByIdForUpdate(parentSessionUuid)
                .orElseThrow(missingParent);
        entityManager.refresh(parentSession);
        ChatRun parentRun = chatRunRepository.findByIdForUpdate(parentRunUuid).orElseThrow(missingParent);
        entityManager.refresh(parentRun);
        if (!parentSessionUuid.equals(parentSession.getId())
                || !parentSessionUuid.equals(UUID.fromString(parentRun.getSessionId()))) {
            throw missingParent.get();
        }
        if (parentSession.isArchived()
                || !parentSession.getUserId().equals(parentRun.getUserId())
                || !parentSession.getWorkspaceId().equals(parentRun.getWorkspaceId())
                || (expectedParentSessionId != null
                        && !parentSessionUuid.toString().equals(expectedParentSessionId))
                || (expectedUserId != null && !expectedUserId.equals(parentRun.getUserId()))
                || (expectedWorkspaceId != null && !expectedWorkspaceId.equals(parentRun.getWorkspaceId()))) {
            throw SpawnAgents.spawnProvenanceConflict("Spawn parent Session and Run do not match the request");
        }
        return new SpawnAgents.LockedSpawnParent(parentSession, parentRun);
    }
    private McpInvocationService.SpawnInvocationView requireSpawnInvocation(String parentRunId, String toolCallId) {
        return mcpInvocationService
                .findSpawnInvocation(parentRunId, toolCallId)
                .orElseGet(() -> rejectUnmatchedSpawnInvocation(toolCallId));
    }
    private McpInvocationService.SpawnInvocationView rejectUnmatchedSpawnInvocation(String toolCallId) {
        if (mcpInvocationService.existsAgentInvocation(toolCallId)) {
            throw SpawnAgents.agentSpawnForbidden("Durable invocation belongs to a different parent run");
        }
        throw new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_EVENT_NOT_FOUND", "Spawn item not found");
    }
    private void validateSpawnInvocation(String parentRunId, McpInvocationService.SpawnInvocationView invocation) {
        if (!parentRunId.equals(invocation.runId())
                || !McpInvocation.SOURCE_AGENT.equals(invocation.source())
                || !ChatSubmissionService.SPAWN_TOOL_NAME.equals(invocation.toolName())) {
            throw SpawnAgents.agentSpawnForbidden(
                    "Durable invocation is not an agent spawn_agent tool call of this parent run");
        }
    }
    private void requireWorkspaceSpawn(ChatRun parentRun, Session parentSession) {
        String isolation = parentSession.getIsolationMode() == null ? Session.ISOLATION_WORKSPACE : parentSession.getIsolationMode();
        if (!Session.ISOLATION_WORKSPACE.equals(isolation)) {
            throw SpawnAgents.agentSpawnForbidden("spawn_agent is available only to workspace-mode runs");
        }
    }
}
