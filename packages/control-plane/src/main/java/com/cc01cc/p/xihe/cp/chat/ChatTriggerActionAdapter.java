package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import com.cc01cc.p.xihe.cp.chat.service.WakeDispatchService;
import com.cc01cc.p.xihe.cp.trigger.TriggerActionPortResult;
import com.cc01cc.p.xihe.cp.trigger.TriggerAgentActionPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Chat-owned implementation of the trigger admission ports. */
@Component
public class ChatTriggerActionAdapter implements TriggerAgentActionPort {

    private final SessionWakeupService sessionWakeup;
    private final WakeDispatchService wakeDispatch;
    private final SessionParticipantRepository participants;
    private final SessionReadService sessionReads;
    private final SessionReadAccess sessionAccess;
    private final GrantAuthorizationService grants;
    private final ChatRunRepository chatRuns;

    public ChatTriggerActionAdapter(SessionWakeupService sessionWakeup,
                                    WakeDispatchService wakeDispatch,
                                    SessionParticipantRepository participants,
                                    SessionReadService sessionReads,
                                    SessionReadAccess sessionAccess,
                                    GrantAuthorizationService grants,
                                    ChatRunRepository chatRuns) {
        this.sessionWakeup = sessionWakeup;
        this.wakeDispatch = wakeDispatch;
        this.participants = participants;
        this.sessionReads = sessionReads;
        this.sessionAccess = sessionAccess;
        this.grants = grants;
        this.chatRuns = chatRuns;
    }

    @Override
    public Optional<SessionView> findSession(UUID sessionId) {
        return sessionReads.findById(sessionId)
                .map(session -> new SessionView(session.id(), session.userId(),
                        session.workspaceId()));
    }

    @Override
    public TriggerActionPortResult startRun(StartRunRequest request) {
        SessionView session = request.session();
        TriggerActionPortResult permission = ownerCanRun(request);
        if (permission != null) {
            return permission;
        }
        try {
            ChatRun replay = chatRuns.findByUserIdAndSessionIdAndIdempotencyKey(
                    session.userId(), session.id().toString(), request.idempotencyKey()).orElse(null);
            if (replay != null) {
                return TriggerActionPortResult.succeeded("chat_run:" + replay.getId());
            }
            SessionWakeupService.WakeupResult result = sessionWakeup.wakeup(
                    session.id().toString(), session.userId(), session.workspaceId(),
                    request.prompt(), request.idempotencyKey(), null,
                    TriggerRecords.Origin.fromEvent(request.event()));
            if (result.started()) {
                return TriggerActionPortResult.succeeded("chat_run:" + result.runId());
            }
            return TriggerActionPortResult.retryable(
                    "session_capacity_deferred", "agent run admission deferred the wake");
        } catch (SessionWakeupService.TargetGoneException gone) {
            return TriggerActionPortResult.targetGone(gone.getMessage());
        } catch (CpApiException refused) {
            return mapRefused(refused);
        }
    }

