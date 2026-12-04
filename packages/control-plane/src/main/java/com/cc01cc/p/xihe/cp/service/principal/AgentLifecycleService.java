package com.cc01cc.p.xihe.cp.service.principal;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * D-2002: the only Agent disable/enable writer.
 *
 * <p>Disable is a terminal boundary for new work, not just a flag: every live run token is
 * revoked, every in-flight run is driven through the existing cancellation service, every
 * participant projection is disabled, every wake projection is cancelled, and the session SSE
 * streams receive a lifecycle notice. Enable clears the flag only; old runs/tokens stay dead and
 * must be minted again by a new run. No route may write {@code disabled_at} directly.</p>
 */
@Service
public class AgentLifecycleService {

    /** Choice: cancel, not drain. The agent must stop producing immediately; historical output stays. */
    public static final String DISABLE_POLICY = "cancel";
    private static final String AUDIT_RESOURCE = "agent_principal";

    private final AgentPrincipalRepository principals;
    private final ChatRunRepository runs;
    private final SessionParticipantRepository participants;
    private final AgentRunTokenService runTokens;
    private final ChatRunCancellationService cancellations;
    private final WakeScheduleProjectionService wakeProjections;
    private final ScheduledTaskRepository scheduledTasks;
    private final TriggerDeliveryStore triggerDeliveries;
    private final SseEmitterManager sse;
    private final AuthzContext authz;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;

