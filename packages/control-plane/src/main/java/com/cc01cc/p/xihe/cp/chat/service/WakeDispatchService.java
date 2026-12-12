package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.DelegationChainWalker;
import com.cc01cc.p.xihe.cp.chat.SessionWakeupService;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.UUID;

@Service
public class WakeDispatchService {
    private static final Logger logger = LoggerFactory.getLogger(WakeDispatchService.class);
    static final int WAKE_EXCERPT_LIMIT = 600;
    static final String EVENT_WAKE_DISPATCH = "wake_dispatch";
    private final SessionParticipantRepository participantRepository;
    private final SessionRepository sessionRepository;
    private final SessionParticipantService participantService;
    private final SessionWakeupService sessionWakeupService;
    private final JudgeInputAssembler judgeInputAssembler;
    private final JudgeDecisionService judgeDecisionService;
    private final EventStoreService eventStoreService;
    private final ObjectMapper objectMapper;
    private final ChatRunRepository chatRunRepository;
    private final DbLockTimeout dbLockTimeout;
    private final DerivedRunToolSurfaceResolver derivedRunToolSurface;
    private final DelegationChainWalker chainWalker;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cc01cc.p.xihe.cp.event.UserChannelPort userChannel;
    public WakeDispatchService(SessionParticipantRepository participantRepository,
                               SessionRepository sessionRepository,
                               SessionParticipantService participantService,
                               SessionWakeupService sessionWakeupService,
                               JudgeInputAssembler judgeInputAssembler,
                               JudgeDecisionService judgeDecisionService,
                               EventStoreService eventStoreService,
                               ObjectMapper objectMapper,
                               ChatRunRepository chatRunRepository,
                               DbLockTimeout dbLockTimeout,
                               DerivedRunToolSurfaceResolver derivedRunToolSurface) {
        this.participantRepository = participantRepository;
        this.sessionRepository = sessionRepository;
        this.participantService = participantService;
        this.sessionWakeupService = sessionWakeupService;
        this.judgeInputAssembler = judgeInputAssembler;
        this.judgeDecisionService = judgeDecisionService;
        this.eventStoreService = eventStoreService;
        this.objectMapper = objectMapper;
        this.chatRunRepository = chatRunRepository;
        this.dbLockTimeout = dbLockTimeout;
        this.derivedRunToolSurface = derivedRunToolSurface;
        this.chainWalker = new DelegationChainWalker(sessionRepository, chatRunRepository,
                participantRepository);
    }
    @Transactional
    public WakeFireResult fire(UUID participantId, String triggerSource, String wakeRoundId,
                               UUID sessionId, String parentRunId) {
        return fire(participantId, triggerSource, wakeRoundId, sessionId, parentRunId, null);
    }
    @Transactional
    public WakeFireResult fire(UUID participantId, String triggerSource, String wakeRoundId,
                               UUID sessionId, String parentRunId, String triggeringContent) {
        return fire(participantId, triggerSource, triggerSource, wakeRoundId, sessionId, parentRunId,
                triggeringContent);
    }
    @Transactional
    public WakeFireResult fire(UUID participantId, String triggerSource, String auditTriggerSource,
                               String wakeRoundId, UUID sessionId, String parentRunId,
                               String triggeringContent) {
        return fire(participantId, triggerSource, auditTriggerSource, wakeRoundId, sessionId,
                parentRunId, triggeringContent, null);
    }
    public WakeFireResult fire(UUID participantId, String triggerSource, String auditTriggerSource,
                               String wakeRoundId, UUID sessionId, String parentRunId,
                               String triggeringContent, TriggerRecords.Origin origin) {
        String auditLabel = auditTriggerSource == null || auditTriggerSource.isBlank()
                ? triggerSource : auditTriggerSource;
        SessionParticipant participant = participantRepository.findById(participantId).orElse(null);
        if (participant == null || participant.getDisabledAt() != null) {
            String detail = participant == null ? "participant_gone" : "participant_disabled";
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "participant is gone or disabled", null, parentRunId);
            return new WakeFireResult(false, null, "refused", detail);
        }
        Session session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "session is gone", null, parentRunId);
            return new WakeFireResult(false, null, "refused", "session_gone");
        }
        if (!sessionId.equals(participant.getSessionId())) {
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "cross_session: participant does not belong to this session", null, parentRunId);
            return new WakeFireResult(false, null, "refused", "cross_session");
        }
        if (SessionParticipant.KIND_HUMAN.equals(participant.getPrincipalKind())) {
            return new WakeFireResult(false, null, "notify",
                    notifyHuman(sessionId, participant, auditLabel, wakeRoundId, parentRunId));
        }
        SessionParticipantService.SpeakDecision speak = participantService.judgeSpeakAs(
                session.getUserId(), session.getWorkspaceId(), sessionId.toString(),
                participantId.toString());
        if (!speak.allowed()) {
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "authorization: " + speak.code(), null, parentRunId);
            return new WakeFireResult(false, null, "refused", "authorization:" + speak.code());
        }
        String policy = participant.getRespondPolicy() == null
                ? SessionParticipant.RESPOND_WHEN_MENTIONED : participant.getRespondPolicy();
        if (SessionParticipant.RESPOND_MUTED.equals(policy)) {
            audit(sessionId, participantId, auditLabel, wakeRoundId, "skipped_muted",
                    "respond_policy_muted", null, parentRunId);
            return new WakeFireResult(false, null, "skipped_muted", "respond_policy_muted");
        }
        UUID chainParentRunId = null;
        if (parentRunId != null) {
            try {
                chainParentRunId = UUID.fromString(parentRunId);
            } catch (IllegalArgumentException notUuid) {
                return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                        "parent_invalid", parentRunId,
                        "failureType=" + notUuid.getClass().getSimpleName());
            }
            WakeFireResult chainRefused = refuseBrokenChain(
                    sessionId, participantId, participant.getPrincipalId(),
                    triggerSource, wakeRoundId, chainParentRunId, parentRunId);
            if (chainRefused != null) {
                return chainRefused;
            }
        }
        if (SessionParticipant.RESPOND_JUDGE.equals(policy)) {
            JudgeSpeak judged = judgeSaysSpeak(session, participant, auditLabel, wakeRoundId);
            if (!judged.speak()) {
                audit(sessionId, participantId, auditLabel, wakeRoundId, "judged_no",
                        judged.detail(), null, parentRunId);
                return new WakeFireResult(false, null, "judged_no", judged.detail());
            }
        }
        String derivedToolMode = null;
        if (chainParentRunId != null) {
            DerivedRunToolSurfaceResolver.Resolution surface =
                    derivedRunToolSurface.resolve(participant.getPrincipalId());
            if (!surface.granted()) {
                audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                        "derived run has no tool surface grant (reason=" + surface.reason() + ")",
                        null, parentRunId);
                return new WakeFireResult(false, null, "refused",
                        "derived_tool_surface_" + surface.reason());
            }
            derivedToolMode = surface.toolMode();
        }
        String prompt = buildWakePrompt(auditLabel, wakeRoundId, sessionId, triggeringContent,
                participantService.displayNameOf(participant));
        SessionWakeupService.WakeupResult result = sessionWakeupService.wakeupAs(
                sessionId.toString(), session.getUserId(), session.getWorkspaceId(), prompt,
                wakeRoundId, participant.getPrincipalId(), triggerSource, chainParentRunId,
                derivedToolMode, origin);
        audit(sessionId, participantId, auditLabel, wakeRoundId,
                result.started() ? "submitted" : "deferred", null, result.runId(), parentRunId);
        return new WakeFireResult(result.started(), result.runId(),
                result.started() ? "submitted" : "deferred");
    }
    String buildWakePrompt(String triggerSource, String wakeRoundId, UUID sessionId,
                           String triggeringContent, String responderDisplayName) {
        StringBuilder prompt = new StringBuilder("[")
                .append(triggerSource).append(" wake ").append(wakeRoundId).append("] session=").append(sessionId)
                .append(nl())
                .append("You are ").append(responderName(responderDisplayName)).append('.');
        String excerpt = wakeExcerpt(triggeringContent);
        if (excerpt.isEmpty()) {
            prompt.append(' ').append("Respond to the conversation in your own voice.");
            return prompt.toString();
        }
        prompt.append(" The message below was addressed to you by another participant: answer as the")
                .append(" addressee, in your own voice, not in the sender's.");
        prompt.append(nl()).append(nl())
                .append("Triggering message").append(truncationNote(triggeringContent)).append(':')
                .append(nl()).append(nl()).append(excerpt).append(nl()).append(nl())
                .append("Answer that message as your own turn. Do not describe the wake signal.");
        return prompt.toString();
    }
    private static String responderName(String displayName) {
        return displayName == null || displayName.isBlank()
                ? "a participant of this conversation" : displayName.strip();
    }
    String wakeExcerpt(String triggeringContent) {
        if (triggeringContent == null || triggeringContent.isBlank()) {
            return "";
        }
        String sanitised = LogRedactor.redact(triggeringContent).strip();
        if (sanitised.length() <= WAKE_EXCERPT_LIMIT) {
            return sanitised;
        }
        int cut = sanitised.offsetByCodePoints(0, WAKE_EXCERPT_LIMIT);
        return sanitised.substring(0, cut);
    }
    private String truncationNote(String triggeringContent) {
        if (triggeringContent == null || triggeringContent.isBlank()) {
            return "";
        }
        return wakeExcerpt(triggeringContent).length() < LogRedactor.redact(triggeringContent).strip().length()
                ? " (truncated)" : "";
    }
    private static String nl() {
        return "\n";
    }
    private record JudgeSpeak(boolean speak, String detail) {
        static JudgeSpeak spoke() {
            return new JudgeSpeak(true, null);
        }
        static JudgeSpeak declined() {
            return new JudgeSpeak(false, "judge_declined");
        }
        static JudgeSpeak unavailable(String token) {
            return new JudgeSpeak(false, token);
        }
    }
    private JudgeSpeak judgeSaysSpeak(Session session, SessionParticipant participant,
                                   String triggerSource, String wakeRoundId) {
        try {
            JudgeDecisionService.JudgeInput input =
                    judgeInputAssembler.assemble(session, participant, triggerSource, wakeRoundId);
            JudgeDecisionService.JudgeOutcome outcome = judgeDecisionService.decide(input);
            if (!outcome.answered() || outcome.verdictJson() == null) {
                return JudgeSpeak.unavailable("judge_unanswered");
            }
            JsonNode verdict = objectMapper.readTree(outcome.verdictJson());
            JsonNode speak = verdict.get("speak");
            if (speak == null || !speak.isBoolean()) {
                logger.warn("[LIFECYCLE] service=cp event=wake_judge_failed participantId={} round={} "
                        + "failureType={}", participant.getId(), wakeRoundId, "verdict_invalid");
                return JudgeSpeak.unavailable("verdict_invalid");
            }
            return speak.booleanValue() ? JudgeSpeak.spoke() : JudgeSpeak.declined();
        } catch (UnexpectedRollbackException judgeTransactionBroken) {
            logger.warn("[LIFECYCLE] service=cp event=wake_judge_failed participantId={} round={} "
                    + "failureType={}", participant.getId(), wakeRoundId,
                    judgeTransactionBroken.getClass().getSimpleName());
            throw judgeTransactionBroken;
        } catch (Exception judgeFailed) {
            logger.warn("[LIFECYCLE] service=cp event=wake_judge_failed participantId={} round={} "
                    + "failureType={}", participant.getId(), wakeRoundId,
                    judgeFailed.getClass().getSimpleName());
            return JudgeSpeak.unavailable("judge_error:" + judgeFailed.getClass().getSimpleName());
        }
    }
    private WakeFireResult refuseBrokenChain(UUID sessionId, UUID participantId, UUID responderPrincipalId,
                                             String triggerSource, String wakeRoundId, UUID parentRunId,
                                             String parentRunIdRaw) {
        dbLockTimeout.apply();
        sessionRepository.findByIdForUpdate(sessionId);
        ChatRun parentRun = chatRunRepository.findByIdForUpdate(parentRunId).orElse(null);
        if (parentRun == null) {
            return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                    "ancestor_missing", parentRunIdRaw, null);
        }
        try {
            chainWalker.walkFromRun(parentRun);
        } catch (DelegationChainWalker.AncestorMissingException missing) {
            return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                    "ancestor_missing", parentRunIdRaw,
                    "walkReason=" + missing.reason() + " detail=" + missing.getMessage());
        }
        if (chatRunRepository.existsByParentRunIdAndAgentPrincipalId(
                parentRunId.toString(), responderPrincipalId)) {
            return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                    "duplicate", parentRunIdRaw,
                    "responderPrincipalId=" + responderPrincipalId);
        }
        return null;
    }
    private WakeFireResult chainRefused(UUID sessionId, UUID participantId, String triggerSource,
                                        String wakeRoundId, String reason, String parentRunId,
                                        String detail) {
        logger.warn("[LIFECYCLE] service=cp event=wake_chain_refused sessionId={} participantId={} "
                        + "reason={} parentRunId={} detail={}",
                sessionId, participantId, reason, parentRunId, detail);
        audit(sessionId, participantId, triggerSource, wakeRoundId, "chain_refused", reason, null,
                parentRunId);
        return new WakeFireResult(false, null, "chain_refused", reason);
    }
    private String notifyHuman(UUID sessionId, SessionParticipant participant,
                               String triggerSource, String wakeRoundId, String parentRunId) {
        audit(sessionId, participant.getId(), triggerSource, wakeRoundId, "notify",
                null, null, parentRunId);
        if (userChannel == null || participant.getPrincipalId() == null) {
            logger.error("[LIFECYCLE] service=cp event=user_channel_push_failed sessionId={} participantId={} "
                            + "round={} reason={}", sessionId, participant.getId(), wakeRoundId,
                    userChannel == null ? "user_channel_absent" : "principal_missing");
            return "notify_hint_unavailable";
        }
        String userId = participant.getPrincipalId().toString();
        String hintSessionId = sessionId.toString();
        String hintParticipantId = participant.getId().toString();
        Runnable push = () -> {
            try {
                userChannel.participantNotified(userId, hintSessionId, hintParticipantId);
            } catch (RuntimeException failure) {
                logger.warn("[LIFECYCLE] service=cp event=user_channel_push_failed userId={} "
                                + "reason={} sessionId={}", userId,
                        failure.getClass().getSimpleName(), sessionId);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    push.run();
                }
            });
        } else {
            push.run();
        }
        return null;
    }
    private void audit(UUID sessionId, UUID participantId, String triggerSource,
                       String wakeRoundId, String outcome, String reason, UUID auditRunId,
                       String parentRunId) {
        Session session = sessionId == null ? null : sessionRepository.findById(sessionId).orElse(null);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("wakeRoundId", wakeRoundId == null ? "" : wakeRoundId);
        payload.put("participantId", participantId == null ? "" : participantId.toString());
        payload.put("triggerSource", triggerSource == null ? "" : triggerSource);
        payload.put("outcome", outcome);
        if (reason != null) {
            payload.put("reason", reason);
        }
        if (auditRunId != null) {
            payload.put("runId", auditRunId.toString());
        }
        if (parentRunId != null) {
            payload.put("parentRunId", parentRunId);
        }
        String workspaceId = session == null ? null : session.getWorkspaceId();
        String userId = session == null || session.getUserId() == null ? "" : session.getUserId();
        eventStoreService.append(sessionId == null ? "" : sessionId.toString(), workspaceId, userId,
                EVENT_WAKE_DISPATCH, payload);
        logger.info("[LIFECYCLE] service=cp event=wake_dispatch participantId={} outcome={} "
                + "round={}", participantId, outcome, wakeRoundId);
    }
    public record WakeFireResult(boolean dispatched, UUID runId, String outcome, String detail) {
        public WakeFireResult(boolean dispatched, UUID runId, String outcome) {
            this(dispatched, runId, outcome, null);
        }
    }
}
