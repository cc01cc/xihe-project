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
import com.cc01cc.p.xihe.cp.chat.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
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
    private static final Logger logger = LoggerFactory.getLogger(SessionService.class);
    public static final String SCOPE_WORKSPACELESS = "workspaceless";
    @org.springframework.beans.factory.annotation.Autowired
    private ApiRequestTemplateService apiRequestTemplates;
    @org.springframework.beans.factory.annotation.Autowired
    private SessionProviderDefaults sessionProviderDefaults;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkingRootService workingRoots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cc01cc.p.xihe.cp.audit.AuditLogger workingRootAudit;
    private final SessionRepository sessionRepository;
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
        Session session = new Session(workspaceId, userId, normalizeTitle(title));
        session.setId(UUID.randomUUID());
        applyWorkingRootOverride(session, workspaceId, workingRootId, false);
        SessionProviderDefaults.Defaults defaults = null;
        if (agentPrincipalId != null && !agentPrincipalId.isBlank() && isBlank(providerConnectionId) && isBlank(modelProvider) && isBlank(modelName)) {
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
        if (!isBlank(providerConnectionId)) {
            try {
                bindProviderConnection(session, userId, workspaceId, providerConnectionId, modelProvider);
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
        if (isBlank(session.getProviderConnectionId()) && !isBlank(modelProvider)) {
            pinTemplateForUnboundProvider(session, userId, workspaceId, modelProvider, modelName);
        }
        bindApiTemplate(session, templateSelection);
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
        boolean hasConnection = !isBlank(session.getProviderConnectionId());
        boolean hasTemplate = session.getContextTemplateLayer() != null
                && session.getContextTemplateId() != null
                && session.getContextTemplateVersion() != null;
        if (hasConnection && hasTemplate) {
            return session;
        }
        if (hasConnection) {
            bindApiTemplate(session, null);
            return sessionRepository.save(session);
        }
        UUID primaryPrincipalId = sessionParticipantService.responderPrincipalIdFor(session.getId(), null);
        SessionProviderDefaults.Defaults defaults = sessionProviderDefaults.resolve(userId, workspaceId,
                primaryPrincipalId == null ? null : primaryPrincipalId.toString());
        session.setModelProvider(defaults.modelProvider());
        session.setModelName(defaults.modelName());
        bindProviderConnection(session, userId, workspaceId, defaults.providerConnectionId(),
                defaults.modelProvider());
        bindApiTemplate(session, null);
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
        Session child = new Session(workspaceId, userId, normalizeTitle("Fork of " + source.getTitle()));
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
        bindProviderConnection(child, userId, workspaceId,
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
        Session session = new Session(workspaceId, userId, normalizeTitle(title));
        session.setId(UUID.fromString(sessionId));
        session.setModelProvider(modelProvider);
        session.setModelName(modelName);
        bindProviderConnection(session, userId, workspaceId, providerConnectionId, modelProvider);
        bindApiTemplate(session, null);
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
        Session lockedSession = lockForDelete(sessionId, userId, workspaceId);
        if (lockedSession.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session is being deleted");
        }
        return lockedSession;
    }
    @Transactional
    public Session beginDeleteIntent(String sessionId, String userId, String workspaceId) {
        Session lockedSession = lockForDelete(sessionId, userId, workspaceId);
        if (lockedSession.getDeleteRequestedAt() == null) {
            lockedSession.setDeleteRequestedAt(Instant.now());
            sessionRepository.saveAndFlush(lockedSession);
        }
        return lockedSession;
    }
    private Session lockForDelete(String sessionId, String userId, String workspaceId) {
        boolean hasWorkspaceContext = workspaceId != null && !workspaceId.isBlank();
        if (hasWorkspaceContext) {
            requireWorkspace(userId, workspaceId);
        } else if (userId == null || userId.isBlank()) {
            throw CpApiException.workspaceContextRequired();
        }
        UUID sessionUuid = UUID.fromString(sessionId);
        dbLockTimeout.apply();
        Session lockedSession = sessionRepository.findByIdForUpdate(sessionUuid)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
        entityManager.refresh(lockedSession);
        boolean workspaceless = lockedSession.getWorkspaceId() == null;
        if (!workspaceless && !hasWorkspaceContext) {
            throw CpApiException.workspaceContextRequired();
        }
        if (lockedSession.isArchived()
                || !userId.equals(lockedSession.getUserId())
                || (!workspaceless && !workspaceId.equals(lockedSession.getWorkspaceId()))) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        if (forkRequestRepository.existsBySourceSessionIdAndState(
                lockedSession.getId(), SessionForkRequest.COPYING)) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_REQUEST_IN_PROGRESS",
                    "Session cannot be mutated while a fork snapshot is copying");
        }
        return lockedSession;
    }
    @Transactional
    public Session updateBinding(String sessionId, String userId, String workspaceId, String title,
                                 String provider, String model, String connectionId, Long revision,
                                 ContextTemplateService.TemplateSelection selection, boolean confirmed,
                                 boolean clearModelBinding) {
        return updateBinding(sessionId, userId, workspaceId, title, provider, model, connectionId,
                revision, selection, confirmed, clearModelBinding, null, false);
    }
    @Transactional
    public Session updateBinding(String sessionId, String userId, String workspaceId, String title,
                                 String provider, String model, String connectionId, Long revision,
                                 ContextTemplateService.TemplateSelection selection, boolean confirmed,
                                 boolean clearModelBinding, String workingRootId,
                                 boolean clearWorkingRoot) {
        Session session = lockCurrentForMutation(sessionId, userId, workspaceId);
        boolean binding = provider != null || model != null || connectionId != null || revision != null || selection != null;
        if (clearModelBinding && binding) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "clearModelBinding cannot be combined with model or template fields");
        }
        if (clearModelBinding) {
            session.setModelProvider(null);
            session.setModelName(null);
            session.setProviderConnectionId(null);
            session.setConnectionRevision(null);
            session.setContextTemplateLayer(null);
            session.setContextTemplateId(null);
            session.setContextTemplateVersion(null);
        }
        applyWorkingRootOverride(session, workspaceId, workingRootId, clearWorkingRoot);
        if (title != null) {
            if (title.isBlank()) {
                throw ApiRequestTemplateService.invalid("title must not be blank");
            }
            session.setTitle(title.trim());
        }
        if (binding) {
            if (provider == null || model == null || model.isBlank() || connectionId == null || revision == null) {
                throw ApiRequestTemplateService.invalid("Complete model/Connection/revision bundle is required");
            }
            ProviderConnection target = apiRequestTemplates.lockConnection(connectionId);
            apiRequestTemplates.requireVisible(target, userId, workspaceId);
            apiRequestTemplates.requireChat(target);
            if (target.getRevision() != revision) {
                throw ApiRequestTemplateService.conflict("STALE_PROVIDER_CONNECTION", "Connection revision changed");
            }
            if (session.getProviderConnectionId() != null && session.getContextTemplateId() != null) {
                var previous = apiRequestTemplates.pinnedTemplate(session);
                boolean different = previous != null && (!previous.path("apiTypeId").asText().equals(target.getApiTypeId())
                        || previous.path("apiTypeVersion").asInt() != target.getApiTypeVersion());
                if (different && (!confirmed || selection == null)) {
                    throw ApiRequestTemplateService.invalid("Different API Type requires confirmation and target template");
                }
            }
            session.setModelProvider(provider);
            session.setModelName(model);
            bindProviderConnection(session, userId, workspaceId, connectionId, provider);
            bindApiTemplate(session, selection);
        }
        return sessionRepository.save(session);
    }
    @Transactional(readOnly = true)
    public java.util.Optional<WorkingRootService.Effective> effectiveWorkingRoot(Session session) {
        if (workingRoots != null) {
            return workingRoots.effective(session);
        }
        return session == null || session.getWorkingRootId() == null
                ? java.util.Optional.empty()
                : java.util.Optional.of(new WorkingRootService.Effective(
                        session.getWorkingRootId(), WorkingRootService.SOURCE_SESSION_OVERRIDE));
    }
    private void applyWorkingRootOverride(Session session, String workspaceId, String workingRootId,
                                          boolean clearWorkingRoot) {
        if (clearWorkingRoot) {
            if (session.getWorkingRootId() != null) {
                session.setWorkingRootId(null);
                recordWorkingRootChange(session, null, true);
            }
            return;
        }
        if (workingRootId == null) {
            return;
        }
        if (workingRootId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKING_ROOT_INVALID",
                    "workingRootId must not be blank");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKING_ROOT_INVALID",
                    "An independent Session cannot have a working root");
        }
        if (workingRoots == null) {
            throw new IllegalStateException("WorkingRootService is unavailable");
        }
        WorkspaceRoot root = workingRoots.requireOverrideRoot(workspaceId, workingRootId);
        if (!root.getId().equals(session.getWorkingRootId())) {
            session.setWorkingRootId(root.getId());
            recordWorkingRootChange(session, root.getId(), false);
        }
    }
    private void recordWorkingRootChange(Session session, UUID rootId, boolean cleared) {
        if (workingRootAudit == null || session == null || session.getId() == null) {
            return;
        }
        try {
            workingRootAudit.recordDurableChange(session.getUserId(),
                    session.getWorkspaceId(), "session_working_root_changed", "session",
                    session.getId().toString(),
                    cleared ? "cleared=true" : "rootId=" + rootId);
        } catch (RuntimeException auditUnavailable) {
            logger.warn("[LIFECYCLE] service=cp event=session_working_root_audit_failed"
                            + " sessionId={} failureType={}", session.getId(),
                    auditUnavailable.getClass().getSimpleName());
        }
    }
    @Transactional
    public Session updateApiTemplate(String sessionId, String userId, String workspaceId,
                                     String layer, String templateId, int version, Long revision) {
        Session session = lockCurrentForMutation(sessionId, userId, workspaceId);
        if (revision == null) {
            throw ApiRequestTemplateService.invalid("connectionRevision is required");
        }
        return updateBinding(sessionId, userId, workspaceId, null, session.getModelProvider(), session.getModelName(),
                session.getProviderConnectionId(), revision,
                new ContextTemplateService.TemplateSelection(layer, templateId, version), true, false);
    }
    private void bindApiTemplate(Session session, ContextTemplateService.TemplateSelection selection) {
        if (session.getProviderConnectionId() == null) {
            if (selection != null) {
                throw ApiRequestTemplateService.invalid("Select a Connection before a template");
            }
            return;
        }
        ProviderConnection connection = providerConnectionService.requireUsableForOwner(session.getProviderConnectionId(),
                session.getUserId(), session.getWorkspaceId());
        apiRequestTemplates.requireChat(connection);
        apiRequestTemplates.requireModel(connection, session.getModelName());
        tools.jackson.databind.JsonNode ref = selection == null ? null :
                new tools.jackson.databind.ObjectMapper().createObjectNode().put("layer", selection.layer())
                        .put("templateId", selection.templateId()).put("version", selection.version());
        var snapshot = apiRequestTemplates.resolve(connection, session.getModelName(), UUID.fromString(session.getUserId()),
                session.getWorkspaceId() == null ? null : UUID.fromString(session.getWorkspaceId()), ref);
        session.setContextTemplateLayer(snapshot.path("layer").asText());
        session.setContextTemplateId(UUID.fromString(snapshot.path("templateId").asText()));
        session.setContextTemplateVersion(snapshot.path("version").asInt());
    }
    private void pinTemplateForUnboundProvider(Session session, String userId, String workspaceId,
                                               String provider, String modelName) {
        if (session.getContextTemplateId() != null) {
            return;
        }
        List<ProviderConnection> visible;
        try {
            visible = providerConnectionService.listVisibleEntities();
        } catch (RuntimeException unavailable) {
            logger.warn("[LIFECYCLE] service=cp event=session_template_pin_skipped reason=connection_lookup "
                    + "provider={} failureType={}", provider, unavailable.getClass().getSimpleName());
            return;
        }
        if (visible == null) {
            return;
        }
        List<ProviderConnection> candidates = visible.stream()
                .filter(ProviderConnection::isEnabled)
                .filter(connection -> provider.equals(connection.getProviderId()))
                .filter(connection -> ownsConnection(connection, userId, workspaceId))
                .toList();
        if (candidates.isEmpty()) {
            candidates = instanceConnections(provider);
        }
        if (candidates.isEmpty()) {
            return;
        }
        ProviderConnection first = candidates.getFirst();
        boolean oneApiType = candidates.stream().allMatch(connection ->
                first.getApiTypeId().equals(connection.getApiTypeId())
                        && first.getApiTypeVersion() == connection.getApiTypeVersion());
        if (!oneApiType) {
            logger.info("[LIFECYCLE] service=cp event=session_template_pin_skipped reason=ambiguous_api_type "
                    + "provider={} candidates={}", provider, candidates.size());
            return;
        }
        try {
            JsonNode snapshot = apiRequestTemplates.resolve(first, modelName,
                    UUID.fromString(userId),
                    workspaceId == null ? null : UUID.fromString(workspaceId), null);
            session.setContextTemplateLayer(snapshot.path("layer").asText());
            session.setContextTemplateId(UUID.fromString(snapshot.path("templateId").asText()));
            session.setContextTemplateVersion(snapshot.path("version").asInt());
            logger.info("[LIFECYCLE] service=cp event=session_template_pinned_without_binding "
                            + "provider={} connectionId={} layer={} templateSource={}",
                    provider, first.getId(), session.getContextTemplateLayer(),
                    snapshot.path("source").asText());
        } catch (CpApiException incompatible) {
            logger.warn("[LIFECYCLE] service=cp event=session_template_pin_skipped reason=api_type "
                            + "provider={} connectionId={} code={}",
                    provider, first.getId(), incompatible.getCode());
        }
    }
    private List<ProviderConnection> instanceConnections(String provider) {
        try {
            return entityManager.createQuery(
                            "select c from ProviderConnection c where c.enabled = true "
                                    + "and c.providerId = :provider and c.ownerType = :ownerType",
                            ProviderConnection.class)
                    .setParameter("provider", provider)
                    .setParameter("ownerType", ProviderConnection.OWNER_INSTANCE)
                    .getResultList();
        } catch (RuntimeException unavailable) {
            logger.warn("[LIFECYCLE] service=cp event=session_template_pin_skipped "
                            + "reason=instance_lookup provider={} failureType={}",
                    provider, unavailable.getClass().getSimpleName());
            return List.of();
        }
    }
    private static boolean ownsConnection(ProviderConnection connection, String userId, String workspaceId) {
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())) {
            return userId.equals(connection.getOwnerId());
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())) {
            return workspaceId != null && workspaceId.equals(connection.getOwnerId());
        }
        return ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType());
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
    private void bindProviderConnection(
            Session session,
            String userId,
            String workspaceId,
            String providerConnectionId,
            String requestedProvider) {
        if (providerConnectionId == null || providerConnectionId.isBlank()) {
            if (requestedProvider == null && session.getModelName() == null) {
                return;
            }
            var candidates = apiRequestTemplates.effectiveConnections(userId, workspaceId, requestedProvider);
            if (candidates.isEmpty()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_REQUIRED",
                        "No usable chat connection for provider '" + requestedProvider
                                + "'; configure a ready provider connection first");
            }
            if (candidates.size() > 1) {
                String available = candidates.stream()
                        .map(connection -> connection.getProviderId() + "/" + connection.getConnectionKey())
                        .limit(5)
                        .reduce((left, right) -> left + ", " + right)
                        .orElse("");
                throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_AMBIGUOUS",
                        "Multiple usable chat connections (" + candidates.size()
                                + "); pass providerConnectionId explicitly. Candidates: " + available);
            }
            providerConnectionId = candidates.getFirst().getId().toString();
        }
        ProviderConnection connection;
        try {
            apiRequestTemplates.lockConnection(providerConnectionId);
            connection = providerConnectionService.requireUsableForOwner(
                    providerConnectionId, userId, workspaceId);
            if (requestedProvider != null && !requestedProvider.isBlank()
                    && !connection.getProviderId().equals(requestedProvider.trim())) {
                throw new IllegalArgumentException("Provider connection does not match model provider");
            }
            boolean workspaceless = session.getWorkspaceId() == null;
            if ((!workspaceless && !java.util.Objects.equals(session.getWorkspaceId(), workspaceId))
                    || !session.getUserId().equals(userId)) {
                throw new IllegalArgumentException("Session ownership mismatch");
            }
        } catch (CpApiException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_UNAVAILABLE", e.getMessage());
        }
        if (session.getWorkspaceId() == null
                && ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_CONNECTION_FORBIDDEN",
                    "An independent session can only bind a user-level or instance-level connection");
        }
        session.setProviderConnectionId(connection.getId().toString());
        session.setConnectionRevision(connection.getRevision());
        if (session.getModelProvider() == null || session.getModelProvider().isBlank()) {
            session.setModelProvider(connection.getProviderId());
        }
    }
    @Transactional
    public void delete(String sessionId, String userId, String workspaceId) {
        Session lockedSession = lockForDelete(sessionId, userId, workspaceId);
        sessionBranchRepository.deleteAllBySessionId(sessionId);
        chatAttachmentService.deleteSessionAttachments(sessionId);
        messageRepository.clearRunReferencesToSession(sessionId);
        messageRepository.deleteBySessionId(sessionId);
        contextService.deleteSessionData(sessionId);
        mcpInvocationService.deleteSessionHistories(sessionId);
        grantDefaultService.deleteSessionAgentGrants(lockedSession.getId());
        sessionRepository.delete(lockedSession);
        sessionPolicyState.clear(sessionId);
    }
    @Transactional(readOnly = true)
    public com.cc01cc.p.xihe.cp.workspace.entity.Workspace requireBackendUsableWorkspace(String workspaceId) {
        com.cc01cc.p.xihe.cp.workspace.entity.Workspace workspace =
                workspaceService.requireActiveWorkspace(workspaceId);
        backendPolicy.requireOperationAllowed(workspace);
        return workspace;
    }
    public void requireWorkspace(String userId, String workspaceId) {
        if (userId == null || userId.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            throw CpApiException.workspaceContextRequired();
        }
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
    }
    private String normalizeTitle(String title) {
        return title == null || title.isBlank() ? "Untitled" : title.trim();
    }
}
