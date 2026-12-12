package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipantCursor;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/** Participant access, authorization and view projection. */
final class SessionParticipantAccessSupport {
    private static final Logger logger = LoggerFactory.getLogger(SessionParticipantService.class);
    private final SessionParticipantService owner;
    private final SessionParticipantRepository participantRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final UserRepository userRepository;
    private final SessionReadAccess sessionReadAccess;
    private final RequesterAuthority requesterAuthority;
    private final EventStoreRepository eventStoreRepository;
    private final boolean sqlUnreadAggregation;
    private final SessionParticipantPermissionSupport permissionSupport;

    SessionParticipantAccessSupport(SessionParticipantService owner,
                                    SessionParticipantRepository participantRepository,
                                    AgentPrincipalRepository agentPrincipalRepository,
                                    UserRepository userRepository, SessionReadAccess sessionReadAccess,
                                    RequesterAuthority requesterAuthority,
                                    EventStoreRepository eventStoreRepository, boolean sqlUnreadAggregation,
                                    SessionParticipantPermissionSupport permissionSupport) {
        this.owner = owner;
        this.participantRepository = participantRepository;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.userRepository = userRepository;
        this.sessionReadAccess = sessionReadAccess;
        this.requesterAuthority = requesterAuthority;
        this.eventStoreRepository = eventStoreRepository;
        this.sqlUnreadAggregation = sqlUnreadAggregation;
        this.permissionSupport = permissionSupport;
    }
    public UUID responderPrincipalIdFor(UUID sessionId, String responderParticipantId) {
        SessionParticipantService.Responder responder = responderFor(sessionId, responderParticipantId);
        return responder == null ? null : responder.principalId();
    }
    public SessionParticipantService.Responder responderFor(UUID sessionId, String responderParticipantId) {
        if (sessionId == null) {
            return null;
        }
        SessionParticipant row;
        if (responderParticipantId != null && !responderParticipantId.isBlank()) {
            row = participantRepository
                    .findByIdAndSessionId(SessionParticipantPermissionSupport.parseUuid(responderParticipantId, "PARTICIPANT_NOT_FOUND"), sessionId)
                    .orElseThrow(SessionParticipantPermissionSupport::participantNotFound);
        } else {
            row = defaultToParticipants(sessionId).stream().findFirst().orElse(null);
        }
        return row == null ? null : new SessionParticipantService.Responder(row.getId(), row.getPrincipalKind(),
                row.getPrincipalId());
    }
    public List<SessionParticipantService.Responder> defaultToResponders(UUID sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return defaultToParticipants(sessionId).stream()
                .map(row -> new SessionParticipantService.Responder(row.getId(), row.getPrincipalKind(), row.getPrincipalId()))
                .toList();
    }
    List<SessionParticipant> defaultToParticipants(UUID sessionId) {
        return participantRepository.findBySessionIdOrderByOrderIndexAsc(sessionId).stream()
                .filter(row -> SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind()))
                .filter(row -> row.getDisabledAt() == null)
                .filter(SessionParticipant::hasDefaultTo)
                .toList();
    }
    public List<UUID> defaultToParticipantIds(UUID sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return defaultToParticipants(sessionId).stream().map(SessionParticipant::getId).toList();
    }
    public void replaceDefaultTo(UUID sessionId, Collection<UUID> requested) {
        if (sessionId == null || requested == null) {
            return;
        }
        Set<UUID> selected = new LinkedHashSet<>(requested);
        for (SessionParticipant row : participantRepository.findBySessionIdOrderByOrderIndexAsc(sessionId)) {
            boolean shouldCarry = SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())
                    && row.getDisabledAt() == null
                    && selected.contains(row.getId());
            String[] next = SessionParticipantDeliveryDefaults.withTo(
                    row.getDeliveryDefaults(), shouldCarry);
            if (!java.util.Arrays.equals(next, row.getDeliveryDefaults())) {
                row.setDeliveryDefaults(next);
                participantRepository.save(row);
            }
        }
    }
    SessionParticipant authorizeDeliverableInTransaction(String actorId, String workspaceId,
                                                                 String sessionId, String targetId) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(SessionParticipantPermissionSupport.parseUuid(targetId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantPermissionSupport::participantNotFound);
        if (row.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_DISABLED",
                    "This participant is disabled and cannot be a delivery target");
        }
        return row;
    }
    SessionParticipant authorizeAsParticipantInTransaction(String actorId, String workspaceId,
                                                                   String sessionId,
                                                                   String asParticipantId) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(SessionParticipantPermissionSupport.parseUuid(asParticipantId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantPermissionSupport::participantNotFound);
        if (row.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_DISABLED",
                    "This participant is disabled and cannot send messages");
        }
        UUID actorUuid = SessionParticipantPermissionSupport.parseUuid(actorId, "PARTICIPANT_CAP_DENIED");
        if (SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind())) {
            if (!actorUuid.equals(row.getPrincipalId())) {
                throw SessionParticipantPermissionSupport.capDenied();
            }
            return row;
        }
        if (!actorId.equals(session.getUserId())) {
            throw SessionParticipantPermissionSupport.capDenied();
        }
        AgentPrincipal principal = agentPrincipalRepository.findById(row.getPrincipalId())
                .orElseThrow(SessionParticipantPermissionSupport::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_DISABLED",
                    "The agent principal of this participant is disabled");
        }
        return row;
    }
    Session requireVisibleSession(String actorId, String workspaceId, String sessionId) {
        SessionReadAccess.Resolved resolved = sessionReadAccess.resolve(actorId, workspaceId, sessionId);
        if (!resolved.access().rosterAllowed()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "SESSION_ACCESS_DENIED",
                    "Only the session owner or an invited participant may read the participant list");
        }
        return resolved.session();
    }
    void requireDisplayNameNotReserved(String kind, UUID principalId) {
        String displayName = null;
        if (SessionParticipant.KIND_AGENT.equals(kind)) {
            displayName = agentPrincipalRepository.findById(principalId)
                    .map(com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal::getName).orElse(null);
        } else {
            displayName = userRepository.findById(principalId)
                    .map(com.cc01cc.p.xihe.cp.auth.entity.User::getUsername).orElse(null);
        }
        if (com.cc01cc.p.xihe.cp.chat.MentionParser.isReservedDisplayName(displayName)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_RESERVED_DISPLAY_NAME",
                    "The display name 'all' is reserved for @all");
        }
    }
    public String displayNameOf(SessionParticipant row) {
        if (row == null || row.getPrincipalId() == null) {
            return null;
        }
        if (SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())) {
            return agentPrincipalRepository.findById(row.getPrincipalId())
                    .map(com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal::getName).orElse(null);
        }
        return userRepository.findById(row.getPrincipalId())
                .map(SessionParticipantService::displayNameOf).orElse(null);
    }
    void requireManage(String actorId, String workspaceId, Session session) {
        if (!canManage(actorId, workspaceId, session)) {
            requesterAuthority.logActionAtomDenied(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                    uuidOrNull(actorId), uuidOrNull(workspaceId));
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_MANAGE_FORBIDDEN",
                    "Managing participants requires the session owner or MANAGE_WORKSPACE_AGENTS");
        }
    }
    static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    Map<UUID, AgentPrincipal> agentPrincipals(List<SessionParticipant> rows) {
        List<UUID> agentIds = rows.stream()
                .filter(row -> SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind()))
                .map(SessionParticipant::getPrincipalId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (agentIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, AgentPrincipal> byId = new LinkedHashMap<>();
        for (AgentPrincipal agent : agentPrincipalRepository.findAllById(agentIds)) {
            byId.put(agent.getId(), agent);
        }
        return byId;
    }
    boolean isSelfOwned(SessionParticipant row, String actorId, Session session,
                                Map<UUID, AgentPrincipal> agents) {
        if (actorId == null || session == null || !actorId.equals(session.getUserId())
                || row.getDisabledAt() != null) {
            return false;
        }
        UUID actor = UUID.fromString(actorId);
        if (SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind())) {
            return actor.equals(row.getPrincipalId());
        }
        AgentPrincipal agent = agents.get(row.getPrincipalId());
        if (!AgentAvailabilityGuard.isActivelyUsable(agent)) {
            return false;
        }
        return true;
    }
    boolean canManage(String actorId, String workspaceId, Session session) {
        return sessionReadAccess.canManage(actorId, workspaceId, session);
    }
    void requirePrincipalExists(String kind, UUID principalId) {
        if (SessionParticipant.KIND_HUMAN.equals(kind)) {
            if (!userRepository.existsById(principalId)) {
                throw SessionParticipantPermissionSupport.principalNotFound();
            }
            return;
        }
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(SessionParticipantPermissionSupport::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_PRINCIPAL_DISABLED",
                    "A disabled agent principal cannot join a session");
        }
    }
    long lastEventSequence(UUID sessionId) {
        return eventStoreRepository.findTopBySessionIdOrderBySequenceDesc(sessionId.toString())
                .map(event -> event.getSequence() == null ? 0L : event.getSequence())
                .orElse(0L);
    }
    Map<UUID, Integer> derivedMentionCounts(UUID sessionId,
                                                    Map<UUID, Long> cursorSeqByParticipant) {
        if (cursorSeqByParticipant == null || cursorSeqByParticipant.isEmpty()) {
            return Map.of();
        }
        if (sqlUnreadAggregation) {
            Map<UUID, Integer> aggregated = new LinkedHashMap<>();
            for (Object[] row : eventStoreRepository
                    .countUnreadMentionsByParticipant(sessionId.toString())) {
                if (row == null || row.length < 2 || !(row[0] instanceof UUID participant)
                        || !(row[1] instanceof Number count)) {
                    continue;
                }
                aggregated.put(participant, count.intValue());
            }
            return aggregated;
        }
        return derivedMentionCountsInJava(sessionId, cursorSeqByParticipant);
    }
    Map<UUID, Integer> derivedMentionCountsInJava(UUID sessionId,
                                                         Map<UUID, Long> cursorSeqByParticipant) {
        List<ContextEvent> events = eventStoreRepository
                .findBySessionIdAndEventTypeOrderBySequenceAsc(sessionId.toString(), SessionParticipantService.EVENT_WAKE_DISPATCH);
        Map<UUID, Integer> counts = new LinkedHashMap<>();
        for (ContextEvent event : events) {
            String participantId = notifyTargetParticipant(event.getPayload());
            if (participantId == null || event.getSequence() == null) {
                continue;
            }
            UUID participant;
            try {
                participant = UUID.fromString(participantId);
            } catch (IllegalArgumentException malformed) {
                continue;
            }
            Long threshold = cursorSeqByParticipant.get(participant);
            if (threshold == null || event.getSequence() <= threshold) {
                continue;
            }
            counts.merge(participant, 1, Integer::sum);
        }
        return counts;
    }
    static String notifyTargetParticipant(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            JsonNode payload = SessionParticipantService.PAYLOAD_READER.readTree(payloadJson);
            if (!"notify".equals(payload.path("outcome").asText())) {
                return null;
            }
            String participantId = payload.path("participantId").asText(null);
            return participantId == null || participantId.isBlank() ? null : participantId;
        } catch (tools.jackson.core.JacksonException malformed) {
            logger.warn("[LIFECYCLE] service=cp event=wake_dispatch_payload_unparsable reason={}",
                    malformed.getClass().getSimpleName());
            return null;
        }
    }
    static Map<UUID, Long> cursorThresholds(Map<UUID, SessionParticipantCursor> cursors) {
        Map<UUID, Long> thresholds = new LinkedHashMap<>();
        cursors.forEach((participantId, cursor) -> thresholds.put(participantId,
                cursor.getLastReadEventSeq() == null ? 0L : cursor.getLastReadEventSeq()));
        return thresholds;
    }
    SessionParticipantService.ParticipantView toView(SessionParticipant row, SessionParticipantCursor cursor,
                                     String humanDisplayName, boolean selfOwned, int unreadMentions,
                                     String workspaceId) {
        AgentPrincipal principal = SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())
                ? agentPrincipalRepository.findById(row.getPrincipalId()).orElse(null)
                : null;
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                permissionSupport.resolveBasePermissions(row.getPrincipalKind(), row.getPrincipalId(),
                        workspaceId);
        Set<GrantIntersectionEvaluator.PermissionAtom> session = row.getSessionPermission() == null
                ? null : SessionParticipantPermissionSupport.decodePermissions(row.getSessionPermission());
        Set<GrantIntersectionEvaluator.PermissionAtom> effective =
                SessionParticipantPermissionSupport.intersectWithBase(session == null ? base : session, base);
        SessionParticipantService.CursorView cursorView = cursor == null
                ? null
                : new SessionParticipantService.CursorView(cursor.getLastReadEventSeq(), unreadMentions,
                        cursor.getUpdatedAt());
        return new SessionParticipantService.ParticipantView(row.getId(), row.getPrincipalKind(), row.getPrincipalId(),
                row.getRole(), row.getOrderIndex(), row.getWakePolicy(), row.getRespondPolicy(),
                SessionParticipantDeliveryDefaults.viewOf(row.getDeliveryDefaults()),
                row.getCreatedAt(), row.getDisabledAt(),
                principal == null ? humanDisplayName : principal.getName(),
                principal == null ? null : principal.getDefaultModelProvider(),
                principal == null ? null : principal.getDefaultModelName(),
                principal == null ? null : sourceOf(principal),
                selfOwned, row.getWakeConfig(), cursorView,
                SessionParticipantPermissionSupport.permissionViews(base), session == null ? null : SessionParticipantPermissionSupport.permissionViews(session),
                SessionParticipantPermissionSupport.permissionViews(effective));
    }
    Map<UUID, String> humanDisplayNames(List<SessionParticipant> rows) {
        List<UUID> humanIds = rows.stream()
                .filter(row -> SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind()))
                .map(SessionParticipant::getPrincipalId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (humanIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> names = new LinkedHashMap<>();
        for (User user : userRepository.findAllById(humanIds)) {
            String name = displayNameOf(user);
            if (name != null) {
                names.put(user.getId(), name);
            }
        }
        return names;
    }
    String humanDisplayName(SessionParticipant row) {
        if (!SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind()) || row.getPrincipalId() == null) {
            return null;
        }
        return userRepository.findById(row.getPrincipalId())
                .map(SessionParticipantService::displayNameOf)
                .orElse(null);
    }
    static String displayNameOf(User user) {
        if (user == null) {
            return null;
        }
        String username = user.getUsername();
        return username != null && !username.isBlank() ? username : null;
    }
    static String sourceOf(AgentPrincipal principal) {
        return "organization";
    }
    static String requireKind(String value) {
        if (value == null || !SessionParticipantService.KINDS.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_KIND",
                    "principalKind must be HUMAN or AGENT");
        }
        return value;
    }
    static String requireRole(String value) {
        if (!SessionParticipantService.ROLES.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_ROLE",
                    "role must be MEMBER or GUARD");
        }
        return value;
    }
    static tools.jackson.databind.JsonNode requireValidWakeConfig(
            String wakePolicy, java.util.Map<String, Object> wakeConfig) {
        boolean schedule = SessionParticipant.WAKE_SCHEDULE.equals(wakePolicy);
        if (!schedule) {
            if (wakeConfig != null && !wakeConfig.isEmpty()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_CONFIG",
                        "wakeConfig is only valid when wakePolicy is SCHEDULE; it must be omitted otherwise");
            }
            return null;
        }
        if (wakeConfig == null || wakeConfig.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_CONFIG",
                    "wakeConfig with intervalSeconds is required when wakePolicy is SCHEDULE");
        }
        Object rawInterval = wakeConfig.get("intervalSeconds");
        if (!(rawInterval instanceof Number interval) || interval.intValue() < 60) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_CONFIG",
                    "wakeConfig.intervalSeconds is required and must be >= 60");
        }
        Object jitter = wakeConfig.get("jitterSeconds");
        if (jitter != null && (!(jitter instanceof Number) || ((Number) jitter).intValue() < 0)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_CONFIG",
                    "wakeConfig.jitterSeconds must be a non-negative integer");
        }
        Object maxConcurrent = wakeConfig.get("maxConcurrent");
        if (maxConcurrent != null && (!(maxConcurrent instanceof Number)
                || ((Number) maxConcurrent).intValue() < 1)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_CONFIG",
                    "wakeConfig.maxConcurrent must be a positive integer");
        }
        return new tools.jackson.databind.ObjectMapper().valueToTree(wakeConfig);
    }
    static String requireWake(String value) {
        if (!SessionParticipantService.WAKES.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_POLICY",
                    "wakePolicy must be ALL_MESSAGES or MENTION");
        }
        return value;
    }
    static String requireRespond(String value) {
        if (!SessionParticipantService.RESPONDS.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_RESPOND_POLICY",
                    "respondPolicy must be ALWAYS, WHEN_MENTIONED, JUDGE or MUTED");
        }
        return value;
    }
}
