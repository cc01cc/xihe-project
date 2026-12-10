package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.SpawnAuthorization;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.SpawnResult;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService.Submission;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-1232 split (cp-chat-submission-service) cut 4c: the human delegation route.
 *
 * <p>Split out of {@link SpawnSubmissionCoordinator} so neither class exceeds the 500-line
 * threshold. It reuses the spawn coordinator's package-private lock / hint / persist helpers, so
 * both routes share one lock ordering and one audit shape. The untargeted authorization-body helper
 * and the argument parser live in {@link SpawnAgents}.</p>
 */
@Service
public class DelegationSubmissionCoordinator {

    private final ChatRunRepository chatRunRepository;
    private final SessionRepository sessionRepository;
    private final ObjectMapper objectMapper;
    private final DelegationBudgetService delegationBudgetService;
    private final ApprovalService approvalService;
    private final AuditLogger auditLogger;
    private final SessionParticipantService sessionParticipantService;
    private final BranchPathService branchPathService;
    private final com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService agentPrincipalService;
    private final SpawnSubmissionCoordinator spawnCoordinator;
    private final TransactionTemplate transactionTemplate;
    /** task-1889 / INV-7: refusal audit survives the rolled-back business transaction. */
    private final TransactionTemplate refusalAuditTransaction;
    /** task-1520: the delegated child's config document is derived from the parent's snapshot. */
    @Autowired
    private com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService sessionConfigSnapshotService;
    /** task-1522: the delegated child's allowed rows are written from the inherited document. */
    @Autowired
    private com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService sessionAllowedConfigService;
    /** task-542: the child Session freeze-audit for the delegation route. */
    private com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit sessionSnapshotAudit;

    public DelegationSubmissionCoordinator(ChatRunRepository chatRunRepository,
                                           SessionRepository sessionRepository,
                                           ObjectMapper objectMapper,
                                           DelegationBudgetService delegationBudgetService,
                                           ApprovalService approvalService,
                                           AuditLogger auditLogger,
                                           SessionParticipantService sessionParticipantService,
                                           BranchPathService branchPathService,
                                           com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService agentPrincipalService,
                                           SpawnSubmissionCoordinator spawnCoordinator,
                                           PlatformTransactionManager transactionManager) {
        this.chatRunRepository = chatRunRepository;
        this.sessionRepository = sessionRepository;
        this.objectMapper = objectMapper;
        this.delegationBudgetService = delegationBudgetService;
        this.approvalService = approvalService;
        this.auditLogger = auditLogger;
        this.sessionParticipantService = sessionParticipantService;
        this.branchPathService = branchPathService;
        this.agentPrincipalService = agentPrincipalService;
        this.spawnCoordinator = spawnCoordinator;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.refusalAuditTransaction = new TransactionTemplate(transactionManager);
        this.refusalAuditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSessionSnapshotAudit(com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit audit) {
        this.sessionSnapshotAudit = audit;
    }

    public String delegationAuthorizationBody(String task) {
        return SpawnAgents.authorizationBody(task, objectMapper);
    }

    /**
     * PLAN-0655: create the delegated child Session + its first Run (task as the user Message).
     * INV-8 ordering mirrors createSpawnFromParent: idempotency replay, then the budget gate, then
     * the one-shot approval consume, then the rows — so a replay never re-pays the budget and a
     * budget refusal never burns the approval.
     *
     * <p>Provenance is complete by construction: the terminal-settlement path rejects a spawn child
     * without {@code spawned_from_{session,run}_id} + a waiting link (ChatRunTerminalService.
     * lockParentLink), so the child carries the parent session's latest run as its provenance anchor
     * and the idempotency key as the waiting tool-call id. The waiting link is bookkeeping only — the
     * human route never waits on the parent run.</p>
     */
    public SpawnResult createDelegation(String parentRunId, String agentPrincipalId, String task,
                                        String idempotencyKey, SpawnAuthorization authorization) {
        // The business transaction scope is explicit here so the refusal catch is genuinely outside it.
        // If @Transactional were left on this public method, the catch would still run before the proxy
        // commits/rolls back and the REFUSES_NEW audit row would be erased by the outer rollback.
        try {
            return transactionTemplate.execute(status -> createDelegationInTransaction(
                    parentRunId, agentPrincipalId, task, idempotencyKey, authorization));
        } catch (com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetRefusedException refused) {
            // task-1889 / INV-7: the target refusal is decided inside the transaction and would roll
            // back an audit row written there. This method is the first frame outside that
            // transaction, so the one durable row is written exactly once.
            if (refused.auditDetail() != null) {
                refusalAuditTransaction.executeWithoutResult(status -> auditLogger.recordDurableChange(
                        refused.auditActorUserId(), refused.auditWorkspaceId(), "agent_spawn_refused",
                        "chat_session", refused.auditResourceId(), refused.auditDetail()));
            }
            throw refused;
        }
    }

    private SpawnResult createDelegationInTransaction(String parentRunId, String agentPrincipalId,
                                                      String task, String idempotencyKey,
                                                      SpawnAuthorization authorization) {
        SpawnAgents.requireUuid(parentRunId, "parentRunId");
        SpawnAgents.requireUuid(agentPrincipalId, "agentPrincipalId");
        if (task == null || task.isBlank() || task.length() > 4000) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "task must be 1..4000 characters");
        }
        if (authorization == null || authorization.authorizationBody() == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Delegation authorization is required");
        }

