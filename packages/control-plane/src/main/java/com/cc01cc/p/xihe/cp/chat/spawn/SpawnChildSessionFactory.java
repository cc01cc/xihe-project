package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1880: the two ways a spawn acquires its child Session — create a fresh {@code kind=spawn}
 * child, or resolve the existing child named by {@code targetSessionId}.
 *
 * <p>Extracted from {@code SpawnSubmissionCoordinator} because the coordinator crossed the
 * 500-line/150-line review limits. Behaviour, ordering and fail-closed checks are unchanged.</p>
 */
@Component
public class SpawnChildSessionFactory {

    private final SessionRepository sessionRepository;
    private final EntityManager entityManager;
    private final SessionParticipantService sessionParticipantService;
    private final AgentPrincipalService agentPrincipalService;
    private final com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService sessionConfigSnapshotService;
    private final SessionAllowedConfigService sessionAllowedConfigService;
    private final DelegationBudgetService delegationBudgetService;
    private final SpawnAuditWriter spawnAuditWriter;

    public SpawnChildSessionFactory(
            SessionRepository sessionRepository, EntityManager entityManager,
            SessionParticipantService sessionParticipantService,
            AgentPrincipalService agentPrincipalService,
            com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService sessionConfigSnapshotService,
            SessionAllowedConfigService sessionAllowedConfigService,
            DelegationBudgetService delegationBudgetService,
            SpawnAuditWriter spawnAuditWriter) {
        this.sessionRepository = sessionRepository;
        this.entityManager = entityManager;
        this.sessionParticipantService = sessionParticipantService;
        this.agentPrincipalService = agentPrincipalService;
        this.sessionConfigSnapshotService = sessionConfigSnapshotService;
        this.sessionAllowedConfigService = sessionAllowedConfigService;
        this.delegationBudgetService = delegationBudgetService;
        this.spawnAuditWriter = spawnAuditWriter;
    }

    /**
     * Historical path: a standard spawn child that inherits the parent's frozen config and gets the
     * one default-TO roster row the mention/wake chain needs (PLAN-0630 M1 / task-1520 ruling 3).
     */
    public Session createFresh(Session parentSession, ChatRun parentRun, String childAgentPrincipalId) {
        return createFresh(parentSession, parentSession, parentRun, childAgentPrincipalId);
    }

    /**
     * Source-aware creation used by {@code contextMode=fork}: provenance and frozen configuration
     * follow the session being forked, while the workspace/user still come from the spawning Run.
     */
    public Session createFresh(Session sourceSession, Session parentSession, ChatRun parentRun,
                               String childAgentPrincipalId) {
        Session childSession = new Session(parentRun.getWorkspaceId(), parentRun.getUserId(),
                parentSession.getTitle());
        childSession.setId(UUID.randomUUID());
        childSession.setKind(Session.KIND_SPAWN);
        childSession.setSpawnedFromSessionId(sourceSession.getId());
        childSession.setSpawnedFromRunId(parentRun.getId());
        childSession.setSpawnedAt(Instant.now());
        // task-1373: no per-Session cap column any more — the child's cap is resolved live from its
        // own principal at run time. The D-49 active-binding gate stays explicit here (fail-closed).
        agentPrincipalService.requireActiveWorkspaceBinding(childAgentPrincipalId,
                parentRun.getWorkspaceId());
        childSession.setModelProvider(sourceSession.getModelProvider());
        childSession.setModelName(sourceSession.getModelName());
        childSession.setProviderConnectionId(sourceSession.getProviderConnectionId());
        childSession.setConnectionRevision(sourceSession.getConnectionRevision());
        childSession.setApprovalMode(sourceSession.getApprovalMode());
        childSession.setContextTemplateLayer(sourceSession.getContextTemplateLayer());
        childSession.setContextTemplateId(sourceSession.getContextTemplateId());
        childSession.setContextTemplateVersion(sourceSession.getContextTemplateVersion());
        // task-1520 ruling 3: a child inherits the parent's frozen config and never re-merges the
        // upper layers; a parent without a snapshot is a broken V208 invariant, not a fallback case.
        childSession.setConfigSnapshot(sessionConfigSnapshotService
                .deriveForChild(sourceSession.getConfigSnapshot(), sourceSession.getId()));
        sessionRepository.saveAndFlush(childSession);
        sessionAllowedConfigService.freezeForChild(childSession.getId(),
                new SessionAllowedConfigService.ParentSnapshot(
                        sourceSession.getId(), sourceSession.getKind(), parentRun.getBudgetConsumed()),
                childSession.getConfigSnapshot());
        // PLAN-0630 M1 (BL-192 / D23-13): a spawn child is a standard Session, so it must own
        // a default TO set (same rule as create/fork). Existing children are not backfilled.
        sessionParticipantService.ensureDefaultToParticipant(childSession.getId(), childAgentPrincipalId);
        return childSession;
    }

