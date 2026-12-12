package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspacelessDefaultRoster;
import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.SessionProviderDefaults;
import com.cc01cc.p.xihe.cp.chat.WorkspaceSessionDefaultRoster;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkingRootService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

@Service
public class SessionService {
    private com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit sessionSnapshotAudit;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSessionSnapshotAudit(
            com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit audit) {
        this.sessionSnapshotAudit = audit;
    }
    static final Logger logger = LoggerFactory.getLogger(SessionService.class);
    public static final String SCOPE_WORKSPACELESS = "workspaceless";
    @org.springframework.beans.factory.annotation.Autowired
    ApiRequestTemplateService apiRequestTemplates;
    @org.springframework.beans.factory.annotation.Autowired
    private SessionProviderDefaults sessionProviderDefaults;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    WorkingRootService workingRoots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.cc01cc.p.xihe.cp.audit.AuditLogger workingRootAudit;
    private final SessionRepository sessionRepository;
    private SessionServiceSupport support;
    private final SessionParticipantService sessionParticipantService;
    private final SessionReadAccess sessionReadAccess;
    private final SessionForkRequestRepository forkRequestRepository;
    private final SessionBranchRepository sessionBranchRepository;
    private final MessageRepository messageRepository;
    private final WorkspaceService workspaceService;
    private final WorkspaceBackendPolicy backendPolicy;
    private final ChatAttachmentService chatAttachmentService;
    private final ProviderConnectionService providerConnectionService;
    private final SessionPolicyState sessionPolicyState;
    private final DbLockTimeout dbLockTimeout;
    private final AgentPrincipalService agentPrincipalService;
    private final EntityManager entityManager;
    private final ContextService contextService;
    private final McpInvocationService mcpInvocationService;
    private final GrantDefaultService grantDefaultService;
    private final WorkspacelessDefaultRoster workspacelessDefaultRoster;
    private final WorkspaceSessionDefaultRoster workspaceSessionDefaultRoster;
    private final MultiuserUsageService multiuserUsage;
    @org.springframework.beans.factory.annotation.Autowired
    private SessionConfigSnapshotService sessionConfigSnapshotService;
    public SessionService(SessionRepository sessionRepository,
                          SessionForkRequestRepository forkRequestRepository,
                          SessionBranchRepository sessionBranchRepository,
                          MessageRepository messageRepository,
                          WorkspaceService workspaceService,
                          ChatAttachmentService chatAttachmentService,
                          ProviderConnectionService providerConnectionService,
                          SessionPolicyState sessionPolicyState,
                          DbLockTimeout dbLockTimeout,
                          AgentPrincipalService agentPrincipalService,
                          EntityManager entityManager,
                          ContextService contextService,
                          McpInvocationService mcpInvocationService,
                          GrantDefaultService grantDefaultService,
                          WorkspaceBackendPolicy backendPolicy,
            SessionParticipantService sessionParticipantService,
            SessionReadAccess sessionReadAccess,
            WorkspacelessDefaultRoster workspacelessDefaultRoster,
            WorkspaceSessionDefaultRoster workspaceSessionDefaultRoster,
            MultiuserUsageService multiuserUsage) {
        this.sessionRepository = sessionRepository;
        this.support = new SessionServiceSupport(
                this,
                sessionRepository,
                forkRequestRepository,
                sessionBranchRepository,
                messageRepository,
                workspaceService,
                backendPolicy,
                chatAttachmentService,
                providerConnectionService,
                sessionPolicyState,
                dbLockTimeout,
                entityManager,
                contextService,
                mcpInvocationService,
                grantDefaultService);
        this.forkRequestRepository = forkRequestRepository;
        this.sessionBranchRepository = sessionBranchRepository;
        this.messageRepository = messageRepository;
        this.workspaceService = workspaceService;
        this.backendPolicy = backendPolicy;
        this.chatAttachmentService = chatAttachmentService;
        this.providerConnectionService = providerConnectionService;
        this.sessionPolicyState = sessionPolicyState;
        this.dbLockTimeout = dbLockTimeout;
        this.agentPrincipalService = agentPrincipalService;
        this.entityManager = entityManager;
        this.contextService = contextService;
        this.mcpInvocationService = mcpInvocationService;
        this.grantDefaultService = grantDefaultService;
        this.sessionParticipantService = sessionParticipantService;
        this.sessionReadAccess = sessionReadAccess;
        this.workspacelessDefaultRoster = workspacelessDefaultRoster;
        this.workspaceSessionDefaultRoster = workspaceSessionDefaultRoster;
        this.multiuserUsage = multiuserUsage;
    }
    @Transactional(readOnly = true)
    public List<Session> list(String userId, String workspaceId) {
        requireWorkspace(userId, workspaceId);
        return sessionRepository.findByWorkspaceIdAndUserIdAndArchivedFalseOrderByCreatedAtDesc(
                workspaceId, userId);
    }
    @Transactional(readOnly = true)
    public List<Session> listReadable(String userId, String workspaceId) {
        return listReadable(userId, workspaceId, null);
    }
    @Transactional(readOnly = true)
    public List<Session> listReadable(String userId, String workspaceId, String scope) {
        if (SCOPE_WORKSPACELESS.equals(scope)) {
            return listReadableWorkspaceless(userId);
        }
        requireWorkspace(userId, workspaceId);
        UUID actorId;
        try {
            actorId = UUID.fromString(userId);
        } catch (IllegalArgumentException malformedActor) {
            return List.of();
        }
        return sessionRepository.findReadableByWorkspaceIdAndActor(workspaceId, userId, actorId);
    }
    private List<Session> listReadableWorkspaceless(String userId) {
        if (userId == null || userId.isBlank()) {
            throw CpApiException.workspaceContextRequired();
        }
        UUID actorId;
        try {
            actorId = UUID.fromString(userId);
        } catch (IllegalArgumentException malformedActor) {
            return List.of();
        }
        return sessionRepository.findReadableWorkspacelessByActor(userId, actorId);
    }
    @Transactional
    public Session create(String userId, String workspaceId, String title,
                          String modelProvider, String modelName) {
        return create(userId, workspaceId, title, modelProvider, modelName, null);
    }
    @Transactional
    public Session create(String userId, String workspaceId, String title,
                          String modelProvider, String modelName,
                          String providerConnectionId) {
        requireWorkspace(userId, workspaceId);
        return createWithId(UUID.randomUUID().toString(), userId, workspaceId,
                title, modelProvider, modelName, providerConnectionId);
    }
    @Transactional(readOnly = true)
    public Session requireOwnedSession(String sessionId, String userId) {
        UUID id;
        try {
            id = UUID.fromString(sessionId);
        } catch (RuntimeException malformed) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        Session session = sessionRepository.findById(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND",
                        "Session not found"));
        if (userId == null || !userId.equals(session.getUserId()) || session.isArchived()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        return session;
    }
    @Transactional(readOnly = true)
    public Session requireOwnedWorkspaceLess(String sessionId, String userId) {
        Session session = requireOwnedSession(sessionId, userId);
        if (session.getWorkspaceId() != null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_CONTEXT_REQUIRED",
                    "This Session belongs to a workspace; send X-Workspace-Id");
        }
        return session;
    }
    @Transactional
    public Session createAgentSession(String userId, String workspaceId, String title,
                                      String modelProvider, String modelName,
                                      String providerConnectionId, String agentPrincipalId) {
        return createAgentSession(userId, workspaceId, title, modelProvider, modelName,
                providerConnectionId, agentPrincipalId, null);
    }
    @Transactional
    public Session createAgentSession(String userId, String workspaceId, String title,
                                      String modelProvider, String modelName,
                                      String providerConnectionId, String agentPrincipalId,
                                      ContextTemplateService.TemplateSelection templateSelection) {
        return createAgentSession(userId, workspaceId, title, modelProvider, modelName,
                providerConnectionId, agentPrincipalId, templateSelection, null);
    }
    @Transactional
    public Session createAgentSession(String userId, String workspaceId, String title,
                                      String modelProvider, String modelName,
                                      String providerConnectionId, String agentPrincipalId,
                                      ContextTemplateService.TemplateSelection templateSelection,
                                      String workingRootId) {
        if (workspaceId != null) {
            requireWorkspace(userId, workspaceId);
        }
        if (workspaceId != null && agentPrincipalId != null && !agentPrincipalId.isBlank()) {
            agentPrincipalService.requireActiveWorkspaceBinding(agentPrincipalId, workspaceId);
        }
        multiuserUsage.requireSessionCreateAllowed(UUID.fromString(userId));
        Session session = new Session(workspaceId, userId, support.normalizeTitle(title));
        session.setId(UUID.randomUUID());
        support.applyWorkingRootOverride(session, workspaceId, workingRootId, false);
        SessionProviderDefaults.Defaults defaults = null;
        if (agentPrincipalId != null && !agentPrincipalId.isBlank()
                && SessionServiceSupport.isBlank(providerConnectionId)
                && SessionServiceSupport.isBlank(modelProvider)
                && SessionServiceSupport.isBlank(modelName)) {
            try {
                defaults = sessionProviderDefaults.resolveOrNull(userId, workspaceId, agentPrincipalId);
            } catch (CpApiException deferredConfigFault) {
                logger.warn("[LIFECYCLE] service=cp event=session_provider_defaults_deferred "
                                + "agentPrincipalId={} code={} detail={}",
                        agentPrincipalId, deferredConfigFault.getCode(), deferredConfigFault.getMessage());
            }
            if (defaults != null) {
                modelProvider = defaults.modelProvider();
                modelName = defaults.modelName();
                providerConnectionId = defaults.providerConnectionId();
                logger.info("[LIFECYCLE] service=cp event=session_provider_defaults_applied "
                        + "agentPrincipalId={} source={} provider={} model={} connectionId={}",
                        agentPrincipalId, defaults.source(), modelProvider, modelName,
                        providerConnectionId);
            } else {
                logger.info("[LIFECYCLE] service=cp event=session_provider_defaults_unresolved "
                        + "agentPrincipalId={} state=unbound", agentPrincipalId);
            }
        }
        if (!SessionServiceSupport.isBlank(providerConnectionId)) {
            try {
                support.bindProviderConnection(session, userId, workspaceId, providerConnectionId, modelProvider);
                session.setModelProvider(modelProvider);
                session.setModelName(modelName);
            } catch (CpApiException explicitConnectionFailure) {
                if (defaults == null || !providerConnectionId.equals(defaults.providerConnectionId())) {
                    throw explicitConnectionFailure;
                }
                logger.warn("[LIFECYCLE] service=cp event=session_provider_defaults_bind_deferred "
                                + "agentPrincipalId={} connectionId={} code={}",
                        agentPrincipalId, providerConnectionId, explicitConnectionFailure.getCode());
                session.setModelProvider(null);
                session.setModelName(null);
                session.setProviderConnectionId(null);
                session.setConnectionRevision(null);
            }
        }
        if (SessionServiceSupport.isBlank(session.getProviderConnectionId()) && !SessionServiceSupport.isBlank(modelProvider)) {
            support.pinTemplateForUnboundProvider(session, userId, workspaceId, modelProvider, modelName);
        }
        support.bindApiTemplate(session, templateSelection);
        session.setConfigSnapshot(sessionConfigSnapshotService.compute(userId, workspaceId));
        Session saved = sessionRepository.save(session);
        if (workspaceId == null) {
            workspacelessDefaultRoster.seed(saved, userId);
        } else {
            workspaceSessionDefaultRoster.seed(saved, userId);
        }
        sessionParticipantService.ensureDefaultToParticipant(saved.getId(), agentPrincipalId);
        return saved;
    }
    @Transactional
    public Session rebindDefaultBinding(String sessionId, String userId, String workspaceId) {
        Session session = requireCurrent(sessionId, userId, workspaceId);
        boolean hasConnection = !SessionServiceSupport.isBlank(session.getProviderConnectionId());
        boolean hasTemplate = session.getContextTemplateLayer() != null
                && session.getContextTemplateId() != null
                && session.getContextTemplateVersion() != null;
        if (hasConnection && hasTemplate) {
            return session;
        }
        if (hasConnection) {
            support.bindApiTemplate(session, null);
            return sessionRepository.save(session);
        }
        UUID primaryPrincipalId = sessionParticipantService.responderPrincipalIdFor(session.getId(), null);
        SessionProviderDefaults.Defaults defaults = sessionProviderDefaults.resolve(userId, workspaceId,
                primaryPrincipalId == null ? null : primaryPrincipalId.toString());
        session.setModelProvider(defaults.modelProvider());
        session.setModelName(defaults.modelName());
        support.bindProviderConnection(session, userId, workspaceId, defaults.providerConnectionId(),
                defaults.modelProvider());
        support.bindApiTemplate(session, null);
        logger.info("[LIFECYCLE] service=cp event=session_provider_rebound sessionId={} source={}",
                sessionId, defaults.source());
        return sessionRepository.save(session);
    }
    @Transactional
    public Session createForkSession(String sourceSessionId, UUID childSessionId, String anchorRunId,
                                     String userId, String workspaceId) {
        Session source = requireCurrent(sourceSessionId, userId, workspaceId);
        UUID sourceDefaultToPrincipalId = sessionParticipantService
                .responderPrincipalIdFor(source.getId(), null);
        String agentPrincipalId = sourceDefaultToPrincipalId == null
                ? null : sourceDefaultToPrincipalId.toString();
        if (agentPrincipalId != null && !agentPrincipalId.isBlank()) {
            agentPrincipalService.requireActiveWorkspaceBinding(agentPrincipalId, workspaceId);
        }
        multiuserUsage.requireSessionCreateAllowed(UUID.fromString(userId));
        Session child = new Session(workspaceId, userId, support.normalizeTitle("Fork of " + source.getTitle()));
        child.setId(childSessionId);
        child.setModelProvider(source.getModelProvider());
        child.setModelName(source.getModelName());
        child.setApprovalMode(source.getApprovalMode());
        child.setContextTemplateLayer(source.getContextTemplateLayer());
        child.setContextTemplateId(source.getContextTemplateId());
        child.setContextTemplateVersion(source.getContextTemplateVersion());
        child.setKind(Session.KIND_FORK);
        child.setSpawnedFromSessionId(source.getId());
        child.setSpawnedFromRunId(UUID.fromString(anchorRunId));
        child.setSpawnedAt(Instant.now());
        child.setWorkingRootId(source.getWorkingRootId());
        support.bindProviderConnection(child, userId, workspaceId,
                source.getProviderConnectionId(), source.getModelProvider());
        child.setConfigSnapshot(sessionConfigSnapshotService
                .inheritVerbatim(source.getConfigSnapshot(), source.getId()));
        Session savedChild = sessionRepository.saveAndFlush(child);
        sessionParticipantService.ensureDefaultToParticipant(savedChild.getId(), agentPrincipalId);
        return savedChild;
    }
    @Transactional
    public Session createWithId(String sessionId, String userId, String workspaceId, String title,
                                String modelProvider, String modelName) {
        return createWithId(sessionId, userId, workspaceId, title, modelProvider, modelName, null);
    }
    @Transactional
    public Session createWithId(String sessionId, String userId, String workspaceId, String title,
                                String modelProvider, String modelName,
                                String providerConnectionId) {
        requireWorkspace(userId, workspaceId);
        if (sessionId == null || sessionId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sessionId is required");
        }
        if (sessionRepository.findById(UUID.fromString(sessionId)).isPresent()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_ALREADY_EXISTS", "Session already exists");
        }
        multiuserUsage.requireSessionCreateAllowed(UUID.fromString(userId));
        Session session = new Session(workspaceId, userId, support.normalizeTitle(title));
        session.setId(UUID.fromString(sessionId));
        session.setModelProvider(modelProvider);
        session.setModelName(modelName);
        support.bindProviderConnection(session, userId, workspaceId, providerConnectionId, modelProvider);
        support.bindApiTemplate(session, null);
        session.setConfigSnapshot(sessionConfigSnapshotService.compute(userId, workspaceId));
        Session saved = sessionRepository.save(session);
        return saved;
    }
    @Transactional(readOnly = true)
    public JsonNode readConfigSnapshot(String sessionId, String userId, String workspaceId) {
        Session session = sessionReadAccess.requireReadable(userId, workspaceId, sessionId);
        return sessionConfigSnapshotService.read(session.getConfigSnapshot());
    }
    @Transactional
    public Session updateIsolation(String sessionId, String isolation) {
        if (!Session.ISOLATION_SCOPED.equals(isolation)
                && !Session.ISOLATION_WORKSPACE.equals(isolation)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "isolation must be scoped or workspace");
        }
        UUID id;
        try {
            id = UUID.fromString(sessionId);
        } catch (IllegalArgumentException malformed) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        Session session = sessionRepository.findById(id)
                .filter(found -> !found.isArchived())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SESSION_NOT_FOUND", "Session not found"));
        session.setIsolationMode(isolation);
        return sessionRepository.save(session);
    }
    @Transactional(readOnly = true)
    public Session requireCurrent(String sessionId, String userId, String workspaceId) {
        return sessionReadAccess.requireOwned(userId, workspaceId, sessionId);
    }
    @Transactional(readOnly = true)
    public Session requireWorkspaceContext(String sessionId, String workspaceId) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SESSION_NOT_FOUND", "Session not found"));
        if (workspaceId == null || !workspaceId.equals(session.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        return session;
    }
    @Transactional(readOnly = true)
    public Session requireReadable(String sessionId, String userId, String workspaceId) {
        return sessionReadAccess.requireReadable(userId, workspaceId, sessionId);
    }
    @Transactional(readOnly = true)
    public Optional<String> findMcpSessionOwner(UUID sessionId, String workspaceId, String userId) {
        return sessionRepository.findById(sessionId)
                .filter(session -> !session.isArchived()
                        && workspaceId.equals(session.getWorkspaceId())
                        && (userId == null || userId.equals(session.getUserId())))
                .map(Session::getUserId);
    }
    @Transactional
    public Session lockCurrentForMutation(String sessionId, String userId, String workspaceId) {
        Session lockedSession = support.lockForDelete(sessionId, userId, workspaceId);
        if (lockedSession.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session is being deleted");
        }
        return lockedSession;
    }
    @Transactional
    public Session beginDeleteIntent(String sessionId, String userId, String workspaceId) {
        return support.beginDeleteIntent(sessionId, userId, workspaceId);
    }
    @Transactional
    public Session updateBinding(String sessionId, String userId, String workspaceId, String title,
                                 String provider, String model, String connectionId, Long revision,
                                 ContextTemplateService.TemplateSelection selection, boolean confirmed,
                                 boolean clearModelBinding) {
        return support.updateBinding(sessionId, userId, workspaceId, title, provider, model, connectionId, revision, selection, confirmed, clearModelBinding);
    }
    @Transactional
    public Session updateBinding(String sessionId, String userId, String workspaceId, String title,
                                 String provider, String model, String connectionId, Long revision,
                                 ContextTemplateService.TemplateSelection selection, boolean confirmed,
                                 boolean clearModelBinding, String workingRootId,
                                 boolean clearWorkingRoot) {
        return support.updateBinding(sessionId, userId, workspaceId, title, provider, model, connectionId, revision, selection, confirmed, clearModelBinding, workingRootId, clearWorkingRoot);
    }
    @Transactional(readOnly = true)
    public java.util.Optional<WorkingRootService.Effective> effectiveWorkingRoot(Session session) {
        return support.effectiveWorkingRoot(session);
    }
    @Transactional
    public Session updateApiTemplate(String sessionId, String userId, String workspaceId,
                                     String layer, String templateId, int version, Long revision) {
        return support.updateApiTemplate(sessionId, userId, workspaceId, layer, templateId, version, revision);
    }
    @Transactional
    public void delete(String sessionId, String userId, String workspaceId) {
        support.delete(sessionId, userId, workspaceId);
    }
    @Transactional(readOnly = true)
    public com.cc01cc.p.xihe.cp.workspace.entity.Workspace requireBackendUsableWorkspace(String workspaceId) {
        return support.requireBackendUsableWorkspace(workspaceId);
    }
    public void requireWorkspace(String userId, String workspaceId) {
        support.requireWorkspace(userId, workspaceId);
    }
}
