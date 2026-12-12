package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderProjectionService;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentLifecycleService {
    public static final String DISABLE_POLICY = "cancel";
    private static final String AUDIT_RESOURCE = "agent_principal";
    private final AgentPrincipalRepository principals;
    private final ChatRunRepository runs;
    private final SessionParticipantRepository participants;
    private final WorkspaceAgentRepository workspaceAgents;
    private final AgentRunTokenService runTokens;
    private final ChatRunCancellationService cancellations;
    private final WakeScheduleProjectionService wakeProjections;
    private final ScheduledTaskRepository scheduledTasks;
    private final TriggerDeliveryStore triggerDeliveries;
    private final CalendarReminderProjectionService calendarReminders;
    private final CalendarReminderOccurrenceLookup.AgentCreatedEvents calendarEvents;
    private final SseEmitterManager sse;
    private final AuthzContext authz;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate deferredCancellationTransaction;
    @org.springframework.beans.factory.annotation.Autowired
    public AgentLifecycleService(AgentPrincipalRepository principals, ChatRunRepository runs,
                                 SessionParticipantRepository participants,
                                 WorkspaceAgentRepository workspaceAgents,
                                 AgentRunTokenService runTokens,
                                 ChatRunCancellationService cancellations,
                                 WakeScheduleProjectionService wakeProjections,
                                 ScheduledTaskRepository scheduledTasks,
                                 TriggerDeliveryStore triggerDeliveries,
                                 CalendarReminderProjectionService calendarReminders,
                                 CalendarReminderOccurrenceLookup.AgentCreatedEvents calendarEvents,
                                 SseEmitterManager sse, AuthzContext authz,
                                 RequesterAuthority requesterAuthority,
                                 AuditLogger audit, ObjectMapper objectMapper,
                                 PlatformTransactionManager transactionManager) {
        this.principals = principals;
        this.runs = runs;
        this.participants = participants;
        this.workspaceAgents = workspaceAgents;
        this.runTokens = runTokens;
        this.cancellations = cancellations;
        this.wakeProjections = wakeProjections;
        this.scheduledTasks = scheduledTasks;
        this.triggerDeliveries = triggerDeliveries;
        this.calendarReminders = calendarReminders;
        this.calendarEvents = calendarEvents;
        this.sse = sse;
        this.authz = authz;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
        this.objectMapper = objectMapper;
        if (transactionManager == null) {
            this.deferredCancellationTransaction = null;
        } else {
            this.deferredCancellationTransaction = new TransactionTemplate(transactionManager);
            this.deferredCancellationTransaction.setPropagationBehavior(
                    TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        }
    }
    @Transactional
    public boolean disable(UUID actorId, UUID principalId) {
        requireLifecycleAuthority(actorId, principalId);
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .orElseThrow(this::notFound);
        return disableLocked(principal, actorId);
    }
    @Transactional
    public boolean disableForAccountCascade(UUID accountUserId, UUID principalId,
                                            UUID replacementOwnerUserId) {
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .orElseThrow(this::notFound);
        if (replacementOwnerUserId != null
                && !replacementOwnerUserId.equals(principal.getAgentOwnerUserId())) {
            principal.setAgentOwnerUserId(replacementOwnerUserId);
            principals.saveAndFlush(principal);
        }
        return disableLocked(principal, accountUserId);
    }
    private boolean disableLocked(AgentPrincipal principal, UUID auditActorId) {
        if (principal.getDisabledAt() != null) {
            return false;
        }
        UUID principalId = principal.getId();
        Instant at = Instant.now();
        principal.setDisabledAt(at);
        principals.saveAndFlush(principal);
        int revokedTokens = 0;
        int cancelledRuns = 0;
        List<SessionParticipant> rows = participants
                .findByPrincipalKindAndPrincipalId(SessionParticipant.KIND_AGENT, principalId)
                .stream()
                .filter(row -> row.getSessionId() != null)
                .toList();
        java.util.Set<UUID> affectedSessions = rows.stream()
                .map(SessionParticipant::getSessionId)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        int disabledParticipants = disableParticipantRows(rows, at);
        int cancelledProjections = 0;
        java.util.Set<UUID> wakeCancelled = new java.util.HashSet<>();
        for (SessionParticipant row : rows) {
            if (wakeCancelled.add(row.getId())) {
                wakeProjections.cancelProjection(row);
                cancelledProjections++;
            }
        }
        List<com.cc01cc.p.xihe.cp.chat.entity.ChatRun> liveRuns = runs
                .findByAgentPrincipalIdAndStatusIn(principalId,
                        ChatRunCancellationService.NON_TERMINAL_STATUSES);
        List<String> failedCancellations = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<Runnable> deferredCancellations = new ArrayList<>();
        Set<String> deferredRunIds = new LinkedHashSet<>();
        for (var run : liveRuns) {
            affectedSessions.add(java.util.UUID.fromString(run.getSessionId()));
            revokedTokens += runTokens.revokeForRun(run.getId());
            String runId = run.getId().toString();
            String sessionId = run.getSessionId();
            String workspaceId = run.getWorkspaceId();
            deferredRunIds.add(runId);
            deferredCancellations.add(() -> {
                try {
                    cancellations.cancelSerialized(runId, sessionId, null, workspaceId,
                            "agent_disabled");
                } catch (RuntimeException cancellationFailed) {
                    org.slf4j.LoggerFactory.getLogger(AgentLifecycleService.class).warn(
                            "[LIFECYCLE] service=cp event=run_cancel_deferred_failed runId={}"
                                    + " reason=agent_disabled error={}", runId,
                            cancellationFailed.getMessage());
                    failedCancellations.add(runId);
                }
            });
            cancelledRuns++;
        }
        java.util.Set<UUID> notifiedSessions =
                java.util.Set.copyOf(affectedSessions);
        int cancelledScheduledTasks = cancelScheduledTasks(principalId);
        int cancelledTriggerDeliveries = cancelTriggerDeliveries(principalId);
        int cancelledCalendarReminders = cancelCalendarReminders(principalId, failedCancellations);
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("disabledAt", at.toString());
        detail.put("policy", DISABLE_POLICY);
        detail.put("ownerUserId", principal.getAgentOwnerUserId().toString());
        detail.put("affectedSessions", affectedSessions.size());
        detail.put("deferredRunCancellations", cancelledRuns);
        detail.put("revokedTokens", revokedTokens);
        detail.put("disabledParticipants", disabledParticipants);
        detail.put("cancelledWakeProjections", cancelledProjections);
        detail.put("cancelledScheduledTasks", cancelledScheduledTasks);
        detail.put("cancelledTriggerDeliveries", cancelledTriggerDeliveries);
        detail.put("cancelledCalendarReminders", cancelledCalendarReminders);
        audit.recordDurableChange(auditActorId == null ? null : auditActorId.toString(), null,
                "agent_principal_disabled",
                AUDIT_RESOURCE, principalId.toString(), detail.toString());
        deferredCancellations.add(() -> {
            for (String runId : deferredRunIds) {
                boolean terminal;
                try {
                    terminal = runs.findById(UUID.fromString(runId))
                            .map(run -> run.getTerminalAt() != null)
                            .orElse(false);
                } catch (RuntimeException readFailed) {
                    terminal = false;
                    org.slf4j.LoggerFactory.getLogger(AgentLifecycleService.class).warn(
                            "[LIFECYCLE] service=cp event=run_cancel_verify_failed runId={}"
                                    + " reason=agent_disabled error={}", runId,
                            readFailed.getMessage());
                }
                if (!terminal && !failedCancellations.contains(runId)) {
                    failedCancellations.add(runId);
                    org.slf4j.LoggerFactory.getLogger(AgentLifecycleService.class).warn(
                            "[LIFECYCLE] service=cp event=run_cancel_not_terminal runId={}"
                                    + " reason=agent_disabled", runId);
                }
            }
            if (!failedCancellations.isEmpty()) {
                ObjectNode failureDetail = objectMapper.createObjectNode();
                failureDetail.put("disabledAt", at.toString());
                failureDetail.put("reason", "agent_disabled");
                failureDetail.put("cancellationFailures", failedCancellations.size());
                failureDetail.set("runIds", objectMapper.valueToTree(List.copyOf(failedCancellations)));
                audit.recordDurableChange(auditActorId == null ? null : auditActorId.toString(),
                        null, "agent_principal_cancel_failed", AUDIT_RESOURCE,
                        principalId.toString(), failureDetail.toString());
            }
            for (UUID sessionId : notifiedSessions) {
                java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("principalId", principalId.toString());
                payload.put("sessionId", sessionId.toString());
                payload.put("reason", "agent_disabled");
                payload.put("cancellationFailures", List.copyOf(failedCancellations));
                sse.send(sessionId.toString(), EventKeys.AGENT_PRINCIPAL_DISABLED.key(), payload);
            }
        });
        runAfterCommit(deferredCancellations);
        return true;
    }
    private int cancelCalendarReminders(UUID principalId, java.util.List<String> failures) {
        int cancelled = 0;
        for (UUID eventId : calendarEvents.liveEventIdsCreatedByAgent(principalId)) {
            try {
                calendarReminders.cancelUnpublished(eventId, "agent_disabled");
                cancelled++;
            } catch (RuntimeException reminderFailed) {
                failures.add(eventId.toString());
                org.slf4j.LoggerFactory.getLogger(AgentLifecycleService.class).warn(
                        "[LIFECYCLE] service=cp event=calendar_reminder_cancel_failed eventId={}"
                                + " reason=agent_disabled error={}", eventId,
                        reminderFailed.getMessage());
            }
        }
        return cancelled;
    }
    private int cancelScheduledTasks(UUID principalId) {
        int cancelled = 0;
        for (ScheduledTask task : scheduledTasks.findByAgentPrincipalIdAndStatusIn(principalId,
                List.of(ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING,
                        ScheduledTask.STATUS_MISSED))) {
            cancelled += scheduledTasks.markCancelled(task.getId(),
                    List.of(task.getStatus()), "agent_disabled");
        }
        return cancelled;
    }
    private int disableParticipantRows(List<SessionParticipant> rows, Instant at) {
        int disabled = 0;
        for (SessionParticipant row : rows) {
            if (row.getDisabledAt() == null) {
                row.setDisabledAt(at);
                participants.save(row);
                disabled++;
            }
        }
        return disabled;
    }
    private int cancelTriggerDeliveries(UUID principalId) {
        return triggerDeliveries.cancelPendingForAgentOwner(principalId, "agent_disabled")
                + triggerDeliveries.cancelPendingWakeForAgent(principalId, "agent_disabled");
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
        boolean lifecycleManager = requesterAuthority != null && actorId != null
                && requesterAuthority.holdsActionAtom(actorId,
                        ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE, null);
        boolean instanceManager = requesterAuthority != null && actorId != null
                && requesterAuthority.holdsActionAtom(actorId,
                        ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, null);
        boolean workspaceManager = requesterAuthority != null && actorId != null
                && workspaceAgents != null
                && workspaceAgents.findByIdPrincipalId(principalId).stream()
                        .anyMatch(binding -> requesterAuthority.holdsActionAtom(actorId,
                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                                binding.getId().getWorkspaceId()));
        boolean owner = principal != null && requesterAuthority != null
                && actorId != null
                && requesterAuthority.holdsActionAtom(actorId,
                        ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
                        ResourceNamespaces.agentResource(principalId), null);
        if (!superAdmin && !lifecycleManager && !instanceManager && !workspaceManager && !owner) {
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
    private void runAfterCommit(List<Runnable> callbacks) {
        if (callbacks.isEmpty()) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            callbacks.forEach(Runnable::run);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            return;
                        }
                        for (Runnable callback : callbacks) {
                            try {
                                if (deferredCancellationTransaction == null) {
                                    callback.run();
                                    continue;
                                }
                                deferredCancellationTransaction.executeWithoutResult(
                                        transactionStatus -> callback.run());
                            } catch (RuntimeException cancellationFailed) {
                                org.slf4j.LoggerFactory.getLogger(AgentLifecycleService.class).warn(
                                        "[LIFECYCLE] service=cp event=run_cancel_transaction_failed"
                                                + " reason=agent_disabled error={}",
                                        cancellationFailed.getMessage());
                            }
                        }
                    }
                });
    }
}
