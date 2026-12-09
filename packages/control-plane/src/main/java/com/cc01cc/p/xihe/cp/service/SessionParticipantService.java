package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.service.principal.AgentAvailabilityGuard;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.entity.SessionParticipantCursor;
import com.cc01cc.p.xihe.cp.entity.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.Comparator;

/**
 * PLAN-0623 M1a: session participants — CRUD, invariants and the two authorization paths.
 *
 * <p>The two paths are deliberately different (D23-08):</p>
 * <ul>
 *   <li><b>manage</b> (add / change / remove a member) — the session owner, or whoever holds
 *       {@code MANAGE_WORKSPACE_AGENTS} in the session's workspace. An administrator may therefore
 *       <i>add people</i> to a conversation they do not own.</li>
 *   <li><b>send as</b> ({@code asParticipantId}) — only as a participant the caller is authorized
 *       for: themselves (HUMAN), or an agent principal in a session they own. Holding
 *       {@code MANAGE_WORKSPACE_AGENTS} never grants "speak on someone else's behalf"; that is
 *       speaking for someone else ({@code PARTICIPANT_CAP_DENIED}).</li>
 * </ul>
 *
 * <p>D23-13: the PRIMARY participant is unique (database partial index), cannot be removed and
 * cannot be transferred. Those refusals carry explicit business codes — never a 500 and never a
 * bare {@code DataIntegrityViolationException}.</p>
 */
@Service
public class SessionParticipantService {

    /** Capability keys exposed to the UI (PLAN-0623 UI: 点击前就要禁用/提示). */
    public static final String CAP_VIEW = "view";
    public static final String CAP_MANAGE = "manage";
    public static final String CAP_MENTION = "mention";
    public static final String CAP_SPEAK_AS = "speakAs";

    private static final Set<String> KINDS = Set.of(SessionParticipant.KIND_HUMAN,
            SessionParticipant.KIND_AGENT);
    private static final Set<String> ROLES = Set.of(SessionParticipant.ROLE_PRIMARY,
            SessionParticipant.ROLE_MEMBER, SessionParticipant.ROLE_GUARD);
    private static final Set<String> WAKES = Set.of(SessionParticipant.WAKE_ALL_MESSAGES,
            SessionParticipant.WAKE_MENTION, SessionParticipant.WAKE_SCHEDULE);
    private static final Set<String> RESPONDS = Set.of(SessionParticipant.RESPOND_ALWAYS,
            SessionParticipant.RESPOND_WHEN_MENTIONED, SessionParticipant.RESPOND_JUDGE,
            SessionParticipant.RESPOND_MUTED);

    private final SessionParticipantRepository participantRepository;
    private final SessionParticipantCursorRepository cursorRepository;
    private final SessionRepository sessionRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final UserRepository userRepository;
    private final WorkspaceService workspaceService;
    private final GrantAuthorizationService grantAuthorizationService;
    /** PLAN-0668 D1: the single visibility primitive (also used by SessionService). */
    private final SessionReadAccess sessionReadAccess;
    /** PLAN-0651 T1.5 (proposal B): emits the canonical {@code action_atom_denied} deny stream. */
    private final RequesterAuthority requesterAuthority;
    /**
     * task-1688: the existing HUMAN/AGENT cap resolver. It is the only source of {@code base};
     * this service never recreates role/preset-to-atom mapping.
     */
    private final ParticipantCapabilityService participantCapabilityService;
    /** task-1689: absent means sessionPermission inherits the member's live base. */
    private final WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource;
    /** task-1689: permission edits and the explicit workspace-default reset are audited. */
    private final AuditLogger auditLogger;
    private final com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService;
    /** PLAN-0660 T5.1/T5.2: session max sequence (clamp) + the derived unread aggregate. */
    private final EventStoreRepository eventStoreRepository;

    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(SessionParticipantService.class);
    private static final String EVENT_WAKE_DISPATCH = "wake_dispatch";
    private static final tools.jackson.databind.ObjectReader PAYLOAD_READER =
            new tools.jackson.databind.ObjectMapper().reader();
    private static final ObjectMapper PERMISSION_MAPPER = new ObjectMapper();

    /** True when the unread aggregate may run as native PostgreSQL JSONB SQL (PLAN-0670 M2b T2b.2). */
    private final boolean sqlUnreadAggregation;

    /**
     * PLAN-0670 M2b (T2b.2): Spring wires this constructor; {@code dataSource} decides whether the
     * roster may aggregate unread mentions in PostgreSQL. On the H2 legacy unit lane the answer is
     * {@code false} and the Java fallback keeps running — the two paths must produce identical
     * counts, and the PostgreSQL path has its own integration test.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SessionParticipantService(SessionParticipantRepository participantRepository,
                                     SessionParticipantCursorRepository cursorRepository,
                                     SessionRepository sessionRepository,
                                     AgentPrincipalRepository agentPrincipalRepository,
                                     UserRepository userRepository,
                                     WorkspaceService workspaceService,
                                     GrantAuthorizationService grantAuthorizationService,
                com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService,
            EventStoreRepository eventStoreRepository,
            SessionReadAccess sessionReadAccess,
            javax.sql.DataSource dataSource,
            RequesterAuthority requesterAuthority,
            ParticipantCapabilityService participantCapabilityService,
            org.springframework.beans.factory.ObjectProvider<WorkspaceDefaultPermissionSource>
                    workspaceDefaultPermissionSource,
            AuditLogger auditLogger) {
        this(participantRepository, cursorRepository, sessionRepository, agentPrincipalRepository,
                userRepository, workspaceService, grantAuthorizationService, wakeScheduleProjectionService,
                eventStoreRepository, isPostgres(dataSource), sessionReadAccess, requesterAuthority,
                participantCapabilityService,
                workspaceDefaultPermissionSource == null
                        ? null : workspaceDefaultPermissionSource.getIfAvailable(),
                auditLogger);
    }

    /** Legacy/H2 constructor: no {@code DataSource} ⇒ the Java aggregation path (see BL-273). */
    public SessionParticipantService(SessionParticipantRepository participantRepository,
                                     SessionParticipantCursorRepository cursorRepository,
                                     SessionRepository sessionRepository,
                                     AgentPrincipalRepository agentPrincipalRepository,
                                     UserRepository userRepository,
                                     WorkspaceService workspaceService,
                                     GrantAuthorizationService grantAuthorizationService,
                com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService,
            EventStoreRepository eventStoreRepository,
            SessionReadAccess sessionReadAccess,
            RequesterAuthority requesterAuthority) {
        this(participantRepository, cursorRepository, sessionRepository, agentPrincipalRepository,
                userRepository, workspaceService, grantAuthorizationService, wakeScheduleProjectionService,
                eventStoreRepository, false, sessionReadAccess, requesterAuthority, null, null, null);
    }

    /** Package-private seam for focused policy tests; production uses the Spring constructor. */
    SessionParticipantService(SessionParticipantRepository participantRepository,
                              SessionParticipantCursorRepository cursorRepository,
                              SessionRepository sessionRepository,
                              AgentPrincipalRepository agentPrincipalRepository,
                              UserRepository userRepository,
                              WorkspaceService workspaceService,
                              GrantAuthorizationService grantAuthorizationService,
                              com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService,
                              EventStoreRepository eventStoreRepository,
                              SessionReadAccess sessionReadAccess,
                              RequesterAuthority requesterAuthority,
                              ParticipantCapabilityService participantCapabilityService,
                              WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource) {
        this(participantRepository, cursorRepository, sessionRepository, agentPrincipalRepository,
                userRepository, workspaceService, grantAuthorizationService,
                wakeScheduleProjectionService, eventStoreRepository, sessionReadAccess,
                requesterAuthority, participantCapabilityService, workspaceDefaultPermissionSource,
                null);
    }