        SpawnAgents.LockedSpawnParent lockedParent = spawnCoordinator.lockSpawnParent(parentRunId, null, null, null,
                () -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        ChatRun parentRun = lockedParent.run();
        Session parentSession = lockedParent.session();

        // PLAN-0678 T2.2 (BL-347): the same refusal on the human delegation route. The child names
        // its own principal, but a NULL-principal parent still means the derived chain has no
        // trustworthy owner; refuse with the shared diagnostic code instead of deriving silently.
        // PLAN-0689 A6 (R1/design §3-C): "the parent" is the initiating Run — the Session column is
        // being dropped and was only ever a copy of this value.
        if (parentRun.getAgentPrincipalId() == null) {
            throw spawnCoordinator.parentPrincipalMissing();
        }

        // Idempotency replay first: a retry of the SAME key must not re-pay the budget.
        ChatRun existing = chatRunRepository
                .findByUserIdAndIdempotencyKeyAndOrigin(parentRun.getUserId(), idempotencyKey,
                        ChatRun.ORIGIN_SPAWN)
                .orElse(null);
        if (existing != null) {
            Session existingSession = sessionRepository
                    .findByIdForUpdate(UUID.fromString(existing.getSessionId()))
                    .orElseThrow(() -> new IllegalStateException("Delegation session is missing"));
            // PLAN-0689 A6 (R1): replay echoes the principal the existing child Run was stamped with —
            // the Run column is the fact source, the Session column is a copy awaiting the drop.
            return new SpawnResult(existingSession.getId().toString(), existing.getId().toString(),
                    SpawnAgents.uuidStr(existing.getAgentPrincipalId()), existingSession.getWorkspaceId());
        }

        // task-1889: the human delegation route is a spawn target selection too. The same
        // target-side gate applies before budget consumption and any child write.
        if (spawnCoordinator.targetDelegationGate() != null) {
            spawnCoordinator.targetDelegationGate().requireTargetAcceptsWithoutAudit(
                    agentPrincipalId, parentRun.getUserId(), parentRun.getWorkspaceId(),
                    parentSession.getId().toString(), parentRun.getId().toString(), idempotencyKey,
                    SpawnAgents.uuidStr(parentRun.getAgentPrincipalId()));
        }

        // INV-8: budget BEFORE the approval consume (below), inside the parent Session+Run locks.
        DelegationRefusedException budget = null;
        try {
            delegationBudgetService.requireWithinBudget(parentSession, parentRun, idempotencyKey);
        } catch (DelegationRefusedException refused) {
            budget = refused;
        }
        if (budget != null) {
            throw budget;
        }

        if (authorization.approvalGrantId() != null
                && !approvalService.consumeApprovedGrant(authorization.approvalGrantId(),
                        parentRun.getUserId(), parentRun.getWorkspaceId(),
                        parentSession.getId().toString(), ChatSubmissionService.SPAWN_TOOL_NAME,
                        authorization.authorizationBody())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "APPROVAL_GRANT_INVALID",
                    "Delegation approval grant is invalid or no longer usable");
        }

        // Chosen principal: must be visible/bound in this workspace. task-1373: the per-Session cap
        // column is gone, so only the D-49 active-binding gate is needed here (it fails closed with
        // its own 404/409 code, which the contract maps verbatim).
        agentPrincipalService.requireActiveWorkspaceBinding(
                agentPrincipalId, parentRun.getWorkspaceId());

        String requestHash = ChatRequestHash.calculate(objectMapper, task,
                parentRun.getProvider(), parentRun.getModel(), parentRun.getToolMode(),
                List.of(), Map.of());

