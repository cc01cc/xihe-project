package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class SessionParticipantService {
    public static final String CAP_VIEW = "view";
    public static final String CAP_MANAGE = "manage";
    public static final String CAP_MENTION = "mention";
    public static final String CAP_SPEAK_AS = "speakAs";
    static final Set<String> KINDS = Set.of(SessionParticipant.KIND_HUMAN,
            SessionParticipant.KIND_AGENT);
    static final Set<String> ROLES = Set.of(SessionParticipant.ROLE_MEMBER,
            SessionParticipant.ROLE_GUARD);
    static final Set<String> WAKES = Set.of(SessionParticipant.WAKE_ALL_MESSAGES,
            SessionParticipant.WAKE_MENTION, SessionParticipant.WAKE_SCHEDULE);
    static final Set<String> RESPONDS = Set.of(SessionParticipant.RESPOND_ALWAYS,
            SessionParticipant.RESPOND_WHEN_MENTIONED, SessionParticipant.RESPOND_JUDGE,
            SessionParticipant.RESPOND_MUTED);
    private final SessionParticipantRepository participantRepository;
    private final SessionParticipantCursorRepository cursorRepository;
    private final SessionRepository sessionRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final UserRepository userRepository;
    private final WorkspaceService workspaceService;
    private final GrantAuthorizationService grantAuthorizationService;
    private final SessionReadAccess sessionReadAccess;
    private final RequesterAuthority requesterAuthority;
    private final ParticipantCapabilityService participantCapabilityService;
    private final WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource;
    private final AuditLogger auditLogger;
    private final com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeScheduleProjectionService;
    private final EventStoreRepository eventStoreRepository;
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(SessionParticipantService.class);
    static final String EVENT_WAKE_DISPATCH = "wake_dispatch";
    static final tools.jackson.databind.ObjectReader PAYLOAD_READER =
            new tools.jackson.databind.ObjectMapper().reader();
    static final ObjectMapper PERMISSION_MAPPER = new ObjectMapper();
    private final boolean sqlUnreadAggregation;
    private SessionParticipantMutationSupport mutationSupport;
    private SessionParticipantAccessSupport accessSupport;
    private SessionParticipantPermissionSupport permissionSupport;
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
                eventStoreRepository, SessionParticipantMutationSupport.isPostgres(dataSource), sessionReadAccess, requesterAuthority,
                participantCapabilityService,
                workspaceDefaultPermissionSource == null
                        ? null : workspaceDefaultPermissionSource.getIfAvailable(),
                auditLogger);
    }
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
        this.permissionSupport = new SessionParticipantPermissionSupport(
                this,
                participantRepository,
                participantCapabilityService,
                workspaceDefaultPermissionSource);
        this.accessSupport = new SessionParticipantAccessSupport(
                this,
                participantRepository,
                agentPrincipalRepository,
                userRepository,
                sessionReadAccess,
                requesterAuthority,
                eventStoreRepository,
                sqlUnreadAggregation,
                permissionSupport);
        this.mutationSupport = new SessionParticipantMutationSupport(
                this,
                participantRepository,
                cursorRepository,
                sessionRepository,
                auditLogger,
                wakeScheduleProjectionService,
                sqlUnreadAggregation,
                accessSupport,
                permissionSupport);
        this.sessionReadAccess = sessionReadAccess;
        this.requesterAuthority = requesterAuthority;
        this.participantCapabilityService = participantCapabilityService;
        this.workspaceDefaultPermissionSource = workspaceDefaultPermissionSource;
        this.auditLogger = auditLogger;
    }
    boolean usesSqlUnreadAggregation() {
        return mutationSupport.usesSqlUnreadAggregation();
    }
    @Transactional(readOnly = true)
    public ListView list(String actorId, String workspaceId, String sessionId) {
        return mutationSupport.list(actorId, workspaceId, sessionId);
    }
    @Transactional
    public CursorView advanceCursor(String actorId, String workspaceId, String sessionId,
                                    String participantId, Long requestedSeq) {
        return mutationSupport.advanceCursor(actorId, workspaceId, sessionId, participantId, requestedSeq);
    }
    @Transactional
    public ParticipantView add(String actorId, String workspaceId, String sessionId, AddRequest request) {
        return mutationSupport.add(actorId, workspaceId, sessionId, request);
    }
    @Transactional
    public void ensureDefaultToParticipant(UUID sessionId, String agentPrincipalId) {
        mutationSupport.ensureDefaultToParticipant(sessionId, agentPrincipalId);
    }
    @Transactional
    public ParticipantView update(String actorId, String workspaceId, String sessionId,
                                  String participantId, UpdateRequest request) {
        return mutationSupport.update(actorId, workspaceId, sessionId, participantId, request);
    }
    @Transactional
    public void remove(String actorId, String workspaceId, String sessionId, String participantId) {
        mutationSupport.remove(actorId, workspaceId, sessionId, participantId);
    }
    @Transactional(readOnly = true)
    public UUID responderPrincipalIdFor(UUID sessionId, String responderParticipantId) {
        return accessSupport.responderPrincipalIdFor(sessionId, responderParticipantId);
    }
    @Transactional(readOnly = true)
    public Responder responderFor(UUID sessionId, String responderParticipantId) {
        return accessSupport.responderFor(sessionId, responderParticipantId);
    }
    @Transactional(readOnly = true)
    public List<Responder> defaultToResponders(UUID sessionId) {
        return accessSupport.defaultToResponders(sessionId);
    }
    @Transactional(readOnly = true)
    public List<UUID> defaultToParticipantIds(UUID sessionId) {
        return accessSupport.defaultToParticipantIds(sessionId);
    }
    @Transactional
    public void replaceDefaultTo(UUID sessionId, Collection<UUID> requested) {
        accessSupport.replaceDefaultTo(sessionId, requested);
    }
    public record Responder(UUID participantId, String principalKind, UUID principalId) {}
    @Transactional(readOnly = true)
    public Optional<UUID> participantIdForPrincipal(UUID sessionId, UUID principalId) {
        if (sessionId == null || principalId == null) {
            return Optional.empty();
        }
        return participantRepository.findFirstBySessionIdAndPrincipalId(sessionId, principalId)
                .map(SessionParticipant::getId);
    }
    @Transactional(readOnly = true)
    public Optional<UUID> defaultToPrincipalIdFor(UUID sessionId) {
        return participantRepository.defaultToPrincipalId(sessionId);
    }
    @Transactional(readOnly = true)
    public Map<UUID, UUID> defaultToPrincipalIdsFor(Collection<UUID> sessionIds) {
        return participantRepository.defaultToPrincipalIds(sessionIds);
    }
    @Transactional(readOnly = true)
    public SessionParticipant authorizeAsParticipant(String actorId, String workspaceId,
                                                     String sessionId, String asParticipantId) {
        return accessSupport.authorizeAsParticipantInTransaction(actorId, workspaceId, sessionId, asParticipantId);
    }
    @Transactional(readOnly = true)
    public SpeakDecision judgeSpeakAs(String actorId, String workspaceId, String sessionId,
                                      String asParticipantId) {
        try {
            accessSupport.authorizeAsParticipantInTransaction(actorId, workspaceId, sessionId, asParticipantId);
            return SpeakDecision.permit();
        } catch (CpApiException denied) {
            return SpeakDecision.refused(denied.getCode());
        }
    }
    public record SpeakDecision(boolean allowed, String code) {
        static SpeakDecision permit() {
            return new SpeakDecision(true, null);
        }
        static SpeakDecision refused(String code) {
            return new SpeakDecision(false, code);
        }
    }
    @Transactional(readOnly = true)
    public List<SessionParticipant> authorizeToTargets(String actorId, String workspaceId,
                                                       String sessionId, List<UUID> targetParticipantIds) {
        if (targetParticipantIds == null || targetParticipantIds.isEmpty()) {
            return List.of();
        }
        List<SessionParticipant> authorized = new ArrayList<>(targetParticipantIds.size());
        for (UUID target : targetParticipantIds) {
            authorized.add(accessSupport.authorizeDeliverableInTransaction(actorId, workspaceId, sessionId,
                    target.toString()));
        }
        return authorized;
    }
    public String displayNameOf(SessionParticipant row) {
        return accessSupport.displayNameOf(row);
    }
    static String displayNameOf(User user) {
        return SessionParticipantAccessSupport.displayNameOf(user);
    }
    static tools.jackson.databind.JsonNode requireValidWakeConfig(
            String wakePolicy, java.util.Map<String, Object> wakeConfig) {
        return SessionParticipantAccessSupport.requireValidWakeConfig(wakePolicy, wakeConfig);
    }
    @Transactional(readOnly = true)
    public Set<GrantIntersectionEvaluator.PermissionAtom> sessionPermissionCeiling(
            String sessionId, String participantId) {
        return permissionSupport.sessionPermissionCeiling(sessionId, participantId);
    }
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
    @FunctionalInterface
    public interface WorkspaceDefaultPermissionSource {
        JsonNode permissionsFor(String workspaceId, String principalKind, UUID principalId);
    }
}