    /** Package-private seam with audit wiring for task-1689 focused tests. */
    SessionParticipantService(SessionParticipantRepository participantRepository,
                              SessionParticipantCursorRepository cursorRepository,
                              SessionRepository sessionRepository,
                              AgentPrincipalRepository agentPrincipalRepository,
                              UserRepository userRepository,
                              WorkspaceService workspaceService,
                              GrantAuthorizationService grantAuthorizationService,
                              com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService,
                              EventStoreRepository eventStoreRepository,
                              SessionReadAccess sessionReadAccess,
                              RequesterAuthority requesterAuthority,
                              ParticipantCapabilityService participantCapabilityService,
                              WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource,
                              AuditLogger auditLogger) {
        this(participantRepository, cursorRepository, sessionRepository, agentPrincipalRepository,
                userRepository, workspaceService, grantAuthorizationService, wakeScheduleProjectionService,
                eventStoreRepository, false, sessionReadAccess, requesterAuthority,
                participantCapabilityService, workspaceDefaultPermissionSource, auditLogger);
    }

    private SessionParticipantService(SessionParticipantRepository participantRepository,
                                      SessionParticipantCursorRepository cursorRepository,
                                      SessionRepository sessionRepository,
                                      AgentPrincipalRepository agentPrincipalRepository,
                                      UserRepository userRepository,
                                      WorkspaceService workspaceService,
                                      GrantAuthorizationService grantAuthorizationService,
                com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService,
            EventStoreRepository eventStoreRepository, boolean sqlUnreadAggregation,
            SessionReadAccess sessionReadAccess, RequesterAuthority requesterAuthority,
            ParticipantCapabilityService participantCapabilityService,
            WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource,
            AuditLogger auditLogger) {
        this.wakeScheduleProjectionService = wakeScheduleProjectionService;
        this.eventStoreRepository = eventStoreRepository;
        this.participantRepository = participantRepository;
        this.cursorRepository = cursorRepository;
        this.sessionRepository = sessionRepository;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.userRepository = userRepository;
        this.workspaceService = workspaceService;
        this.grantAuthorizationService = grantAuthorizationService;
        this.sqlUnreadAggregation = sqlUnreadAggregation;
        this.sessionReadAccess = sessionReadAccess;
        this.requesterAuthority = requesterAuthority;
        this.participantCapabilityService = participantCapabilityService;
        this.workspaceDefaultPermissionSource = workspaceDefaultPermissionSource;
        this.auditLogger = auditLogger;
    }

    private static boolean isPostgres(javax.sql.DataSource dataSource) {
        if (dataSource == null) {
            return false;
        }
        try (java.sql.Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase(java.util.Locale.ROOT).contains("postgresql");
        } catch (java.sql.SQLException unreadable) {
            // A read-only optimisation must never fail the roster: fall back to the Java path.
            logger.warn("[LIFECYCLE] service=cp event=unread_aggregation_probe_failed reason={}",
                    unreadable.getClass().getSimpleName());
            return false;
        }
    }

    /** Test/diagnostic seam: is the roster aggregating unread mentions in PostgreSQL right now? */
    boolean usesSqlUnreadAggregation() {
        return sqlUnreadAggregation;
    }

    // ------------------------------------------------------------------ read