        Session childSession = new Session(parentRun.getWorkspaceId(), parentRun.getUserId(),
                parentSession.getTitle());
        childSession.setId(UUID.randomUUID());
        childSession.setKind(Session.KIND_SPAWN);
        childSession.setSpawnedFromSessionId(parentSession.getId());
        childSession.setSpawnedFromRunId(parentRun.getId());
        childSession.setSpawnedAt(Instant.now());
        childSession.setModelProvider(parentSession.getModelProvider());
        childSession.setModelName(parentSession.getModelName());
        childSession.setProviderConnectionId(parentSession.getProviderConnectionId());
        childSession.setConnectionRevision(parentSession.getConnectionRevision());
        childSession.setApprovalMode(parentSession.getApprovalMode());
        childSession.setContextTemplateLayer(parentSession.getContextTemplateLayer());
        childSession.setContextTemplateId(parentSession.getContextTemplateId());
        childSession.setContextTemplateVersion(parentSession.getContextTemplateVersion());
        // task-1520 ruling 3: the delegated child inherits the parent's frozen config; a parent
        // without a snapshot is a broken V208 invariant, not a path to re-merge the upper layers.
        childSession.setConfigSnapshot(sessionConfigSnapshotService
                .deriveForChild(parentSession.getConfigSnapshot(), parentSession.getId()));
        sessionRepository.saveAndFlush(childSession);
        sessionAllowedConfigService.freezeForChild(childSession.getId(),
                new com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService.ParentSnapshot(
                        parentSession.getId(), parentSession.getKind(), parentRun.getBudgetConsumed()),
                childSession.getConfigSnapshot());
        sessionParticipantService.ensureDefaultToParticipant(childSession.getId(), agentPrincipalId);
        String childResponderParticipantId = sessionParticipantService
                .participantIdForPrincipal(childSession.getId(), UUID.fromString(agentPrincipalId))
                .map(UUID::toString)
                .orElseThrow(() -> new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                        "PARTICIPANT_NOT_FOUND",
                        "The delegated Run target is not a participant of its Session"));

        String requestId = UUID.randomUUID().toString();
        String childRunId = UUID.randomUUID().toString();
        String childBranchId = branchPathService.ensureRootBranchId(childSession.getId().toString());
        Submission created = spawnCoordinator.persistPublic(ChatRun.ORIGIN_SPAWN, childRunId, childSession.getId().toString(),
                parentRun.getUserId(), parentRun.getWorkspaceId(), childBranchId, idempotencyKey,
                requestHash, parentRun.getProvider(), parentRun.getModel(), parentRun.getToolMode(),
                parentRun.getProviderConnectionId(), parentRun.getConnectionRevision(), null, requestId,
                task, "[]", List.of(), childResponderParticipantId, false,
                Message.VISIBILITY_USER, null,
                null, null);
        ChatRun childRun = created.run();
        childRun.setWaitingOnRunId(parentRun.getId().toString());
        // The waiting tool-call column is a 36-char uuid string, and settlement only compares it for
        // equality with the anchor — derive a stable uuid from the idempotency key instead of storing
        // the (longer) key itself. Stable: a replay recomputes the same value.
        childRun.setWaitingToolCallId(
                java.util.UUID.nameUUIDFromBytes(idempotencyKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString());
        chatRunRepository.save(childRun);
        spawnCoordinator.publishSpawnedHint(parentSession.getId().toString(), childSession.getId().toString(),
                childRun.getId().toString());

        tools.jackson.databind.node.ObjectNode detail = objectMapper.createObjectNode();
        detail.put("authorizationAction", "SPAWN_AGENT");
        detail.put("parentSessionId", parentSession.getId().toString());
        detail.put("parentRunId", parentRun.getId().toString());
        detail.put("childSessionId", childSession.getId().toString());
        detail.put("childRunId", childRun.getId().toString());
        detail.put("agentPrincipalId", agentPrincipalId);
        if (authorization.approvalGrantId() != null) {
            detail.put("approvalRequestId", authorization.approvalGrantId());
        }
        auditLogger.recordDurableChange(parentRun.getUserId(), parentRun.getWorkspaceId(),
                "agent_delegation_created", "chat_session", childSession.getId().toString(), detail.toString());

        return new SpawnResult(childSession.getId().toString(), childRun.getId().toString(),
                agentPrincipalId, parentRun.getWorkspaceId());
    }

    /** PLAN-0678 T2.2: the one refusal for "parent has no agent principal". */

}
