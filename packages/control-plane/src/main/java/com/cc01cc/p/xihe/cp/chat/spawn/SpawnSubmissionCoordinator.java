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

/**
 * task-1232 split (cp-chat-submission-service) cut 4: the spawn cluster.
 *
 * <p>Same Java package, different directory ({@code chat/spawn}) — the precedent {@code chat/run}
 * (task-1265) set. Same package keeps the records {@code McpProxyController} and the tests resolve
 * by qualified name ({@code ChatSubmissionService.SpawnResult}) untouched. The human delegation
 * route lives in a sibling class, {@link DelegationSubmissionCoordinator}; the stateless helpers
 * live in {@link SpawnAgents} so no class exceeds the 500-line threshold.</p>
 *
 * <p>The five public entry points stay on {@code ChatSubmissionService} as one-line forwarders, so
 * no caller or test signature changes.</p>
 */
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
    /** Delegation shares this one target gate; package-private so the sibling can reuse it. */
    final com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetDelegationGate targetDelegationGate() {
        return targetDelegation;
    }
    /** task-542: freeze-audit for the child Session this cluster creates; fail-open, same contract. */
    private com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit sessionSnapshotAudit;
    /** optional by contract: a missing hint publisher must not fail a durable spawn (task-21/F1). */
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

    /** task-542: the setter moved with the child-Session creation it feeds. */
    @Autowired(required = false)
    public void setSessionSnapshotAudit(com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit audit) {
        this.sessionSnapshotAudit = audit;
    }

    /** The admission write lives in chat/persist; keeps the public Submission result type. */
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

        // PLAN-0464 T2.1: spawn provenance is the Chat domain (Run/Session) plus
        // the 0463 execution-domain invocation row, never an operation-record item.
        McpInvocationService.SpawnInvocationView invocation = requireSpawnInvocation(parentRunId, toolCallId);
        validateSpawnInvocation(parentRunId, invocation);
        SpawnAgents.SpawnArguments arguments = SpawnAgents.deriveSpawnArguments(invocation.argumentsPreview(), objectMapper, logger);
        contextSeeder.validateRefs(arguments);
        // task-1880: refuse a mode we cannot materialise before an approval row is ever created.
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
            // task-1880: compare the canonical form, not the raw object. A legacy prompt-only body
            // and a body that spells out the same defaults normalise to the same spawn; any changed
            // explicit value (prompt/target/mode/refs/snapshot) still differs and is refused.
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
        // Admission runs before any durable read: a terminal/dead parent run
        // rejects the spawn with the domain conflict code, not a lookup miss.
        SessionRunConcurrencyGate.requireActiveParentRunForSpawn(parentRun);

        // PLAN-0464 T2.1: provenance comes from the 0463 invocation row plus the
        // locked Chat domain, never from an operation-record root/item.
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

        // The spawn idempotency key is the canonical tool call id: a stable
        // execution-domain identity instead of a retired operation-record row id.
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

        // task-1889: target-side consent is re-checked inside the parent locks. The pre-approval
        // mirror in AgentSpawnAuthorizationService prevents a modal; this is the authoritative
        // fence for a target that changed its mind after the approval was granted. A no-target
        // call is self-derivation, not delegation to another principal: the caller's own
        // accepts_delegation must not veto its own clone. An explicit self-target is likewise a
        // clone of the caller. Only a different explicit target is target-side governance.
        SpawnAgents.requireExplicitTargetAccepts(targetDelegation, arguments, parentRun,
                parentSession, toolCallId);

        // PLAN-0407 T2.5：cancel 获胜拒绝新 spawn——门在 child Session 创建之前，
        // 拒绝路径零写入。PLAN-0464 把同一门提到 invocation 读取之前，使死 run
        // 报 admission conflict 而不是 lookup miss（行锁内状态不可能并发变化）。

        requireParentInteractionSurface(parentSession, parentRun, arguments);
        requireDelegationBudget(parentSession, parentRun, toolCallId);

        // PLAN-0689 A6 (design §3-B/B1): the child's cap used to be the intersection of the parent
        // Session's frozen snapshot with the chosen principal's current cap. That input is dropped —
        // a run's cap is resolved live from its own principal (run stamp / lease cap) — while the
        // snapshot column survives (A7/D-54) as an authorization input: the write below stores the
        // the default TO's binding-time cap. The child principal's active binding is still re-validated
        // below in persist() → bindOrValidateAgentSession → resolveAgent + requireActiveWorkspaceBinding.
        if (authorization.approvalGrantId() != null
                && !approvalService.consumeApprovedGrant(authorization.approvalGrantId(), parentRun.getUserId(),
                        parentRun.getWorkspaceId(), parentSession.getId().toString(), ChatSubmissionService.SPAWN_TOOL_NAME,
                        authorizationBody)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "APPROVAL_GRANT_INVALID",
                    "Spawn approval grant is invalid or no longer usable");
        }

        // PLAN-0689 A6 (design §3-C / invariant §2.4): the child inherits the *initiating Run's*
        // principal — never the parent Session column. One local is threaded through the four uses
        // below so the roster row, the child Run stamp and the audit detail cannot disagree.
        String childAgentPrincipalId = SpawnAgents.childAgentPrincipalIdFor(arguments, parentRun);
        // task-1880: targetSessionId reuses an existing child; fork/refs create a new child.
        Session childSession;
        int injectedAmount = 0;
        if (SpawnAgents.CONTEXT_MODE_FORK.equals(arguments.contextMode())) {
            Session sourceSession = arguments.targetSessionId() == null
                    ? parentSession
                    : childSessionFactory.resolveReuseTarget(arguments.targetSessionId(), parentSession,
                            parentRun, childAgentPrincipalId, arguments);
            childSession = childSessionFactory.createFresh(sourceSession, parentSession, parentRun,
                    childAgentPrincipalId);
            // The parent Run's prompt only belongs to the parent Session. An explicit target fork
            // anchors on that target's latest visible message instead of borrowing a foreign message.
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
        // PLAN-0464 T2.1: the waiting link lives on the child run row itself.
        ChatRun childRun = created.run();
        childRun.setWaitingOnRunId(parentRun.getId().toString());
        childRun.setWaitingToolCallId(invocation.toolCallId());
        chatRunRepository.save(childRun);
        // task-1880: record every child, not only the scalar V191 anchor. The join projection is
        // the complete set used by wakeup/recovery; delegation_policy.maxCount remains the only
        // fan-out budget.
        childJoinProjection.register(parentRun, childRun, invocation.toolCallId());
        // task-1592: the parent-side mirror of the awaiting link, written in THIS transaction.
        // Without it nothing ever enters awaiting_child, so RunWakeupService has no parent to wake
        // and the suspension columns stay dead. The columns are scalars (V191), so a fan-out keeps
        // the FIRST child as the compatibility anchor; the projection above is the complete join.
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

    /**
     * PLAN-0678 T2.2 (BL-347) + PLAN-0689 A1: the parent must have a usable agent principal on the
     * initiating Run, and its Session a default-TO roster row. Same two refusals, moved out of the
     * transaction body so {@code createSpawnFromParent} stays under the review length limit.
     */
    private void requireParentInteractionSurface(Session parentSession, ChatRun parentRun,
                                                 SpawnAgents.SpawnArguments arguments) {
        if (arguments.targetAgentPrincipalId() == null && parentRun.getAgentPrincipalId() == null) {
            throw parentPrincipalMissing();
        }
        if (sessionParticipantService.responderPrincipalIdFor(parentSession.getId(), null) == null) {
            throw com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission.agentSessionForbidden();
        }
    }

    /**
     * PLAN-0630 M1: the delegation budget gate. Position is load-bearing (INV-8 + INV-1): after the
     * idempotency replay (a retry of the SAME tool call must not be refused by the slot it already
     * owns) and before {@code consumeApprovedGrant} (a refusal must not burn a one-shot approval).
     * It also runs inside the parent Session+Run locks, so two concurrent spawns cannot both pass.
     */
    private void requireDelegationBudget(Session parentSession, ChatRun parentRun, String toolCallId) {
        delegationBudgetService.requireWithinBudget(parentSession, parentRun, toolCallId);
    }

    /**
     * PLAN-0655: the canonical spawn body for a human-authored delegation task. The same shape the
     * MCP surface produces, so approval reuse keys (sessionId + tool + canonical hash) behave the
     * same on both surfaces — one grant can approve either channel without a second mechanism.
     */

    /** PLAN-0678 T2.2: the one refusal for "parent has no agent principal". */
    static CpApiException parentPrincipalMissing() {
        return new CpApiException(HttpStatus.CONFLICT, "SPAWN_PARENT_PRINCIPAL_MISSING",
                "Parent Session has no agent principal; spawn would persist a NULL-principal run");
    }

    /**
     * task-21 / F1：spawn 创建后把「父会话该重读 derived-state」这件事 hint 出去（失败不影响提交）。
     * 发送端缺席 / 发送失败都只是少一条 best-effort 提示，见 {@link DerivedStateHintPublisher}。
     */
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


    /**
     * PLAN-0464 T2.1: resolves the durable spawn tool call from the execution
     * domain. A tool call that exists under another parent run is a cross-parent
     * reference (403); a tool call that does not exist at all is missing (404).
     * PLAN-0470 (decision #16): the read goes through the MCP owner service —
     * a bounded provenance view, never the invocation repository/entity.
     */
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

    /** PLAN-0464 T2.1: invocation-side equivalent of the retired item check. */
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
