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
    private final TransactionTemplate refusalAuditTransaction;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService sessionConfigSnapshotService;
    @Autowired
    private com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService sessionAllowedConfigService;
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
    public SpawnResult createDelegation(String parentRunId, String agentPrincipalId, String task,
                                        String idempotencyKey, SpawnAuthorization authorization) {
        try {
            return transactionTemplate.execute(status -> createDelegationInTransaction(
                    parentRunId, agentPrincipalId, task, idempotencyKey, authorization));
        } catch (com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetRefusedException refused) {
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
        if (parentRun.getAgentPrincipalId() == null) {
            throw spawnCoordinator.parentPrincipalMissing();
        }
        ChatRun existing = chatRunRepository
                .findByUserIdAndIdempotencyKeyAndOrigin(parentRun.getUserId(), idempotencyKey,
                        ChatRun.ORIGIN_SPAWN)
                .orElse(null);
        if (existing != null) {
            Session existingSession = sessionRepository
                    .findByIdForUpdate(UUID.fromString(existing.getSessionId()))
                    .orElseThrow(() -> new IllegalStateException("Delegation session is missing"));
            return new SpawnResult(existingSession.getId().toString(), existing.getId().toString(),
                    SpawnAgents.uuidStr(existing.getAgentPrincipalId()), existingSession.getWorkspaceId());
        }
        if (spawnCoordinator.targetDelegationGate() != null) {
            spawnCoordinator.targetDelegationGate().requireTargetAcceptsWithoutAudit(
                    agentPrincipalId, parentRun.getUserId(), parentRun.getWorkspaceId(),
                    parentSession.getId().toString(), parentRun.getId().toString(), idempotencyKey,
                    SpawnAgents.uuidStr(parentRun.getAgentPrincipalId()));
        }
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
}
