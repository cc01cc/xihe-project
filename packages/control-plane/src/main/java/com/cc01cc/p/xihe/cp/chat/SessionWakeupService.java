package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class SessionWakeupService {
    private static final Logger logger = LoggerFactory.getLogger(SessionWakeupService.class);
    private static final String SCHEDULED_TOOL_MODE = "none";
    private final SessionService sessionService;
    private final ChatRunRepository chatRunRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final FollowUpQueueService followUpQueueService;
    private final BranchPathService branchPathService;
    private final ChatSubmissionService chatSubmissionService;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final SessionParticipantService sessionParticipantService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.chat.service.SessionGrantService>
            sessionGrantService;
    public SessionWakeupService(SessionService sessionService,
                                ChatRunRepository chatRunRepository,
                                SessionFollowUpItemRepository followUpItemRepository,
                                FollowUpQueueService followUpQueueService,
                                BranchPathService branchPathService,
                                ChatSubmissionService chatSubmissionService,
                                ApplicationEventPublisher eventPublisher,
                                ObjectMapper objectMapper,
                                SessionParticipantService sessionParticipantService) {
        this.sessionService = sessionService;
        this.chatRunRepository = chatRunRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.followUpQueueService = followUpQueueService;
        this.branchPathService = branchPathService;
        this.chatSubmissionService = chatSubmissionService;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.sessionParticipantService = sessionParticipantService;
    }
    public record WakeupResult(boolean started, UUID runId) {
        public static WakeupResult started(UUID runId) {
            return new WakeupResult(true, runId);
        }
        public static WakeupResult deferred() {
            return new WakeupResult(false, null);
        }
    }
    public static class TargetGoneException extends RuntimeException {
        public TargetGoneException(String detail, Throwable cause) {
            super(detail, cause);
        }
    }
    public WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                               String prompt, String idempotencyKey) {
        return wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey, null);
    }
    public WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                               String prompt, String idempotencyKey, String derivedToolMode) {
        return wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey, derivedToolMode, null);
    }
    public WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                               String prompt, String idempotencyKey, String derivedToolMode,
                               TriggerRecords.Origin origin) {
        return wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey, derivedToolMode,
                origin, null);
    }
    private WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                                String prompt, String idempotencyKey, String derivedToolMode,
                                TriggerRecords.Origin origin, UUID responderPrincipalId) {
        Session session;
        try {
            session = sessionService.requireCurrent(sessionId, userId, workspaceId);
        } catch (CpApiException e) {
            if (HttpStatus.NOT_FOUND.equals(e.getStatus())) {
                throw new TargetGoneException("Scheduled session_wakeup target session is gone: " + sessionId, e);
            }
            throw e;
        }
        boolean queueOutstanding = followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0;
        if (!queueOutstanding) {
            WakeupResult started = startScheduledRun(session, sessionId, userId, workspaceId, prompt,
                    idempotencyKey, derivedToolMode, origin, responderPrincipalId);
            if (started != null) {
                return started;
            }
            logger.info("[LIFECYCLE] service=cp event=session_wakeup_deferred sessionId={} "
                    + "reason=run_cap_reached", sessionId);
        }
        String branchId = branchPathService.ensureRootBranchId(sessionId);
        TenantContext.setUserId(userId);
        TenantContext.setWorkspaceId(workspaceId);
        try {
            followUpQueueService.enqueue(sessionId, userId, workspaceId, idempotencyKey,
                    new FollowUpCreateRequest(prompt, List.of(), branchId,
                            null, null, null));
        } catch (CpApiException e) {
            logger.warn("[LIFECYCLE] service=cp event=session_wakeup_follow_up_enqueue_failed "
                    + "sessionId={} code={}", sessionId, e.getCode());
            throw e;
        } finally {
            TenantContext.clear();
        }
        logger.info("[LIFECYCLE] service=cp event=session_wakeup_deferred sessionId={} reason=queue_or_cap",
                sessionId);
        return WakeupResult.deferred();
    }
    @org.springframework.transaction.annotation.Transactional
    public WakeupResult wakeupAs(String sessionId, String userId, String workspaceId, String prompt,
                                 String idempotencyKey, java.util.UUID asResponderPrincipalId,
                                 String triggerSource, java.util.UUID parentRunId) {
        return wakeupAs(sessionId, userId, workspaceId, prompt, idempotencyKey, asResponderPrincipalId,
                triggerSource, parentRunId, null);
    }
    public WakeupResult wakeupAs(String sessionId, String userId, String workspaceId, String prompt,
                                 String idempotencyKey, java.util.UUID asResponderPrincipalId,
                                 String triggerSource, java.util.UUID parentRunId,
                                 String derivedToolMode) {
        return wakeupAs(sessionId, userId, workspaceId, prompt, idempotencyKey,
                asResponderPrincipalId, triggerSource, parentRunId, derivedToolMode, null);
    }
    public WakeupResult wakeupAs(String sessionId, String userId, String workspaceId, String prompt,
                                 String idempotencyKey, java.util.UUID asResponderPrincipalId,
                                 String triggerSource, java.util.UUID parentRunId,
                                 String derivedToolMode, TriggerRecords.Origin origin) {
        WakeupResult result = wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey,
                derivedToolMode, origin, asResponderPrincipalId);
        if (result.started() && asResponderPrincipalId != null) {
            chatRunRepository.findById(result.runId()).ifPresent(run -> {
                if (triggerSource != null && !triggerSource.isBlank()) {
                    run.setTriggerSource(triggerSource);
                }
                if (parentRunId != null
                        && ("chain".equals(triggerSource) || "judge".equals(triggerSource))) {
                    run.setParentRunId(parentRunId.toString());
                }
                chatRunRepository.save(run);
            });
        }
        return result;
    }
    private WakeupResult startScheduledRun(Session session, String sessionId, String userId,
                                           String workspaceId, String prompt, String idempotencyKey,
                                           String derivedToolMode, TriggerRecords.Origin origin,
                                           UUID responderPrincipalId) {
        String branchId = branchPathService.ensureRootBranchId(sessionId);
        String provider = session.getProviderConnectionId() == null ? null : session.getModelProvider();
        String model = session.getProviderConnectionId() == null ? null : session.getModelName();
        String connectionId = session.getProviderConnectionId();
        Long connectionRevision = session.getConnectionRevision();
        UUID scheduledPrincipal = responderPrincipalId;
        if (responderPrincipalId != null) {
            ChatModelResolutionService.Resolution resolution =
                    chatSubmissionService.resolveTargetModelOrNull(session,
                            responderPrincipalId.toString());
            if (resolution == null) {
                throw new CpApiException(HttpStatus.CONFLICT, "LLM_NOT_CONFIGURED",
                        "No model resolved for TO target " + responderPrincipalId
                                + ": set that Agent's default model or an effective model-config profile");
            }
            provider = resolution.provider();
            model = resolution.model();
            connectionId = resolution.providerConnectionId();
            connectionRevision = resolution.connectionRevision();
        } else {
            scheduledPrincipal = sessionParticipantService.responderPrincipalIdFor(
                    UUID.fromString(sessionId), null);
        }
        String principalId = scheduledPrincipal == null ? null : scheduledPrincipal.toString();
        String responderParticipantId = scheduledPrincipal == null ? null
                : sessionParticipantService.participantIdForPrincipal(
                        UUID.fromString(sessionId), scheduledPrincipal)
                .map(UUID::toString)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_NOT_FOUND",
                        "The scheduled Run target is not a participant of its Session"));
        var grants = sessionGrantService == null ? null : sessionGrantService.getIfAvailable();
        String toolMode = grants == null
                ? (derivedToolMode == null ? SCHEDULED_TOOL_MODE : derivedToolMode)
                : grants.effectiveToolMode(
                        sessionId, userId, session.getWorkspaceId(), scheduledPrincipal).mode();
        String runId = UUID.randomUUID().toString();
        String requestHash = ChatRequestHash.calculate(objectMapper, prompt, provider, model,
                toolMode, List.of(), Map.of(), principalId, branchId);
        java.util.Optional<ChatSubmissionService.Submission> created = origin == null
                ? chatSubmissionService.tryCreateScheduled(
                        runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                        requestHash, provider, model, toolMode,
                        connectionId, connectionRevision, null,
                        UUID.randomUUID().toString(), prompt, "[]", List.of(),
                        responderParticipantId,
                        Message.VISIBILITY_INTERNAL)
                : chatSubmissionService.tryCreateScheduled(
                        runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                        requestHash, provider, model, toolMode,
                        connectionId, connectionRevision, null,
                        UUID.randomUUID().toString(), prompt, "[]", List.of(),
                        responderParticipantId,
                        Message.VISIBILITY_INTERNAL, origin.toJson());
        if (created.isEmpty()) {
            return null;
        }
        try {
            eventPublisher.publishEvent(new ScheduledRunDispatchRequestedEvent(sessionId,
                    created.get().run().getId().toString()));
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=session_wakeup_dispatch_failed sessionId={} "
                    + "runId={} failureType={}", sessionId, created.get().run().getId(),
                    e.getClass().getSimpleName(), e);
        }
        logger.info("[LIFECYCLE] service=cp event=session_wakeup_started sessionId={} runId={}",
                sessionId, created.get().run().getId());
        return WakeupResult.started(created.get().run().getId());
    }
}
