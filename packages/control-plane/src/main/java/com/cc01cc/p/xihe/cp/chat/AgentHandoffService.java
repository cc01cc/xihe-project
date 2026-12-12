package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentHandoffService {
    private static final Logger logger = LoggerFactory.getLogger(AgentHandoffService.class);
    static final int MAX_CONTENT_LENGTH = ChatRunGuidanceService.MAX_BODY_LENGTH;
    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private final ChatRunRepository chatRunRepository;
    private final SessionParticipantRepository sessionParticipantRepository;
    private final MessageRepository messageRepository;
    private final ChatSubmissionService chatSubmissionService;
    private final WakeFanOutService wakeFanOutService;
    private final ObjectMapper objectMapper;
    private final SessionParticipantService sessionParticipantService;
    public AgentHandoffService(ChatRunRepository chatRunRepository,
                               SessionParticipantRepository sessionParticipantRepository,
                               MessageRepository messageRepository,
                               ChatSubmissionService chatSubmissionService,
                               WakeFanOutService wakeFanOutService,
                               SessionParticipantService sessionParticipantService,
                               ObjectMapper objectMapper) {
        this.chatRunRepository = chatRunRepository;
        this.sessionParticipantRepository = sessionParticipantRepository;
        this.messageRepository = messageRepository;
        this.chatSubmissionService = chatSubmissionService;
        this.wakeFanOutService = wakeFanOutService;
        this.sessionParticipantService = sessionParticipantService;
        this.objectMapper = objectMapper;
    }
    public record HandoffOutcome(String runId, String roundId, String messageId,
                                 WakeFanOutService.TargetedWake to,
                                 List<UUID> ccNotified, List<UUID> ccIgnored,
                                 List<String> unresolvedNames) {
    }
    public record RosterPeer(String participantId, String displayName, String principalKind,
                             String role, String respondPolicy, List<String> deliveryDefaults,
                             boolean disabled) {
    }
    public HandoffOutcome handoff(String runId, String content, List<UUID> toParticipantIds,
                                  List<UUID> ccParticipantIds, String idempotencyKey) {
        return handoff(runId, content, toParticipantIds, List.of(), ccParticipantIds, List.of(),
                idempotencyKey);
    }
    public HandoffOutcome handoff(String runId, String content, List<UUID> toParticipantIds,
                                  List<String> toDisplayNames, List<UUID> ccParticipantIds,
                                  List<String> ccDisplayNames, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "HANDOFF_IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key header is required");
        }
        if (idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "HANDOFF_IDEMPOTENCY_KEY_TOO_LONG",
                    "Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        if (content == null || content.isBlank()) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "HANDOFF_CONTENT_REQUIRED",
                    "Hand-off content is required: the audience must be able to read it");
        }
        if (content.length() > MAX_CONTENT_LENGTH) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "HANDOFF_CONTENT_TOO_LONG",
                    "Hand-off content exceeds " + MAX_CONTENT_LENGTH + " characters");
        }
        List<UUID> toIds = distinct(toParticipantIds);
        List<UUID> ccIds = distinct(ccParticipantIds);
        List<String> toNames = cleanNames(toDisplayNames);
        List<String> ccNames = cleanNames(ccDisplayNames);
        if (toIds.isEmpty() && ccIds.isEmpty() && toNames.isEmpty() && ccNames.isEmpty()) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "HANDOFF_TARGETS_REQUIRED",
                    "A hand-off names at least one TO or CC participant of this session");
        }
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "HANDOFF_RUN_NOT_FOUND",
                        "Run not found: " + runId));
        if (ChatRunRepository.TERMINAL_STATUSES.contains(run.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "HANDOFF_RUN_NOT_ACTIVE",
                    "Run is terminal (" + run.getStatus() + "); no hand-off from a finished turn");
        }
        String sessionIdText = run.getSessionId();
        String workspaceId = run.getWorkspaceId();
        String ownerUserId = run.getUserId();
        UUID sessionId = UUID.fromString(sessionIdText);
        UUID responder = run.getAgentPrincipalId();
        if (responder == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "HANDOFF_RUN_HAS_NO_RESPONDER",
                    "Run carries no responder principal, so the hand-off cannot be attributed");
        }
        SessionParticipant caller = sessionParticipantRepository
                .findFirstBySessionIdAndPrincipalId(sessionId, responder)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                        "HANDOFF_RUN_HAS_NO_RESPONDER",
                        "Responder principal is not a participant of this session"));
        String roundId = "wake:to:agent:" + runId;
        List<String> unresolvedNames = new ArrayList<>();
        List<UUID> resolvedTo = new ArrayList<>(toIds);
        List<UUID> resolvedCc = new ArrayList<>(ccIds);
        if (!toNames.isEmpty() || !ccNames.isEmpty()) {
            List<SessionParticipantService.ParticipantView> roster =
                    sessionParticipantService.list(ownerUserId, workspaceId, sessionIdText)
                            .participants();
            resolveNames(roster, toNames, resolvedTo, unresolvedNames);
            resolveNames(roster, ccNames, resolvedCc, unresolvedNames);
        }
        for (String unresolved : unresolvedNames) {
            wakeFanOutService.auditUnresolvedTargetName(sessionId, workspaceId, ownerUserId, roundId,
                    "to");
            logger.warn("[LIFECYCLE] service=cp event=wake_to_handoff outcome=refused "
                            + "reason=mention_unresolved runId={} round={} name={}", runId, roundId,
                    unresolved);
        }
        if (resolvedTo.isEmpty() && resolvedCc.isEmpty()) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "HANDOFF_TARGETS_REQUIRED",
                    "A hand-off names at least one TO or CC participant of this session"
                            + " (unresolved=" + String.join(",", unresolvedNames)
                            + ", reason=mention_unresolved)");
        }
        if (resolvedTo.contains(caller.getId()) || resolvedCc.contains(caller.getId())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_SELF_TARGET",
                    "A hand-off cannot name the handing-off participant");
        }
        List<UUID> alreadyDelivered = deliveryTargets(run, resolvedTo);
        List<UUID> freshTargets = new ArrayList<>(resolvedTo);
        freshTargets.removeAll(alreadyDelivered);
        WakeFanOutService.TargetedWake fresh = freshTargets.isEmpty()
                ? new WakeFanOutService.TargetedWake(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of(), 0)
                : wakeFanOutService.agentHandoffFanOut(sessionId, workspaceId, ownerUserId, runId,
                        content, freshTargets);
        WakeFanOutService.TargetedWake to = mergeAlreadyTargeted(fresh, alreadyDelivered,
                resolvedTo.size());
        List<UUID> ccRequested = new ArrayList<>();
        for (UUID participantId : resolvedCc) {
            if (!resolvedTo.contains(participantId)) {
                ccRequested.add(participantId);
            }
        }
        List<UUID> ccNotified = wakeFanOutService.notifyExplicitObservers(sessionId,
                workspaceId, ownerUserId, roundId, ccRequested);
        List<UUID> ccIgnored = new ArrayList<>(ccRequested);
        ccIgnored.removeAll(ccNotified);
        int acted = to.runIds().size() + to.deferredTargets().size() + to.notifiedTargets().size()
                + to.suppressedTargets().size() + ccNotified.size();
        String messageId = null;
        if (acted > 0) {
            messageId = chatSubmissionService.persistAssistantResponse(sessionIdText, runId,
                    content, null, ChatSubmissionService.AssistantWriteKind.AGENT_HANDOFF);
        }
        logger.info("[LIFECYCLE] service=cp event=wake_to_handoff sessionId={} round={} targets={} "
                        + "dispatched={} deferred={} failed={} notified={} suppressed={} "
                        + "alreadyTargeted={} ccNotified={} ccIgnored={} unresolvedNames={} announced={}",
                sessionId, roundId,
                resolvedTo.size(),
                to.runIds().size(), to.deferredTargets().size(), to.failedTargets().size(),
                to.notifiedTargets().size(), to.suppressedTargets().size(),
                to.alreadyTargeted().size(), ccNotified.size(),
                ccIgnored.size(), unresolvedNames, messageId != null);
        return new HandoffOutcome(runId, roundId, messageId, to, List.copyOf(ccNotified),
                List.copyOf(ccIgnored), List.copyOf(unresolvedNames));
    }
    private List<UUID> deliveryTargets(ChatRun run, List<UUID> requested) {
        String userMessageId = run.getUserMessageId();
        if (userMessageId == null || userMessageId.isBlank() || requested.isEmpty()) {
            return List.of();
        }
        Message userMessage;
        try {
            userMessage = messageRepository.findById(UUID.fromString(userMessageId)).orElse(null);
        } catch (IllegalArgumentException notUuid) {
            logger.warn("[LIFECYCLE] service=cp event=wake_to_handoff outcome=already_targeted_scan "
                            + "reason=user_message_id_invalid runId={}", run.getId());
            return List.of();
        }
        if (userMessage == null || userMessage.getDelivery() == null
                || userMessage.getDelivery().isBlank()) {
            return List.of();
        }
        try {
            JsonNode delivery = objectMapper.readTree(userMessage.getDelivery());
            JsonNode to = delivery == null ? null : delivery.get("to");
            if (to == null || !to.isArray()) {
                return List.of();
            }
            List<UUID> hits = new ArrayList<>();
            for (JsonNode node : to) {
                if (!node.isTextual()) {
                    continue;
                }
                UUID participantId;
                try {
                    participantId = UUID.fromString(node.asText());
                } catch (IllegalArgumentException notParticipantId) {
                    continue;
                }
                if (requested.contains(participantId) && !hits.contains(participantId)) {
                    hits.add(participantId);
                }
            }
            return List.copyOf(hits);
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=wake_to_handoff outcome=already_targeted_scan "
                            + "reason=unreadable_delivery runId={} failureType={}", run.getId(),
                    unreadable.getClass().getSimpleName());
            return List.of();
        }
    }
    static WakeFanOutService.TargetedWake mergeAlreadyTargeted(
            WakeFanOutService.TargetedWake fresh, List<UUID> alreadyDelivered, int requested) {
        if (alreadyDelivered.isEmpty() && fresh.targets() == requested) {
            return fresh;
        }
        List<WakeFanOutService.TargetedFailure> already = new ArrayList<>(fresh.alreadyTargeted());
        for (UUID participantId : alreadyDelivered) {
            already.add(new WakeFanOutService.TargetedFailure(participantId.toString(),
                    "already_targeted", "delivery.to"));
        }
        return new WakeFanOutService.TargetedWake(fresh.runIds(), fresh.failedTargets(),
                fresh.deferredTargets(), fresh.notifiedTargets(), fresh.suppressedTargets(),
                already, requested);
    }
    public List<RosterPeer> roster(String runId) {
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "HANDOFF_RUN_NOT_FOUND",
                        "Run not found: " + runId));
        return sessionParticipantService.list(run.getUserId(), run.getWorkspaceId(), run.getSessionId())
                .participants().stream()
                .map(view -> new RosterPeer(view.participantId().toString(), view.displayName(),
                        view.principalKind(), view.role(), view.respondPolicy(),
                        view.deliveryDefaults() == null ? List.of() : view.deliveryDefaults(),
                        view.disabledAt() != null))
                .toList();
    }
    private static List<String> cleanNames(List<String> names) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : names) {
            if (raw == null) {
                continue;
            }
            String name = raw.trim();
            while (name.startsWith("@")) {
                name = name.substring(1).trim();
            }
            if (!name.isEmpty()) {
                seen.add(name);
            }
        }
        return List.copyOf(seen);
    }
    private static void resolveNames(List<SessionParticipantService.ParticipantView> roster,
                                    List<String> names, List<UUID> target,
                                    List<String> unresolved) {
        for (String name : names) {
            List<SessionParticipantService.ParticipantView> hits = roster.stream()
                    .filter(view -> view.displayName() != null
                            && view.displayName().equalsIgnoreCase(name))
                    .toList();
            if (hits.size() == 1) {
                UUID id = hits.get(0).participantId();
                if (!target.contains(id)) {
                    target.add(id);
                }
            } else if (!unresolved.contains(name)) {
                unresolved.add(name);
            }
        }
    }
    private static List<UUID> distinct(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<UUID> seen = new LinkedHashSet<>();
        for (UUID id : ids) {
            if (id != null) {
                seen.add(id);
            }
        }
        return List.copyOf(seen);
    }
}