    public AgentLifecycleService(AgentPrincipalRepository principals, ChatRunRepository runs,
                                 SessionParticipantRepository participants,
                                 AgentRunTokenService runTokens,
                                 ChatRunCancellationService cancellations,
                                 WakeScheduleProjectionService wakeProjections,
                                 ScheduledTaskRepository scheduledTasks,
                                 TriggerDeliveryStore triggerDeliveries,
                                 SseEmitterManager sse, AuthzContext authz,
                                 RequesterAuthority requesterAuthority,
                                 AuditLogger audit, ObjectMapper objectMapper) {
        this.principals = principals;
        this.runs = runs;
        this.participants = participants;
        this.runTokens = runTokens;
        this.cancellations = cancellations;
        this.wakeProjections = wakeProjections;
        this.scheduledTasks = scheduledTasks;
        this.triggerDeliveries = triggerDeliveries;
        this.sse = sse;
        this.authz = authz;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    /**
     * Disable one Agent. The authority is checked before the row lock, then the row lock serializes
     * concurrent disable/enable calls; a second disable is a no-op and returns false.
     */
    @Transactional
    public boolean disable(UUID actorId, UUID principalId) {
        requireLifecycleAuthority(actorId, principalId);
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .orElseThrow(this::notFound);
        if (principal.getDisabledAt() != null) {
            return false;
        }
        Instant at = Instant.now();
        principal.setDisabledAt(at);
        principals.saveAndFlush(principal);

        int revokedTokens = 0;
        int cancelledRuns = 0;
        int disabledParticipants = 0;
        int cancelledProjections = 0;
        List<SessionParticipant> rows = participants
                .findByPrincipalKindAndPrincipalId(SessionParticipant.KIND_AGENT, principalId)
                .stream()
                .filter(row -> row.getSessionId() != null)
                .toList();
        java.util.Set<UUID> affectedSessions = rows.stream()
                .map(SessionParticipant::getSessionId)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        java.util.Set<UUID> wakeCancelled = new java.util.HashSet<>();
        for (UUID sessionId : affectedSessions) {
            for (SessionParticipant row : rows.stream()
                    .filter(row -> sessionId.equals(row.getSessionId()))
                    .toList()) {
                if (row.getDisabledAt() == null) {
                    row.setDisabledAt(at);
                    participants.save(row);
                    disabledParticipants++;
                }
                if (wakeCancelled.add(row.getId())) {
                    wakeProjections.cancelProjection(row);
                    cancelledProjections++;
                }
            }
        }
        // D-2002: only this Agent's live runs are cancelled. A session may host several Agents;
        // cancelling every run of the session would stop unrelated work.
        List<com.cc01cc.p.xihe.cp.entity.ChatRun> liveRuns = runs
                .findByAgentPrincipalIdAndStatusIn(principalId,
                        ChatRunCancellationService.NON_TERMINAL_STATUSES);
        for (var run : liveRuns) {
            affectedSessions.add(java.util.UUID.fromString(run.getSessionId()));
            var claim = cancellations.cancelSerialized(run.getId().toString(), run.getSessionId(),
                    null, run.getWorkspaceId(), "agent_disabled");
            if (claim.outcome() != ChatRunCancellationService.CancelOutcome.NOT_FOUND
                    && claim.outcome() != ChatRunCancellationService.CancelOutcome.NOT_CANCELLABLE) {
                cancelledRuns++;
            }
            revokedTokens += runTokens.revokeForRun(run.getId());
        }
        for (UUID sessionId : affectedSessions) {
            // SSE is a notification, not an authority. A broken stream must not roll back the
            // durable disable; the next reconnect reads disabled_at from the row.
            sse.send(sessionId.toString(), "agent_principal_disabled", java.util.Map.of(
                    "principalId", principalId.toString(),
                    "sessionId", sessionId.toString(),
                    "reason", "agent_disabled"));
        }
        int cancelledScheduledTasks = 0;
        for (ScheduledTask task : scheduledTasks.findByAgentPrincipalIdAndStatusIn(principalId,
                List.of(ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING,
                        ScheduledTask.STATUS_MISSED))) {
            cancelledScheduledTasks += scheduledTasks.markCancelled(task.getId(),
                    List.of(task.getStatus()), "agent_disabled");
        }
        // D-2002 queued wakeup: the time projection is cancelled above, and a delivery that is
        // already pending must not wake the Agent after the disable commits. The store owns the
        // closed UPDATE; lifecycle only supplies the owner/participant identity.
        int cancelledTriggerDeliveries = triggerDeliveries.cancelPendingForAgentOwner(
                principalId, "agent_disabled")
                + triggerDeliveries.cancelPendingWakeForAgent(principalId, "agent_disabled");

        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("disabledAt", at.toString());
        detail.put("policy", DISABLE_POLICY);
        detail.put("ownerUserId", principal.getAgentOwnerUserId().toString());
        detail.put("affectedSessions", affectedSessions.size());
        detail.put("cancelledRuns", cancelledRuns);
        detail.put("revokedTokens", revokedTokens);
        detail.put("disabledParticipants", disabledParticipants);
        detail.put("cancelledWakeProjections", cancelledProjections);
        detail.put("cancelledScheduledTasks", cancelledScheduledTasks);
        detail.put("cancelledTriggerDeliveries", cancelledTriggerDeliveries);
        audit.recordDurableChange(actorId.toString(), null, "agent_principal_disabled",
                AUDIT_RESOURCE, principalId.toString(), detail.toString());
        return true;
    }

    @Transactional
    public boolean enable(UUID actorId, UUID principalId) {
        requireLifecycleAuthority(actorId, principalId);
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .orElseThrow(this::notFound);
        if (principal.getDisabledAt() == null) {
            return false;
        }
        principal.setDisabledAt(null);
        principals.saveAndFlush(principal);
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("enabledAt", Instant.now().toString());
        detail.put("policy", "enable_only");
        detail.put("oldRunsOrTokensRevived", false);
        int restoredRows = 0;
        for (SessionParticipant row : participants.findByPrincipalKindAndPrincipalId(
                SessionParticipant.KIND_AGENT, principalId)) {
            if (row.getDisabledAt() != null) {
                row.setDisabledAt(null);
                participants.save(row);
                restoredRows++;
            }
        }
        detail.put("restoredParticipantRows", restoredRows);
        audit.recordDurableChange(actorId.toString(), null, "agent_principal_enabled",
                AUDIT_RESOURCE, principalId.toString(), detail.toString());
        return true;
    }

    private void requireLifecycleAuthority(UUID actorId, UUID principalId) {
        AgentPrincipal principal = principals.findById(principalId).orElseThrow(this::notFound);
        boolean superAdmin = authz.isInstanceSuper(actorId);
        // D-2002 / task-1855: the stored lifecycle atom is delegable; ownership remains a
        // field-derived fallback. A renamed role or an org-unit grant must not silently lose the
        // previous instance-admin path, so both the instance atom and the concrete ownership
        // resource are checked through RequesterAuthority.
        String actor = actorId == null ? null : actorId.toString();
        boolean lifecycleManager = requesterAuthority != null && actor != null
                && requesterAuthority.holdsActionAtom(actor,
                        ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE, null);
        boolean instanceManager = requesterAuthority != null && actor != null
                && requesterAuthority.holdsActionAtom(actor,
                        ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, null);
        boolean owner = principal != null && requesterAuthority != null
                && requesterAuthority.holdsActionAtom(actor,
                        ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
                        ResourceNamespaces.agentResource(principalId), null);
        if (!superAdmin && !lifecycleManager && !instanceManager && !owner) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "AGENT_LIFECYCLE_FORBIDDEN",
                    "AGENT_LIFECYCLE_MANAGE, MANAGE_AGENT_PRINCIPALS, AGENT_OWNER_STOP or "
                            + "SUPER_ADMIN is required to change Agent lifecycle");
        }
    }

    private CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND,
                "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found");
    }
}
