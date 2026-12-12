package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipantCursor;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** Participant list/cursor/add/update/remove orchestration. */
final class SessionParticipantMutationSupport {
    private static final Logger logger = LoggerFactory.getLogger(SessionParticipantService.class);
    private final SessionParticipantService owner;
    private final SessionParticipantRepository participantRepository;
    private final SessionParticipantCursorRepository cursorRepository;
    private final SessionRepository sessionRepository;
    private final AuditLogger auditLogger;
    private final com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService;
    private final boolean sqlUnreadAggregation;
    private final SessionParticipantAccessSupport accessSupport;
    private final SessionParticipantPermissionSupport permissionSupport;

    SessionParticipantMutationSupport(SessionParticipantService owner,
                                      SessionParticipantRepository participantRepository,
                                      SessionParticipantCursorRepository cursorRepository,
                                      SessionRepository sessionRepository, AuditLogger auditLogger,
                                      com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService,
                                      boolean sqlUnreadAggregation,
                                      SessionParticipantAccessSupport accessSupport,
                                      SessionParticipantPermissionSupport permissionSupport) {
        this.owner = owner;
        this.participantRepository = participantRepository;
        this.cursorRepository = cursorRepository;
        this.sessionRepository = sessionRepository;
        this.auditLogger = auditLogger;
        this.wakeScheduleProjectionService = wakeScheduleProjectionService;
        this.sqlUnreadAggregation = sqlUnreadAggregation;
        this.accessSupport = accessSupport;
        this.permissionSupport = permissionSupport;
    }
    static boolean isPostgres(javax.sql.DataSource dataSource) {
        if (dataSource == null) {
            return false;
        }
        try (java.sql.Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase(java.util.Locale.ROOT).contains("postgresql");
        } catch (java.sql.SQLException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=unread_aggregation_probe_failed reason={}",
                    unreadable.getClass().getSimpleName());
            return false;
        }
    }
    boolean usesSqlUnreadAggregation() {
        return sqlUnreadAggregation;
    }
    public SessionParticipantService.ListView list(String actorId, String workspaceId, String sessionId) {
        Session session = accessSupport.requireVisibleSession(actorId, workspaceId, sessionId);
        List<SessionParticipant> rows = participantRepository
                .findBySessionIdOrderByOrderIndexAsc(session.getId());
        Map<UUID, SessionParticipantCursor> cursors = new LinkedHashMap<>();
        if (!rows.isEmpty()) {
            cursorRepository.findByParticipantIdIn(rows.stream().map(SessionParticipant::getId).toList())
                    .forEach(cursor -> cursors.put(cursor.getParticipantId(), cursor));
        }
        Map<UUID, String> humanNames = accessSupport.humanDisplayNames(rows);
        Map<UUID, AgentPrincipal> agents = accessSupport.agentPrincipals(rows);
        Map<UUID, Integer> unread = accessSupport.derivedMentionCounts(session.getId(), SessionParticipantAccessSupport.cursorThresholds(cursors));
        List<SessionParticipantService.ParticipantView> views = new ArrayList<>(rows.size());
        for (SessionParticipant row : rows) {
            views.add(accessSupport.toView(row, cursors.get(row.getId()), humanNames.get(row.getPrincipalId()),
                    accessSupport.isSelfOwned(row, actorId, session, agents),
                    unread.getOrDefault(row.getId(), 0), workspaceId));
        }
        Map<String, Boolean> capabilities = new LinkedHashMap<>();
        capabilities.put(SessionParticipantService.CAP_VIEW, true);
        capabilities.put(SessionParticipantService.CAP_MANAGE, accessSupport.canManage(actorId, workspaceId, session));
        capabilities.put(SessionParticipantService.CAP_MENTION, true);
        capabilities.put(SessionParticipantService.CAP_SPEAK_AS, views.stream().anyMatch(SessionParticipantService.ParticipantView::selfOwned));
        return new SessionParticipantService.ListView(views, capabilities);
    }
    public SessionParticipantService.CursorView advanceCursor(String actorId, String workspaceId, String sessionId,
                                    String participantId, Long requestedSeq) {
        UUID sessionUuid = SessionParticipantPermissionSupport.parseUuid(sessionId, "SESSION_NOT_FOUND");
        UUID participantUuid = SessionParticipantPermissionSupport.parseUuid(participantId, "PARTICIPANT_NOT_FOUND");
        Session session = sessionRepository.findById(sessionUuid)
                .filter(found -> found.getWorkspaceId() == null
                        ? true
                        : found.getWorkspaceId().equals(workspaceId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND",
                        "Session not found"));
        if (session.getWorkspaceId() == null) {
            accessSupport.requireVisibleSession(actorId, null, sessionId);
        }
        SessionParticipant row = participantRepository.findByIdAndSessionId(participantUuid, session.getId())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_NOT_FOUND",
                        "Participant not found"));
        boolean selfHuman = SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind())
                && actorId != null
                && row.getPrincipalId() != null
                && actorId.equals(row.getPrincipalId().toString());
        if (!selfHuman) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "CURSOR_SELF_ONLY",
                    "The read cursor can only be advanced by its own human participant");
        }
        long requested = requestedSeq == null ? 0L : Math.max(0L, requestedSeq);
        long clamped = Math.min(requested, accessSupport.lastEventSequence(session.getId()));
        SessionParticipantCursor cursor = cursorRepository.findById(participantUuid)
                .orElseGet(() -> new SessionParticipantCursor(participantUuid, 0L));
        long current = cursor.getLastReadEventSeq() == null ? 0L : cursor.getLastReadEventSeq();
        long next = Math.max(current, clamped);
        cursor.setLastReadEventSeq(next);
        SessionParticipantCursor saved = cursorRepository.save(cursor);
        long threshold = saved.getLastReadEventSeq() == null ? 0L : saved.getLastReadEventSeq();
        int unread = accessSupport.derivedMentionCounts(session.getId(), Map.of(participantUuid, threshold))
                .getOrDefault(participantUuid, 0);
        return new SessionParticipantService.CursorView(saved.getLastReadEventSeq(), unread, saved.getUpdatedAt());
    }
    public SessionParticipantService.ParticipantView add(String actorId, String workspaceId, String sessionId, SessionParticipantService.AddRequest request) {
        Session session = accessSupport.requireVisibleSession(actorId, workspaceId, sessionId);
        accessSupport.requireManage(actorId, workspaceId, session);
        String kind = SessionParticipantAccessSupport.requireKind(request.principalKind());
        UUID principalId = SessionParticipantPermissionSupport.parseUuid(request.principalId(), "PARTICIPANT_INVALID_PRINCIPAL");
        if (SessionParticipant.KIND_HUMAN.equals(kind)
                && session.getUserId() != null
                && session.getUserId().equals(principalId.toString())) {
            throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_ALREADY_EXISTS",
                    "The Session owner is derived from the Session row and is not a participant");
        }
        String role = request.role() == null || request.role().isBlank()
                ? SessionParticipant.ROLE_MEMBER : SessionParticipantAccessSupport.requireRole(request.role());
        accessSupport.requirePrincipalExists(kind, principalId);
        accessSupport.requireDisplayNameNotReserved(kind, principalId);
        if (participantRepository.existsBySessionIdAndPrincipalKindAndPrincipalId(
                session.getId(), kind, principalId)) {
            throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_ALREADY_EXISTS",
                    "This principal is already a participant of the session");
        }
        String wake = request.wakePolicy() == null || request.wakePolicy().isBlank()
                ? SessionParticipant.WAKE_MENTION : SessionParticipantAccessSupport.requireWake(request.wakePolicy());
        tools.jackson.databind.JsonNode wakeConfig =
                SessionParticipantAccessSupport.requireValidWakeConfig(wake, request.wakeConfig());
        String respond = request.respondPolicy() == null || request.respondPolicy().isBlank()
                ? SessionParticipant.defaultRespondPolicy(role)
                : SessionParticipantAccessSupport.requireRespond(request.respondPolicy());
        int orderIndex = participantRepository.maxOrderIndex(session.getId()) + 10;
        SessionParticipant toSave = new SessionParticipant(
                session.getId(), kind, principalId, role, orderIndex, wake, respond);
        toSave.setWakeConfig(wakeConfig);
        toSave.setDeliveryDefaults(SessionParticipantDeliveryDefaults.normalize(request.deliveryDefaults()));
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                permissionSupport.resolveBasePermissions(kind, principalId, workspaceId);
        if (request.sessionPermissionProvided()) {
            toSave.setSessionPermission(SessionParticipantPermissionSupport.encodePermissions(
                    permissionSupport.validateSessionPermission(request.sessionPermission(), base)));
        } else {
            toSave.setSessionPermission(permissionSupport.defaultSessionPermission(
                    session, kind, principalId, base));
        }
        SessionParticipant saved = participantRepository.save(toSave);
        cursorRepository.save(new SessionParticipantCursor(saved.getId(),
                accessSupport.lastEventSequence(session.getId())));
        wakeScheduleProjectionService.syncParticipant(saved, session);
        return accessSupport.toView(saved, null, accessSupport.humanDisplayName(saved),
                accessSupport.isSelfOwned(saved, actorId, session, accessSupport.agentPrincipals(List.of(saved))), 0,
                workspaceId);
    }
    static final int ORDER_STEP = 10;
    public void ensureDefaultToParticipant(UUID sessionId, String agentPrincipalId) {
        if (sessionId == null || agentPrincipalId == null || agentPrincipalId.isBlank()) {
            return;
        }
        UUID principalId = SessionParticipantPermissionSupport.parseUuid(agentPrincipalId, "INVALID_AGENT_PRINCIPAL");
        SessionParticipant existing = participantRepository
                .findFirstBySessionIdAndPrincipalId(sessionId, principalId)
                .orElse(null);
        if (existing != null) {
            if (SessionParticipant.KIND_AGENT.equals(existing.getPrincipalKind())
                    && !SessionParticipant.ROLE_GUARD.equals(existing.getRole())
                    && existing.getDisabledAt() == null && !existing.hasDefaultTo()) {
                existing.setDeliveryDefaults(SessionParticipantDeliveryDefaults.withTo(
                        existing.getDeliveryDefaults(), true));
                participantRepository.save(existing);
            }
            return;
        }
        Session session = sessionRepository.findById(sessionId).orElse(null);
        int orderIndex = participantRepository.maxOrderIndex(sessionId) + ORDER_STEP;
        SessionParticipant row = new SessionParticipant(
                sessionId, SessionParticipant.KIND_AGENT,
                principalId,
                SessionParticipant.ROLE_MEMBER, orderIndex,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        row.setDeliveryDefaults(SessionParticipantDeliveryDefaults.withTo(null, true));
        row.setSessionPermission(permissionSupport.defaultSessionPermission(session, SessionParticipant.KIND_AGENT,
                principalId, permissionSupport.resolveBasePermissions(SessionParticipant.KIND_AGENT, principalId,
                        session == null ? null : session.getWorkspaceId())));
        SessionParticipant saved = participantRepository.save(row);
        cursorRepository.save(new SessionParticipantCursor(saved.getId(), 0L));
    }
    public SessionParticipantService.ParticipantView update(String actorId, String workspaceId, String sessionId,
                                  String participantId, SessionParticipantService.UpdateRequest request) {
        Session session = accessSupport.requireVisibleSession(actorId, workspaceId, sessionId);
        accessSupport.requireManage(actorId, workspaceId, session);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(SessionParticipantPermissionSupport.parseUuid(participantId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantPermissionSupport::participantNotFound);
        if (request.role() != null && !request.role().isBlank()) {
            String role = SessionParticipantAccessSupport.requireRole(request.role());
            row.setRole(role);
        }
        if (request.wakePolicy() != null && !request.wakePolicy().isBlank()) {
            row.setWakePolicy(SessionParticipantAccessSupport.requireWake(request.wakePolicy()));
        }
        if (request.respondPolicy() != null && !request.respondPolicy().isBlank()) {
            row.setRespondPolicy(SessionParticipantAccessSupport.requireRespond(request.respondPolicy()));
        }
        if (request.deliveryDefaults() != null) {
            row.setDeliveryDefaults(
                    SessionParticipantDeliveryDefaults.normalize(request.deliveryDefaults()));
        }
        boolean permissionChanged = request.sessionPermissionProvided();
        if (permissionChanged) {
            Set<GrantIntersectionEvaluator.PermissionAtom> base =
                    permissionSupport.resolveBasePermissions(row.getPrincipalKind(), row.getPrincipalId(), workspaceId);
            row.setSessionPermission(request.sessionPermission() == null
                    ? null
                    : SessionParticipantPermissionSupport.encodePermissions(permissionSupport.validateSessionPermission(request.sessionPermission(), base)));
        }
        if (request.wakePolicy() != null && !request.wakePolicy().isBlank()) {
            String wake = SessionParticipantAccessSupport.requireWake(request.wakePolicy());
            row.setWakePolicy(wake);
            row.setWakeConfig(SessionParticipantAccessSupport.requireValidWakeConfig(wake, request.wakeConfig()));
        } else if (request.wakeConfig() != null) {
            row.setWakeConfig(SessionParticipantAccessSupport.requireValidWakeConfig(row.getWakePolicy(), request.wakeConfig()));
        }
        if (request.disabled() != null) {
            row.setDisabledAt(Boolean.TRUE.equals(request.disabled()) ? Instant.now() : null);
        }
        SessionParticipant saved = participantRepository.save(row);
        if (permissionChanged && auditLogger != null) {
            auditLogger.recordDurableChange(actorId, workspaceId,
                    "session_participant_permission_changed", "session_participant",
                    saved.getId().toString(),
                    "mode=" + (saved.getSessionPermission() == null ? "inherit" : "explicit"));
        }
        wakeScheduleProjectionService.syncParticipant(saved, session);
        SessionParticipantCursor savedCursor = cursorRepository.findById(saved.getId()).orElse(null);
        long savedThreshold = savedCursor == null || savedCursor.getLastReadEventSeq() == null
                ? 0L : savedCursor.getLastReadEventSeq();
        return accessSupport.toView(saved, savedCursor, accessSupport.humanDisplayName(saved),
                accessSupport.isSelfOwned(saved, actorId, session, accessSupport.agentPrincipals(List.of(saved))),
                accessSupport.derivedMentionCounts(saved.getSessionId(), Map.of(saved.getId(), savedThreshold))
                        .getOrDefault(saved.getId(), 0), workspaceId);
    }
    public void remove(String actorId, String workspaceId, String sessionId, String participantId) {
        Session session = accessSupport.requireVisibleSession(actorId, workspaceId, sessionId);
        accessSupport.requireManage(actorId, workspaceId, session);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(SessionParticipantPermissionSupport.parseUuid(participantId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantPermissionSupport::participantNotFound);
        if (row.getDisabledAt() == null) {
            row.setDisabledAt(Instant.now());
            participantRepository.save(row);
        }
        wakeScheduleProjectionService.cancelProjection(row);
    }
}