    @Transactional(readOnly = true)
    public ListView list(String actorId, String workspaceId, String sessionId) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        List<SessionParticipant> rows = participantRepository
                .findBySessionIdOrderByOrderIndexAsc(session.getId());
        Map<UUID, SessionParticipantCursor> cursors = new LinkedHashMap<>();
        if (!rows.isEmpty()) {
            cursorRepository.findByParticipantIdIn(rows.stream().map(SessionParticipant::getId).toList())
                    .forEach(cursor -> cursors.put(cursor.getParticipantId(), cursor));
        }
        Map<UUID, String> humanNames = humanDisplayNames(rows);
        Map<UUID, AgentPrincipal> agents = agentPrincipals(rows);
        // PLAN-0660 T5.2: unread is DERIVED once for the whole roster (one query + Java aggregation).
        Map<UUID, Integer> unread = derivedMentionCounts(session.getId(), cursorThresholds(cursors));
        List<ParticipantView> views = new ArrayList<>(rows.size());
        for (SessionParticipant row : rows) {
            views.add(toView(row, cursors.get(row.getId()), humanNames.get(row.getPrincipalId()),
                    isSelfOwned(row, actorId, session, agents),
                    unread.getOrDefault(row.getId(), 0), workspaceId));
        }
        // The three capability keys the UI gates its buttons on (never "click then 403").
        Map<String, Boolean> capabilities = new LinkedHashMap<>();
        capabilities.put(CAP_VIEW, true);
        capabilities.put(CAP_MANAGE, canManage(actorId, workspaceId, session));
        capabilities.put(CAP_MENTION, true);
        // D23-27 single truth: the block is true exactly when some row is selfOwned.
        capabilities.put(CAP_SPEAK_AS, views.stream().anyMatch(ParticipantView::selfOwned));
        return new ListView(views, capabilities);
    }

    // ------------------------------------------------------------------ write

    /**
     * PLAN-0660 T5.1: advance ONE human participant's read pointer — the only write the pointer
     * ever gets from a client.
     *
     * <p>Semantics frozen in `spec/session/user-channel.md` §2: <b>advance-only</b>
     * ({@code max(现值, 请求值)}), clamped to the session's current max sequence, and
     * <b>self-only</b> (HUMAN row whose {@code principal_id} is the caller). A candidate who is not
     * the row's own human gets {@code 403 CURSOR_SELF_ONLY}; the pointer never regresses and no
     * counter is written (unread is derived, §3).</p>
     */
    @Transactional
    public CursorView advanceCursor(String actorId, String workspaceId, String sessionId,
                                    String participantId, Long requestedSeq) {
        UUID sessionUuid = parseUuid(sessionId, "SESSION_NOT_FOUND");
        UUID participantUuid = parseUuid(participantId, "PARTICIPANT_NOT_FOUND");
        // D-1438 (task-48): the read cursor is session-scoped. A workspace-less (independent)
        // session has no workspace id to compare, so the old equality made its cursor unreachable
        // entirely. The workspace equality stays for workspace sessions (byte-identical); an
        // independent session is authorized through the single visibility primitive instead
        // (owner, or an enabled HUMAN participant) — the self-only check below still decides who
        // may advance the pointer.
        Session session = sessionRepository.findById(sessionUuid)
                .filter(found -> found.getWorkspaceId() == null
                        ? true
                        : found.getWorkspaceId().equals(workspaceId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND",
                        "Session not found"));
        if (session.getWorkspaceId() == null) {
            requireVisibleSession(actorId, null, sessionId);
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
        long clamped = Math.min(requested, lastEventSequence(session.getId()));
        SessionParticipantCursor cursor = cursorRepository.findById(participantUuid)
                .orElseGet(() -> new SessionParticipantCursor(participantUuid, 0L));
        long current = cursor.getLastReadEventSeq() == null ? 0L : cursor.getLastReadEventSeq();
        long next = Math.max(current, clamped);
        cursor.setLastReadEventSeq(next);
        SessionParticipantCursor saved = cursorRepository.save(cursor);
        long threshold = saved.getLastReadEventSeq() == null ? 0L : saved.getLastReadEventSeq();
        int unread = derivedMentionCounts(session.getId(), Map.of(participantUuid, threshold))
                .getOrDefault(participantUuid, 0);
        return new CursorView(saved.getLastReadEventSeq(), unread, saved.getUpdatedAt());
    }

    @Transactional
    public ParticipantView add(String actorId, String workspaceId, String sessionId, AddRequest request) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        requireManage(actorId, workspaceId, session);

        String kind = requireKind(request.principalKind());
        UUID principalId = parseUuid(request.principalId(), "PARTICIPANT_INVALID_PRINCIPAL");
        String role = request.role() == null || request.role().isBlank()
                ? SessionParticipant.ROLE_MEMBER : requireRole(request.role());
        if (SessionParticipant.ROLE_PRIMARY.equals(role)) {
            // D23-13: the PRIMARY is created with the session; a second one is never valid.
            throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_PRIMARY_EXISTS",
                    "The session already has a PRIMARY participant; PRIMARY is never added or transferred");
        }
        requirePrincipalExists(kind, principalId);
        requireDisplayNameNotReserved(kind, principalId);
        if (participantRepository.existsBySessionIdAndPrincipalKindAndPrincipalId(
                session.getId(), kind, principalId)) {
            throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_ALREADY_EXISTS",
                    "This principal is already a participant of the session");
        }
        String wake = request.wakePolicy() == null || request.wakePolicy().isBlank()
                ? SessionParticipant.WAKE_MENTION : requireWake(request.wakePolicy());
        tools.jackson.databind.JsonNode wakeConfig =
                requireValidWakeConfig(wake, request.wakeConfig());
        String respond = request.respondPolicy() == null || request.respondPolicy().isBlank()
                ? (SessionParticipant.ROLE_GUARD.equals(role)
                        ? SessionParticipant.RESPOND_MUTED : SessionParticipant.RESPOND_WHEN_MENTIONED)
                : requireRespond(request.respondPolicy());
        int orderIndex = participantRepository.maxOrderIndex(session.getId()) + 10;

        SessionParticipant toSave = new SessionParticipant(
                session.getId(), kind, principalId, role, orderIndex, wake, respond);
        toSave.setWakeConfig(wakeConfig);
        toSave.setDeliveryDefaults(SessionParticipantDeliveryDefaults.normalize(request.deliveryDefaults()));
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                resolveBasePermissions(kind, principalId, workspaceId);
        if (request.sessionPermissionProvided()) {
            toSave.setSessionPermission(encodePermissions(
                    validateSessionPermission(request.sessionPermission(), base)));
        } else {
            toSave.setSessionPermission(defaultSessionPermission(
                    session, kind, principalId, base));
        }
        SessionParticipant saved = participantRepository.save(toSave);
        // R7: every participant gets a cursor; history counts as read (same rule as the V92 backfill).
        cursorRepository.save(new SessionParticipantCursor(saved.getId(),
                lastEventSequence(session.getId())));
        // PLAN-0624 M2/BL-448: 参与者加入后立即同步 SCHEDULE 投影（同一事务；非 SCHEDULE 为 no-op）。
        wakeScheduleProjectionService.syncParticipant(saved, session);
        return toView(saved, null, humanDisplayName(saved),
                isSelfOwned(saved, actorId, session, agentPrincipals(List.of(saved))), 0,
                workspaceId);
    }

    /** D23-13: the PRIMARY row's fixed position — the V92 backfill and every creation path agree. */
    private static final int PRIMARY_ORDER_INDEX = 10;

    /** task-1528: the OWNER row sits above every other member (order_index ascending). */
    private static final int OWNER_ORDER_INDEX = 1;

    /**
     * task-1528: the Session creator is the conversation's owner and a member of its roster.
     *
     * <p>Runs inside the session-creation transaction, before the default-roster seed, so the
     * duplicate check in those seeders already sees the owner row. Idempotent: an existing OWNER
     * (or a Human row for the same principal) is left untouched.</p>
     */
    @Transactional
    public void ensureOwnerParticipant(UUID sessionId, String ownerUserId) {
        if (sessionId == null || ownerUserId == null || ownerUserId.isBlank()) {
            return;
        }
        UUID owner = parseUuid(ownerUserId, "INVALID_SESSION_OWNER");
        if (participantRepository.existsBySessionIdAndRole(sessionId, SessionParticipant.ROLE_OWNER)
                || participantRepository.existsBySessionIdAndPrincipalKindAndPrincipalId(
                        sessionId, SessionParticipant.KIND_HUMAN, owner)) {
            return;
        }
        Session session = sessionRepository.findById(sessionId).orElse(null);
        SessionParticipant row = new SessionParticipant(
                sessionId, SessionParticipant.KIND_HUMAN, owner,
                SessionParticipant.ROLE_OWNER, OWNER_ORDER_INDEX,
                SessionParticipant.WAKE_MENTION, SessionParticipant.RESPOND_WHEN_MENTIONED);
        row.setSessionPermission(defaultSessionPermission(session, SessionParticipant.KIND_HUMAN,
                owner, resolveBasePermissions(SessionParticipant.KIND_HUMAN, owner,
                        session == null ? null : session.getWorkspaceId())));
        SessionParticipant saved = participantRepository.save(row);
        cursorRepository.save(new SessionParticipantCursor(saved.getId(), 0L));
    }

    /**
     * D23-13: keeps "a Session that has an Agent principal has exactly one PRIMARY participant" true
     * on every path that establishes the principal — Session creation and the later bind of a
     * principal-null placeholder.
     *
     * <p>Runs inside the caller's transaction on purpose: a Session without its PRIMARY (or a PRIMARY
     * without its cursor row) is the inconsistency this method exists to prevent. Idempotent: an
     * existing PRIMARY is left untouched, so create-then-bind cannot produce two.</p>
     *
     * <p>A principal-null Session (the 0614 placeholder) returns early — there is no conversation
     * principal yet, so inventing a PRIMARY would fake one. That emptiness is deliberate.</p>
     */
    @Transactional
    public void ensurePrimaryParticipant(UUID sessionId, String agentPrincipalId) {
        if (sessionId == null || agentPrincipalId == null || agentPrincipalId.isBlank()) {
            return;
        }
        if (participantRepository.existsBySessionIdAndRole(sessionId, SessionParticipant.ROLE_PRIMARY)) {
            return;
        }
        UUID principalId = parseUuid(agentPrincipalId, "INVALID_AGENT_PRINCIPAL");
        Session session = sessionRepository.findById(sessionId).orElse(null);
        SessionParticipant row = new SessionParticipant(
                sessionId, SessionParticipant.KIND_AGENT,
                principalId,
                SessionParticipant.ROLE_PRIMARY, PRIMARY_ORDER_INDEX,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        row.setSessionPermission(defaultSessionPermission(session, SessionParticipant.KIND_AGENT,
                principalId, resolveBasePermissions(SessionParticipant.KIND_AGENT, principalId,
                        session == null ? null : session.getWorkspaceId())));
        SessionParticipant saved = participantRepository.save(row);
        // R7: the PRIMARY reads from the beginning — the same rule the V92 backfill applies.
        cursorRepository.save(new SessionParticipantCursor(saved.getId(), 0L));
    }
    @Transactional
    public ParticipantView update(String actorId, String workspaceId, String sessionId,
                                  String participantId, UpdateRequest request) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        requireManage(actorId, workspaceId, session);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(parseUuid(participantId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantService::participantNotFound);

        if (request.role() != null && !request.role().isBlank()) {
            String role = requireRole(request.role());
            if (row.isOwner()) {
                // task-1528: the conversation owner is never downgraded or transferred.
                throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_OWNER_IMMUTABLE",
                        "The session owner cannot be changed or transferred");
            }
            if (row.isPrimary()) {
                // D23-13: PRIMARY is not transferable — a new conversation is the way to hand over.
                throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_PRIMARY_IMMUTABLE",
                        "The PRIMARY participant cannot be changed or transferred");
            }
            if (SessionParticipant.ROLE_PRIMARY.equals(role)) {
                throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_PRIMARY_EXISTS",
                        "The session already has a PRIMARY participant");
            }
            row.setRole(role);
        }
        if (request.wakePolicy() != null && !request.wakePolicy().isBlank()) {
            row.setWakePolicy(requireWake(request.wakePolicy()));
        }
        if (request.respondPolicy() != null && !request.respondPolicy().isBlank()) {
            row.setRespondPolicy(requireRespond(request.respondPolicy()));
        }
        if (request.deliveryDefaults() != null) {
            // Empty list is the explicit "clear" value; omitted (null) leaves the row untouched.
            row.setDeliveryDefaults(
                    SessionParticipantDeliveryDefaults.normalize(request.deliveryDefaults()));
        }
        boolean permissionChanged = request.sessionPermissionProvided();
        if (permissionChanged) {
            Set<GrantIntersectionEvaluator.PermissionAtom> base =
                    resolveBasePermissions(row.getPrincipalKind(), row.getPrincipalId(), workspaceId);
            row.setSessionPermission(request.sessionPermission() == null
                    ? null
                    : encodePermissions(validateSessionPermission(request.sessionPermission(), base)));
        }
        if (request.wakePolicy() != null && !request.wakePolicy().isBlank()) {
            String wake = requireWake(request.wakePolicy());
            // D24/CLI 语义：非 SCHEDULE ⇒ config 显式清空，绝不残留旧调度参数。
            row.setWakePolicy(wake);
            row.setWakeConfig(requireValidWakeConfig(wake, request.wakeConfig()));
        } else if (request.wakeConfig() != null) {
            // 策略未动、只改 config：按现有策略重新校验并落库（M2 投影联动随 syncParticipant 发生）。
            row.setWakeConfig(requireValidWakeConfig(row.getWakePolicy(), request.wakeConfig()));
        }
        if (request.disabled() != null) {
            if (row.isOwner() && Boolean.TRUE.equals(request.disabled())) {
                // task-1528: the owner can never be disabled (removal is disable under D23-26).
                throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_OWNER_IMMUTABLE",
                        "The session owner cannot be disabled");
            }
            if (row.isPrimary() && Boolean.TRUE.equals(request.disabled())) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_PRIMARY_IMMUTABLE",
                        "The PRIMARY participant cannot be disabled");
            }
            row.setDisabledAt(Boolean.TRUE.equals(request.disabled()) ? Instant.now() : null);
        }
        SessionParticipant saved = participantRepository.save(row);
        if (permissionChanged && auditLogger != null) {
            auditLogger.recordDurableChange(actorId, workspaceId,
                    "session_participant_permission_changed", "session_participant",
                    saved.getId().toString(),
                    "mode=" + (saved.getSessionPermission() == null ? "inherit" : "explicit"));
        }
        // BL-448: 策略/配置/禁用或角色变更后同步投影；syncParticipant 自身幂等（非 SCHEDULE 即取消）。
        wakeScheduleProjectionService.syncParticipant(saved, session);
        SessionParticipantCursor savedCursor = cursorRepository.findById(saved.getId()).orElse(null);
        long savedThreshold = savedCursor == null || savedCursor.getLastReadEventSeq() == null
                ? 0L : savedCursor.getLastReadEventSeq();
        return toView(saved, savedCursor, humanDisplayName(saved),
                isSelfOwned(saved, actorId, session, agentPrincipals(List.of(saved))),
                derivedMentionCounts(saved.getSessionId(), Map.of(saved.getId(), savedThreshold))
                        .getOrDefault(saved.getId(), 0), workspaceId);
    }

    @Transactional
    public void remove(String actorId, String workspaceId, String sessionId, String participantId) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        requireManage(actorId, workspaceId, session);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(parseUuid(participantId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantService::participantNotFound);
        if (row.isOwner()) {
            // task-1528: the owner is irreducible; a conversation always keeps its creator.
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_OWNER_IMMUTABLE",
                    "The session owner cannot be removed");
        }
        if (row.isPrimary()) {
            // D23-13: PRIMARY is unique and irreducible; removal needs a new session.
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_PRIMARY_IMMUTABLE",
                    "The PRIMARY participant cannot be removed");
        }
        // D23-26: "remove" is a soft disable. The row (and its cursor) stay so the UI can keep the
        // line with a "disabled" badge and the audit trail keeps "this person was in the
        // conversation". Hard deletion would silently drop the cursor history.
        if (row.getDisabledAt() == null) {
            row.setDisabledAt(Instant.now());
            participantRepository.save(row);
        }
        wakeScheduleProjectionService.cancelProjection(row);
        // Idempotent: a second DELETE on an already-disabled row is a no-op 204, never a 500.
    }

    // ------------------------------------------------------------------ D23-08

        /**
     * R1 (PLAN-0623): the principal this run answers as. An explicit participant wins (the caller
     * was already authorized by {@code authorizeAsParticipant}); otherwise the PRIMARY participant
     * answers for the conversation. null when the Session has neither — a legacy/placeholder run
     * keeps NULL, exactly like the V92 backfill which never invents a responder.
     */
    @Transactional(readOnly = true)
    public UUID responderPrincipalIdFor(UUID sessionId, String responderParticipantId) {
        Responder responder = responderFor(sessionId, responderParticipantId);
        return responder == null ? null : responder.principalId();
    }

    /**
     * PLAN-0623 M1b-②: the responder as a <b>single value object</b>.
     *
     * <p>Same resolution as {@link #responderPrincipalIdFor} (an explicit participant wins,
     * otherwise the PRIMARY; a session without either keeps {@code null}), but it also carries the
     * {@code principalKind}. Callers must derive <b>both</b> the run attribution
     * ({@code chat_runs.agent_principal_id}) and the run's capability from this one object — never
     * re-resolve either side on its own, otherwise "A's cap" can end up driving "B's" message.</p>
     */
    @Transactional(readOnly = true)
    public Responder responderFor(UUID sessionId, String responderParticipantId) {
        if (sessionId == null) {
            return null;
        }
        SessionParticipant row;
        if (responderParticipantId != null && !responderParticipantId.isBlank()) {
            row = participantRepository
                    .findByIdAndSessionId(parseUuid(responderParticipantId, "PARTICIPANT_NOT_FOUND"), sessionId)
                    .orElseThrow(SessionParticipantService::participantNotFound);
        } else {
            row = participantRepository.findBySessionIdOrderByOrderIndexAsc(sessionId).stream()
                    .filter(participant -> SessionParticipant.ROLE_PRIMARY.equals(participant.getRole()))
                    .findFirst()
                    .orElse(null);
        }
        return row == null ? null : new Responder(row.getId(), row.getPrincipalKind(),
                row.getPrincipalId());
    }

    /** The responder triple: participant, its kind, and the principal that actually answers. */
    public record Responder(UUID participantId, String principalKind, UUID principalId) {}

    /**
     * PLAN-0669 D2: the participant row for a (session, principal) pair — used by the single
     * assistant-write point to stamp durable message attribution. Empty when the pair has no row, so
     * the caller persists NULL instead of guessing a participant (an attribution that is wrong is
     * worse than an absent one).
     */
    @Transactional(readOnly = true)
    public Optional<UUID> participantIdForPrincipal(UUID sessionId, UUID principalId) {
        if (sessionId == null || principalId == null) {
            return Optional.empty();
        }
        return participantRepository.findFirstBySessionIdAndPrincipalId(sessionId, principalId)
                .map(SessionParticipant::getId);
    }

    /**
     * PLAN-0689 A2c: PRIMARY-principal lookup kept at the service layer so controllers never inject
     * a JPA repository (CpArchitectureTest's CONTROLLER_TO_REPOSITORY rule).
     */
    @Transactional(readOnly = true)
    public Optional<UUID> primaryPrincipalIdFor(UUID sessionId) {
        return participantRepository.primaryPrincipalId(sessionId);
    }

    /**
     * PLAN-0689 A2c: batched PRIMARY lookup for list views — one query for the page.
     */
    @Transactional(readOnly = true)
    public Map<UUID, UUID> primaryPrincipalIdsFor(Collection<UUID> sessionIds) {
        return participantRepository.primaryPrincipalIds(sessionIds);
    }