    /**
     * task-1880: {@code targetSessionId} must name an existing spawn child of the SAME root tree,
     * workspace and owner, whose default-TO agent is the one this spawn is addressed to. Any mismatch
     * fails closed before a run row is written.
     */
    public Session resolveReuseTarget(String targetSessionId, Session parentSession, ChatRun parentRun,
                                      String childAgentPrincipalId,
                                      SpawnAgents.SpawnArguments arguments) {
        UUID targetUuid = UUID.fromString(targetSessionId);
        Session target = sessionRepository.findByIdForUpdate(targetUuid)
                .orElseThrow(() -> {
                    spawnAuditWriter.refused(parentRun, arguments, "target_session_not_found");
                    return new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_TARGET_SESSION_NOT_FOUND",
                            "Spawn target Session not found");
                });
        entityManager.refresh(target);
        if (target.isArchived()) {
            refused(parentRun, arguments, "target_session_archived");
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_TARGET_SESSION_ARCHIVED",
                    "Spawn target Session is archived");
        }
        if (target.getId().equals(parentSession.getId())) {
            refused(parentRun, arguments, "target_session_is_parent");
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_TARGET_IS_PARENT",
                    "targetSessionId must name a child Session, not the parent itself");
        }
        if (!Session.KIND_SPAWN.equals(target.getKind())) {
            refused(parentRun, arguments, "target_session_not_spawn_child");
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_TARGET_NOT_CHILD",
                    "targetSessionId must name an existing spawn child Session");
        }
        if (!parentRun.getWorkspaceId().equals(target.getWorkspaceId())
                || !parentRun.getUserId().equals(target.getUserId())) {
            refused(parentRun, arguments, "target_session_owner_mismatch");
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_TARGET_OUT_OF_TREE",
                    "Spawn target Session belongs to another workspace or owner");
        }
        String parentRoot = delegationBudgetService.rootSessionIdOf(parentSession);
        String targetRoot = delegationBudgetService.rootSessionIdOf(target);
        if (parentRoot == null || !parentRoot.equals(targetRoot)) {
            refused(parentRun, arguments, "target_session_out_of_tree");
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_TARGET_OUT_OF_TREE",
                    "Spawn target Session is not inside the parent's session tree");
        }
        String targetPrimary = sessionParticipantService.defaultToPrincipalIdFor(target.getId())
                .map(UUID::toString).orElse(null);
        if (targetPrimary == null || !targetPrimary.equals(childAgentPrincipalId)) {
            refused(parentRun, arguments, "target_principal_mismatch");
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_TARGET_PRINCIPAL_MISMATCH",
                    "Spawn target Session's agent principal does not match this spawn");
        }
        return target;
    }

    /** The roster row admission must freeze with for a targeted spawn/delegation. */
    public String responderParticipantId(UUID sessionId, String agentPrincipalId) {
        return sessionParticipantService
                .participantIdForPrincipal(sessionId, UUID.fromString(agentPrincipalId))
                .map(UUID::toString)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_NOT_FOUND",
                        "The spawned Run target is not a participant of its Session"));
    }

    private void refused(ChatRun parentRun, SpawnAgents.SpawnArguments arguments, String reason) {
        spawnAuditWriter.refused(parentRun, arguments, reason);
    }
}