    @Override
    public TriggerActionPortResult wake(WakeRequest request) {
        UUID participantId = request.participantId();
        SessionParticipant participant = participants.findById(participantId).orElse(null);
        if (participant == null || participant.getDisabledAt() != null) {
            return TriggerActionPortResult.deadLetter(
                    "target_gone", "wake target participant is gone or disabled");
        }
        if (!SessionParticipant.KIND_AGENT.equals(participant.getPrincipalKind())) {
            return TriggerActionPortResult.deadLetter(
                    "target_not_agent", "wake_agent requires an AGENT participant");
        }
        if (participant.getSessionId() == null) {
            return TriggerActionPortResult.targetGone("wake target has no session");
        }
        String sessionId = participant.getSessionId().toString();
        String eventSession = request.event().payload().path("sessionId").asText(null);
        if (eventSession != null && !eventSession.isBlank() && !eventSession.equals(sessionId)) {
            return TriggerActionPortResult.targetGone(
                    "wake target belongs to a different session");
        }
        SessionReadService.SessionPathView session = sessionReads
                .findById(participant.getSessionId()).orElse(null);
        if (session == null) {
            return TriggerActionPortResult.targetGone("wake target session is gone");
        }
        if (session.workspaceId() != null
                && !session.workspaceId().equals(request.event().workspaceId().toString())) {
            return TriggerActionPortResult.targetGone(
                    "wake target is outside the event workspace");
        }
        TriggerActionPortResult permission = ownerCanWake(request, session);
        if (permission != null) {
            return permission;
        }
        try {
            ChatRun replay = chatRuns.findByUserIdAndSessionIdAndIdempotencyKey(
                    session.userId(), session.id().toString(), request.idempotencyKey())
                    .orElse(null);
            if (replay != null) {
                return TriggerActionPortResult.succeeded("chat_run:" + replay.getId());
            }
            WakeDispatchService.WakeFireResult result = wakeDispatch.fire(
                    participantId, runTriggerSource(request.event().type()), "automation",
                    request.idempotencyKey(), participant.getSessionId(), null, null,
                    TriggerRecords.Origin.fromEvent(request.event()));
            if (result.dispatched()) {
                String resultRef = result.runId() == null
                        ? "wake:" + request.idempotencyKey() : "chat_run:" + result.runId();
                return TriggerActionPortResult.succeeded(resultRef);
            }
            if ("deferred".equals(result.outcome())) {
                return TriggerActionPortResult.retryable(
                        "session_capacity_deferred", "wake was deferred by session admission");
            }
            if ("refused".equals(result.outcome()) || "notify".equals(result.outcome())) {
                return TriggerActionPortResult.deadLetter("wake_refused",
                        result.detail() == null ? result.outcome() : result.detail());
            }
            return TriggerActionPortResult.succeeded(
                    "wake:" + request.idempotencyKey() + ":" + result.outcome());
        } catch (CpApiException refused) {
            return mapRefused(refused);
        }
    }

    private TriggerActionPortResult ownerCanRun(StartRunRequest request) {
        return checkOwner(request.ownerPrincipalKind(), request.ownerPrincipalId(),
                request.event().workspaceId(), toPath(request.session()),
                "trigger.start_agent_run");
    }

    private TriggerActionPortResult ownerCanWake(WakeRequest request,
                                                 SessionReadService.SessionPathView session) {
        return checkOwner(request.ownerPrincipalKind(), request.ownerPrincipalId(),
                request.event().workspaceId(), session, "trigger.wake_agent");
    }

    private TriggerActionPortResult checkOwner(String ownerKind, UUID ownerId,
                                               UUID workspaceId,
                                               SessionReadService.SessionPathView session,
                                               String tool) {
        try {
            if ("user".equals(ownerKind)) {
                sessionAccess.requireReadable(ownerId.toString(), workspaceId.toString(),
                        session.id().toString());
                boolean allowed = grants.allowsUserOnly(new PolicyRequest(tool,
                        List.of(ToolFaceRegistry.ACTION_SPAWN_AGENT), List.of("*"),
                        ToolShape.OPAQUE, ownerId.toString(), workspaceId.toString(),
                        session.id().toString(), null, null));
                return allowed ? null : forbidden();
            }
            boolean allowed = grants.allows(new PolicyRequest(tool,
                    List.of(ToolFaceRegistry.ACTION_SPAWN_AGENT), List.of("*"),
                    ToolShape.OPAQUE, session.userId(), workspaceId.toString(),
                    session.id().toString(), ownerId.toString(), null));
            return allowed ? null : forbidden();
        } catch (CpApiException refused) {
            return mapRefused(refused);
        }
    }

    private static SessionReadService.SessionPathView toPath(SessionView session) {
        return new SessionReadService.SessionPathView(session.id(), session.userId(),
                session.workspaceId(), null, null, null, null, null);
    }

    private static TriggerActionPortResult forbidden() {
        return TriggerActionPortResult.deadLetter(
                "forbidden", "subscription owner no longer holds the required action");
    }

    private static TriggerActionPortResult mapRefused(CpApiException refused) {
        int status = refused.getStatus().value();
        if (status == 404) {
            return TriggerActionPortResult.targetGone(refused.getMessage());
        }
        if (status == 409 || status == 429 || status >= 500) {
            return TriggerActionPortResult.retryable(refused.getCode(), refused.getMessage());
        }
        return TriggerActionPortResult.deadLetter(refused.getCode(), refused.getMessage());
    }

    private static String runTriggerSource(TriggerTypes.EventType eventType) {
        return switch (eventType) {
            case SCHEDULE_DUE -> "schedule";
            case CHAT_RUN_TERMINAL -> "chain";
            default -> "user";
        };
    }
}