/**
     * Authorization for {@code POST /api/v1/chat} with {@code asParticipantId}.
     *
     * <p>Adds nothing to the run yet — writing {@code chat_runs.agent_principal_id} is M1b; this
     * method is the gate that must stay in front of it.</p>
     */
    @Transactional(readOnly = true)
    public SessionParticipant authorizeAsParticipant(String actorId, String workspaceId,
                                                     String sessionId, String asParticipantId) {
        return authorizeAsParticipantInTransaction(actorId, workspaceId, sessionId, asParticipantId);
    }

    /**
     * PLAN-0660 T2.1 (BL-238): the wake path needs the same D23-08 judgment as a <b>value</b>, not as
     * an exception. The catch sits INSIDE this transactional method, so a refusal can never mark the
     * caller's shared transaction rollback-only — that propagation is exactly what made
     * {@code WakeDispatchService.fire()} fail at commit time with
     * {@code UnexpectedRollbackException} and silently swallow the whole wake round.
     *
     * <p>One implementation: every check lives in {@link #authorizeAsParticipantInTransaction} and is
     * shared with {@link #authorizeAsParticipant}; only the failure shape differs (value vs throw).</p>
     */
    @Transactional(readOnly = true)
    public SpeakDecision judgeSpeakAs(String actorId, String workspaceId, String sessionId,
                                      String asParticipantId) {
        try {
            authorizeAsParticipantInTransaction(actorId, workspaceId, sessionId, asParticipantId);
            return SpeakDecision.permit();
        } catch (CpApiException denied) {
            return SpeakDecision.refused(denied.getCode());
        }
    }

    /** The wake path's refusal as a value; {@code code} is the same code the throwing path carries. */
    public record SpeakDecision(boolean allowed, String code) {
        static SpeakDecision permit() {
            return new SpeakDecision(true, null);
        }

        static SpeakDecision refused(String code) {
            return new SpeakDecision(false, code);
        }
    }

    /**
     * PLAN-0665 Q3: gate every explicit TO target ({@code toParticipantIds}) through the <b>same</b>
     * D23-08 judgment as {@code asParticipantId} — a fan-out selector must not become an
     * authorization bypass.
     *
     * <p>task-65 (D-1438 兑现②) splits the two questions this method used to conflate:</p>
     * <ul>
     *   <li><b>speak-as</b> — "may the caller act AS this participant?" stays in
     *       {@link #authorizeAsParticipant}, including the impersonation refusal for another human
     *       ({@code :599-604}). That is the {@code asParticipantId} question and it does not change.</li>
     *   <li><b>deliverability</b> — "may the caller hand this participant a notification?" is what a
     *       TO target actually asks. Its conditions are the ones CC observers have always used
     *       (roster membership + enabled): the target must be visible to the caller, must belong to
     *       THIS session, and must not be disabled. A human target is thereby legal, and an AGENT
     *       target no longer needs the caller to own it — the same rule CC already applies.</li>
     * </ul>
     *
     * <p>Concretely the old AGENT-only whitelist was <b>unreachable for the case it claimed to
     * block</b>: a human target other than the caller died earlier in the speak-as gate with
     * {@code 403 PARTICIPANT_CAP_DENIED}, so deleting the whitelist alone would have opened only
     * "TO yourself". The guard had to move to a delivery check, not disappear.</p>
     *
     * @return authorized rows in the caller's selection order (first-seen, already de-duplicated)
     */
    @Transactional(readOnly = true)
    public List<SessionParticipant> authorizeToTargets(String actorId, String workspaceId,
                                                       String sessionId, List<UUID> targetParticipantIds) {
        if (targetParticipantIds == null || targetParticipantIds.isEmpty()) {
            return List.of();
        }
        List<SessionParticipant> authorized = new ArrayList<>(targetParticipantIds.size());
        for (UUID target : targetParticipantIds) {
            authorized.add(authorizeDeliverableInTransaction(actorId, workspaceId, sessionId,
                    target.toString()));
        }
        return authorized;
    }

    /**
     * task-65: the TO target gate — <b>delivery</b> permission, deliberately NOT speak-as. A caller
     * who may read this Session may notify any of its enabled participants (that is exactly what CC
     * has always done); whether the caller could impersonate the target is a different question and
     * is answered only for {@code asParticipantId}.
     */
    private SessionParticipant authorizeDeliverableInTransaction(String actorId, String workspaceId,
                                                                 String sessionId, String targetId) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(parseUuid(targetId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantService::participantNotFound);
        if (row.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_DISABLED",
                    "This participant is disabled and cannot be a delivery target");
        }
        return row;
    }

    private SessionParticipant authorizeAsParticipantInTransaction(String actorId, String workspaceId,
                                                                   String sessionId,
                                                                   String asParticipantId) {
        Session session = requireVisibleSession(actorId, workspaceId, sessionId);
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(parseUuid(asParticipantId, "PARTICIPANT_NOT_FOUND"), session.getId())
                .orElseThrow(SessionParticipantService::participantNotFound);
        if (row.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_DISABLED",
                    "This participant is disabled and cannot send messages");
        }
        UUID actorUuid = parseUuid(actorId, "PARTICIPANT_CAP_DENIED");
        if (SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind())) {
            if (!actorUuid.equals(row.getPrincipalId())) {
                // D23-08: speaking as another human is impersonation, not delegation.
                throw capDenied();
            }
            return row;
        }
        // AGENT: the caller must own the conversation; a workspace administrator who merely added
        // the member may not speak for it.
        if (!actorId.equals(session.getUserId())) {
            throw capDenied();
        }
        AgentPrincipal principal = agentPrincipalRepository.findById(row.getPrincipalId())
                .orElseThrow(SessionParticipantService::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_DISABLED",
                    "The agent principal of this participant is disabled");
        }
        return row;
    }

    // ------------------------------------------------------------------ helpers

    private Session requireVisibleSession(String actorId, String workspaceId, String sessionId) {
        // PLAN-0668 D1/D2: same SessionReadAccess decision as the read faces; the roster face
        // keeps its shipped 403 SESSION_ACCESS_DENIED shape (error shape is frozen per face).
        SessionReadAccess.Resolved resolved = sessionReadAccess.resolve(actorId, workspaceId, sessionId);
        if (!resolved.access().rosterAllowed()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "SESSION_ACCESS_DENIED",
                    "Only the session owner or an invited participant may read the participant list");
        }
        return resolved.session();
    }

    /**
     * D24-12: "all" is the reserved @all token; no participant may claim it as a display name.
     * PLAN-0684 (B2): the HUMAN check reads the display source (username), so a user whose
     * username is "all" can never bypass the reserved @all token via a stale name field.
     */
    private void requireDisplayNameNotReserved(String kind, UUID principalId) {
        String displayName = null;
        if (SessionParticipant.KIND_AGENT.equals(kind)) {
            displayName = agentPrincipalRepository.findById(principalId)
                    .map(com.cc01cc.p.xihe.cp.entity.AgentPrincipal::getName).orElse(null);
        } else {
            displayName = userRepository.findById(principalId)
                    .map(com.cc01cc.p.xihe.cp.entity.User::getUsername).orElse(null);
        }
        if (com.cc01cc.p.xihe.cp.chat.MentionParser.isReservedDisplayName(displayName)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_RESERVED_DISPLAY_NAME",
                    "The display name 'all' is reserved for @all");
        }
    }

    /**
     * task-29 / D-1890 M1: the display name of a participant row's principal — AGENT →
     * {@code agent_principals.name}, HUMAN → the user's display name. Same sources as the roster
     * view, so a wake prompt that names its addressee can never disagree with what the roster
     * shows. Null when the principal row is gone (such a wake is refused earlier anyway).
     */
    public String displayNameOf(SessionParticipant row) {
        if (row == null || row.getPrincipalId() == null) {
            return null;
        }
        if (SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())) {
            return agentPrincipalRepository.findById(row.getPrincipalId())
                    .map(com.cc01cc.p.xihe.cp.entity.AgentPrincipal::getName).orElse(null);
        }
        return userRepository.findById(row.getPrincipalId())
                .map(SessionParticipantService::displayNameOf).orElse(null);
    }

    private void requireManage(String actorId, String workspaceId, Session session) {
        if (!canManage(actorId, workspaceId, session)) {
            // PLAN-0651 T1.5 (proposal B): the participant-face denial joins the canonical
            // action_atom_denied stream; the face atom is MANAGE_WORKSPACE_AGENTS, and a subject
            // denied here holds it from no source (B4: atom layer only, never audit_logs).
            requesterAuthority.logActionAtomDenied(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                    uuidOrNull(actorId), uuidOrNull(workspaceId));
            throw new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_MANAGE_FORBIDDEN",
                    "Managing participants requires the session owner or MANAGE_WORKSPACE_AGENTS");
        }
    }

    /** uuid or {@code null} (logged as {@code -} in the deny stream); never throws. */
    private static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** AGENT participants of a page, fetched once — displayName, source and selfOwned all read it. */
    private Map<UUID, AgentPrincipal> agentPrincipals(List<SessionParticipant> rows) {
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

    /**
     * D23-27: can the caller send <b>as this row</b>? One predicate, two projections — the per-row
     * {@code selfOwned} flag and the block-level {@code speakAs} (true when any row is selfOwned), so
     * the two can never disagree.
     *
     * <p>Mirrors {@link #authorizeAsParticipant} exactly; that method stays the authority and this one
     * only predicts it: speaking is the conversation owner's right (a workspace administrator is
     * never allowed), a HUMAN may speak as themselves, and an AGENT may be spoken for by the
     * conversation owner when that agent is an active organization member.</p>
     */
    private boolean isSelfOwned(SessionParticipant row, String actorId, Session session,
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

    private boolean canManage(String actorId, String workspaceId, Session session) {
        // PLAN-0668 D1: one implementation (SessionReadAccess), no duplicate manager predicate.
        return sessionReadAccess.canManage(actorId, workspaceId, session);
    }

    private void requirePrincipalExists(String kind, UUID principalId) {
        if (SessionParticipant.KIND_HUMAN.equals(kind)) {
            if (!userRepository.existsById(principalId)) {
                throw principalNotFound();
            }
            return;
        }
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(SessionParticipantService::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_PRINCIPAL_DISABLED",
                    "A disabled agent principal cannot join a session");
        }
    }

    /**
     * The session's current max {@code context_events.sequence} — 0 for a session with no events.
     *
     * <p>PLAN-0660 T5.1: this is the clamp ceiling for the read cursor. It also keeps the V92 rule
     * ("a participant reads from the moment it joined") true on the runtime creation path, not just
     * in the migration backfill.</p>
     */
    private long lastEventSequence(UUID sessionId) {
        return eventStoreRepository.findTopBySessionIdOrderBySequenceDesc(sessionId.toString())
                .map(event -> event.getSequence() == null ? 0L : event.getSequence())
                .orElse(0L);
    }

    /**
     * PLAN-0660 T5.2 (BL-273): {@code participantId → unread mention count} for one session.
     *
     * <p>Unread is a <b>derived</b> value: notify rows whose {@code sequence} is past that
     * participant's pointer. It is deliberately not a stored counter (D66-07 / B-4,
     * `spec/session/user-channel.md` §3).</p>
     *
     * <p><b>Dialect-neutral on purpose (BL-273):</b> the events are fetched with a plain derived
     * query and the {@code payload} JSON is interpreted in Java. The first implementation pushed
     * {@code payload->>'outcome'} into native SQL — PostgreSQL-only syntax that H2
     * ({@code MODE=PostgreSQL}) rejects with {@code SQL 42000}, which broke the roster on the H2 lane
     * while the unit tests stayed green because the repository was mocked. The rule that came out of
     * it: <em>any new native SQL needs a test that really executes it on the test database's dialect</em>.</p>
     */
    private Map<UUID, Integer> derivedMentionCounts(UUID sessionId,
                                                    Map<UUID, Long> cursorSeqByParticipant) {
        if (cursorSeqByParticipant == null || cursorSeqByParticipant.isEmpty()) {
            return Map.of();
        }
        if (sqlUnreadAggregation) {
            // PLAN-0670 M2b (T2b.2): aggregate in PostgreSQL. The response is a handful of
            // (participantId, count) rows instead of every wake event of the session in Java.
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

    /**
     * Java fallback for the derived aggregate — kept for the H2 legacy unit lane (BL-273) and as the
     * parity reference for the PostgreSQL query. It loads every wake event of the session, so it must
     * not be the production path for long sessions (PLAN-0670 M2b measured ~74 MB heap at 20k events).
     */
    private Map<UUID, Integer> derivedMentionCountsInJava(UUID sessionId,
                                                         Map<UUID, Long> cursorSeqByParticipant) {
        List<ContextEvent> events = eventStoreRepository
                .findBySessionIdAndEventTypeOrderBySequenceAsc(sessionId.toString(), EVENT_WAKE_DISPATCH);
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

    /**
     * The {@code participantId} of a {@code wake_dispatch} row whose outcome is {@code notify}, or
     * {@code null} for every other row (other outcomes are not unread mentions).
     */
    private static String notifyTargetParticipant(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            JsonNode payload = PAYLOAD_READER.readTree(payloadJson);
            if (!"notify".equals(payload.path("outcome").asText())) {
                return null;
            }
            String participantId = payload.path("participantId").asText(null);
            return participantId == null || participantId.isBlank() ? null : participantId;
        } catch (tools.jackson.core.JacksonException malformed) {
            // A payload we cannot parse cannot be attributed to a participant — log it, never guess.
            logger.warn("[LIFECYCLE] service=cp event=wake_dispatch_payload_unparsable reason={}",
                    malformed.getClass().getSimpleName());
            return null;
        }
    }

    private static Map<UUID, Long> cursorThresholds(Map<UUID, SessionParticipantCursor> cursors) {
        Map<UUID, Long> thresholds = new LinkedHashMap<>();
        cursors.forEach((participantId, cursor) -> thresholds.put(participantId,
                cursor.getLastReadEventSeq() == null ? 0L : cursor.getLastReadEventSeq()));
        return thresholds;
    }

    private ParticipantView toView(SessionParticipant row, SessionParticipantCursor cursor,
                                     String humanDisplayName, boolean selfOwned, int unreadMentions,
                                     String workspaceId) {
        AgentPrincipal principal = SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())
                ? agentPrincipalRepository.findById(row.getPrincipalId()).orElse(null)
                : null;
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                resolveBasePermissions(row.getPrincipalKind(), row.getPrincipalId(),
                        workspaceId);
        Set<GrantIntersectionEvaluator.PermissionAtom> session = row.getSessionPermission() == null
                ? null : decodePermissions(row.getSessionPermission());
        Set<GrantIntersectionEvaluator.PermissionAtom> effective =
                intersectWithBase(session == null ? base : session, base);
        CursorView cursorView = cursor == null
                ? null
                : new CursorView(cursor.getLastReadEventSeq(), unreadMentions,
                        cursor.getUpdatedAt());
        return new ParticipantView(row.getId(), row.getPrincipalKind(), row.getPrincipalId(),
                row.getRole(), row.getOrderIndex(), row.getWakePolicy(), row.getRespondPolicy(),
                SessionParticipantDeliveryDefaults.viewOf(row.getDeliveryDefaults()),
                row.getCreatedAt(), row.getDisabledAt(),
                // displayName: AGENT → agent_principals.name; HUMAN → the user display name (a group chat
                // must never show a raw UUID as "who said this"). null only when it cannot be resolved.
                principal == null ? humanDisplayName : principal.getName(),
                principal == null ? null : principal.getDefaultModelProvider(),
                principal == null ? null : principal.getDefaultModelName(),
                principal == null ? null : sourceOf(principal),
                selfOwned, row.getWakeConfig(), cursorView,
                permissionViews(base), session == null ? null : permissionViews(session),
                permissionViews(effective));
    }

    /**
     * HUMAN rows: resolve the name in one batch so a long participant list does not do N+1 lookups.
     * Only HUMAN rows are looked up; AGENT display names come from agent_principals.
     */
    private Map<UUID, String> humanDisplayNames(List<SessionParticipant> rows) {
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

    private String humanDisplayName(SessionParticipant row) {
        if (!SessionParticipant.KIND_HUMAN.equals(row.getPrincipalKind()) || row.getPrincipalId() == null) {
            return null;
        }
        return userRepository.findById(row.getPrincipalId())
                .map(SessionParticipantService::displayNameOf)
                .orElse(null);
    }

    /**
     * PLAN-0684 (D-183): a human participant is shown by {@code username} — the v29 NameFormat
     * identity (users.username is NOT NULL and unique since V82). Returning null here means "the
     * user record is gone", which the UI renders as an unknown-user placeholder rather than a UUID.
     */
    static String displayNameOf(User user) {
        if (user == null) {
            return null;
        }
        String username = user.getUsername();
        return username != null && !username.isBlank() ? username : null;
    }

    /** An agent participant is an organization member, not a personal resource. */
    private static String sourceOf(AgentPrincipal principal) {
        return "organization";
    }

    private static String requireKind(String value) {
        if (value == null || !KINDS.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_KIND",
                    "principalKind must be HUMAN or AGENT");
        }
        return value;
    }

    private static String requireRole(String value) {
        if (!ROLES.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_ROLE",
                    "role must be PRIMARY, MEMBER or GUARD");
        }
        return value;
    }

    /**
     * PLAN-0624 task-74 (wire 补丁): SCHEDULE 必须带合法 wake_config——intervalSeconds 必填
     * 且 ≥60（对齐 M2 的 30s tick 与 V94 CHECK）；jitterSeconds/maxConcurrent 可选。
     * 非 SCHEDULE ⇒ config 必须为 null（显式清除语义，与 CLI 一致）；传了就是 400。
     */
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

    private static String requireWake(String value) {
        if (!WAKES.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_WAKE_POLICY",
                    "wakePolicy must be ALL_MESSAGES or MENTION");
        }
        return value;
    }

    private static String requireRespond(String value) {
        if (!RESPONDS.contains(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_INVALID_RESPOND_POLICY",
                    "respondPolicy must be ALWAYS, WHEN_MENTIONED, JUDGE or MUTED");
        }
        return value;
    }

    // ------------------------------------------------------- task-1688 permissions

    /**
     * The live base cap of the participant's principal. This delegates to the existing
     * HUMAN/AGENT resolver; it deliberately does not translate a role name into atoms here.
     */
    private Set<GrantIntersectionEvaluator.PermissionAtom> resolveBasePermissions(
            String principalKind, UUID principalId, String workspaceId) {
        if (participantCapabilityService == null || principalId == null
                || workspaceId == null || workspaceId.isBlank()) {
            return Set.of();
        }
        try {
            UUID workspaceUuid = UUID.fromString(workspaceId);
            JsonNode cap = participantCapabilityService.resolveParticipantCap(
                    new Responder(null, principalKind, principalId), workspaceUuid);
            return cap == null || !cap.isArray()
                    ? Set.of() : new GrantIntersectionEvaluator().parse(cap);
        } catch (RuntimeException unreadable) {
            // Permission reads fail closed. The roster itself remains readable; the UI can say
            // that the base is unavailable instead of rendering a guessed permission set.
            logger.warn("[POLICY] event=session_participant_base_unavailable participantId={}"
                            + " reason={}", principalId, unreadable.getClass().getSimpleName());
            return Set.of();
        }
    }

    /** A missing workspace default means the new row inherits the member's live base. */
    private String[] defaultSessionPermission(Session session, String principalKind,
                                              UUID principalId,
                                              Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        if (workspaceDefaultPermissionSource == null || session == null
                || session.getWorkspaceId() == null
                || session.getWorkspaceId().isBlank()) {
            return null;
        }
        JsonNode requested = workspaceDefaultPermissionSource.permissionsFor(
                session.getWorkspaceId(), principalKind, principalId);
        if (requested == null || !requested.isArray()) {
            return null;
        }
        try {
            Set<GrantIntersectionEvaluator.PermissionAtom> defaults =
                    new GrantIntersectionEvaluator().parse(requested);
            return encodePermissions(intersectWithBase(defaults, base));
        } catch (RuntimeException invalidDefault) {
            logger.warn("[POLICY] event=session_workspace_default_unavailable workspaceId={}"
                            + " reason={}", session.getWorkspaceId(),
                    invalidDefault.getClass().getSimpleName());
            return null;
        }
    }

    private Set<GrantIntersectionEvaluator.PermissionAtom> validateSessionPermission(
            List<PermissionAtomInput> requested,
            Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = new java.util.LinkedHashSet<>();
        if (requested == null) {
            return atoms;
        }
        for (PermissionAtomInput input : requested) {
            if (input == null || input.actionClass() == null || input.actionClass().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST,
                        "PARTICIPANT_INVALID_SESSION_PERMISSION",
                        "sessionPermission atoms require actionClass");
            }
            try {
                atoms.add(new GrantIntersectionEvaluator.PermissionAtom(
                        input.actionClass().trim(), input.resource()));
            } catch (IllegalArgumentException invalidAtom) {
                throw new CpApiException(HttpStatus.BAD_REQUEST,
                        "PARTICIPANT_INVALID_SESSION_PERMISSION",
                        "sessionPermission contains an invalid atom: " + input.actionClass(),
                        invalidAtom);
            }
        }
        List<String> exceeding = atoms.stream()
                .filter(atom -> !isCoveredBy(atom, base))
                .map(SessionParticipantService::atomLabel)
                .distinct().sorted().toList();
        if (!exceeding.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "PARTICIPANT_SESSION_PERMISSION_EXCEEDS_BASE",
                    "sessionPermission cannot exceed the participant's base permission")
                    .withExtra(Map.of("exceedingAtoms", exceeding));
        }
        return atoms;
    }

    private static Set<GrantIntersectionEvaluator.PermissionAtom> intersectWithBase(
            Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        if (candidate == null || candidate.isEmpty() || base == null || base.isEmpty()) {
            return Set.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> intersection =
                new java.util.LinkedHashSet<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : candidate) {
            if (isCoveredBy(atom, base)) {
                intersection.add(atom);
            }
        }
        return Set.copyOf(intersection);
    }

    private static boolean isCoveredBy(GrantIntersectionEvaluator.PermissionAtom candidate,
                                       Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        return base.stream().anyMatch(atom ->
                atom.actionClass().equals(candidate.actionClass())
                        && ToolFaceRegistry.resourceCovers(candidate.actionClass(),
                        atom.resource(), candidate.resource()));
    }

    private static String[] encodePermissions(
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        List<String> encoded = permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .map(atom -> {
                    ObjectNode node = PERMISSION_MAPPER.createObjectNode();
                    node.put("actionClass", atom.actionClass());
                    node.put("resource", atom.resource());
                    try {
                        return PERMISSION_MAPPER.writeValueAsString(node);
                    } catch (tools.jackson.core.JacksonException failure) {
                        throw new IllegalStateException("Unable to encode session permission", failure);
                    }
                })
                .toList();
        return encoded.toArray(String[]::new);
    }

    private static Set<GrantIntersectionEvaluator.PermissionAtom> decodePermissions(
            String[] encoded) {
        if (encoded == null) {
            return null;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = new java.util.LinkedHashSet<>();
        for (String value : encoded) {
            try {
                JsonNode node = PERMISSION_MAPPER.readTree(value);
                JsonNode action = node == null ? null : node.get("actionClass");
                JsonNode resource = node == null ? null : node.get("resource");
                if (action == null || !action.isTextual()
                        || (resource != null && !resource.isTextual())) {
                    throw new IllegalArgumentException("invalid stored permission atom");
                }
                atoms.add(new GrantIntersectionEvaluator.PermissionAtom(action.asText(),
                        resource == null ? "*" : resource.asText()));
            } catch (RuntimeException invalidAtom) {
                // Stored data is untrusted. A malformed row grants nothing rather than widening.
                logger.warn("[POLICY] event=session_participant_permission_unreadable reason={}",
                        invalidAtom.getClass().getSimpleName());
                return Set.of();
            }
        }
        return Set.copyOf(atoms);
    }

    private static List<PermissionAtomView> permissionViews(
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        return permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .map(atom -> new PermissionAtomView(atom.actionClass(), atom.resource()))
                .toList();
    }

    private static String atomLabel(GrantIntersectionEvaluator.PermissionAtom atom) {
        return atom.actionClass() + "@" + atom.resource();
    }

    /**
     * Runtime ceiling for one responder. {@code null} means the row inherits base and therefore
     * contributes no extra level; an explicit empty set denies every tool permission in the
     * session. A missing/invalid participant is an authorization failure, not an inherit.
     */
    @Transactional(readOnly = true)
    public Set<GrantIntersectionEvaluator.PermissionAtom> sessionPermissionCeiling(
            String sessionId, String participantId) {
        UUID sessionUuid = parseUuid(sessionId, "SESSION_NOT_FOUND");
        UUID participantUuid = parseUuid(participantId, "PARTICIPANT_NOT_FOUND");
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(participantUuid, sessionUuid)
                .orElseThrow(() -> new IllegalArgumentException("Responder participant not found"));
        return row.getSessionPermission() == null ? null : decodePermissions(row.getSessionPermission());
    }

    private static UUID parseUuid(String value, String code) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "A valid UUID is required");
        }
    }

    private static CpApiException participantNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_NOT_FOUND",
                "Session participant not found");
    }

    private static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_PRINCIPAL_NOT_FOUND",
                "The referenced principal does not exist");
    }

    private static CpApiException capDenied() {
        return new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_CAP_DENIED",
                "You may only send as a participant you are authorized for");
    }

    // ------------------------------------------------------------------ views

    public record AddRequest(String principalKind, String principalId, String role,
                             String wakePolicy, String respondPolicy,
                             java.util.Map<String, Object> wakeConfig,
                             List<String> deliveryDefaults,
                             boolean sessionPermissionProvided,
                             List<PermissionAtomInput> sessionPermission) {
        public AddRequest(String principalKind, String principalId, String role,
                          String wakePolicy, String respondPolicy,
                          java.util.Map<String, Object> wakeConfig,
                          List<String> deliveryDefaults) {
            this(principalKind, principalId, role, wakePolicy, respondPolicy, wakeConfig,
                    deliveryDefaults, false, null);
        }
    }

    public record UpdateRequest(String role, String wakePolicy, String respondPolicy,
                                Boolean disabled,
                                java.util.Map<String, Object> wakeConfig,
                                List<String> deliveryDefaults,
                                boolean sessionPermissionProvided,
                                List<PermissionAtomInput> sessionPermission) {
        public UpdateRequest(String role, String wakePolicy, String respondPolicy,
                             Boolean disabled,
                             java.util.Map<String, Object> wakeConfig,
                             List<String> deliveryDefaults) {
            this(role, wakePolicy, respondPolicy, disabled, wakeConfig, deliveryDefaults,
                    false, null);
        }
    }

    public record CursorView(Long lastReadEventSeq, Integer mentionCount, Instant updatedAt) {}

    public record ParticipantView(UUID participantId, String principalKind, UUID principalId,
                                  String role, Integer orderIndex, String wakePolicy,
                                  String respondPolicy, List<String> deliveryDefaults,
                                  Instant createdAt, Instant disabledAt,
                                  String displayName, String defaultModelProvider,
                                  String defaultModelName, String source, boolean selfOwned,
                                  tools.jackson.databind.JsonNode wakeConfig,
                                  CursorView readCursor,
                                  List<PermissionAtomView> basePermission,
                                  List<PermissionAtomView> sessionPermission,
                                  List<PermissionAtomView> effectivePermission) {
        /** Legacy test/host constructor: absent permission fields mean "not projected". */
        public ParticipantView(UUID participantId, String principalKind, UUID principalId,
                               String role, Integer orderIndex, String wakePolicy,
                               String respondPolicy, List<String> deliveryDefaults,
                               Instant createdAt, Instant disabledAt, String displayName,
                               String defaultModelProvider, String defaultModelName,
                               String source, boolean selfOwned,
                               tools.jackson.databind.JsonNode wakeConfig,
                               CursorView readCursor) {
            this(participantId, principalKind, principalId, role, orderIndex, wakePolicy,
                    respondPolicy, deliveryDefaults, createdAt, disabledAt, displayName,
                    defaultModelProvider, defaultModelName, source, selfOwned, wakeConfig,
                    readCursor, List.of(), null, List.of());
        }
    }

    public record ListView(List<ParticipantView> participants, Map<String, Boolean> capabilities) {}

    public record PermissionAtomInput(String actionClass, String resource) {}

    public record PermissionAtomView(String actionClass, String resource) {}

    /**
     * task-1689 seam. Implementations return the workspace default atom array or null when the
     * workspace has no configured default.
     */
    @FunctionalInterface
    public interface WorkspaceDefaultPermissionSource {
        JsonNode permissionsFor(String workspaceId, String principalKind, UUID principalId);
    }
}
