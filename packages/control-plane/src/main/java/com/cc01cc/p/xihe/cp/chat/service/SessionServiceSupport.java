package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.workspace.service.WorkingRootService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/** Extracted helpers. */
final class SessionServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(SessionService.class);
    private final SessionService owner;
    private final SessionRepository sessionRepository;
    private final SessionForkRequestRepository forkRequestRepository;
    private final SessionBranchRepository sessionBranchRepository;
    private final MessageRepository messageRepository;
    private final WorkspaceService workspaceService;
    private final WorkspaceBackendPolicy backendPolicy;
    private final ChatAttachmentService chatAttachmentService;
    private final ProviderConnectionService providerConnectionService;
    private final SessionPolicyState sessionPolicyState;
    private final DbLockTimeout dbLockTimeout;
    private final EntityManager entityManager;
    private final ContextService contextService;
    private final McpInvocationService mcpInvocationService;
    private final GrantDefaultService grantDefaultService;

    SessionServiceSupport(SessionService owner, SessionRepository sessionRepository,
                          SessionForkRequestRepository forkRequestRepository,
                          SessionBranchRepository sessionBranchRepository,
                          MessageRepository messageRepository, WorkspaceService workspaceService,
                          WorkspaceBackendPolicy backendPolicy, ChatAttachmentService chatAttachmentService,
                          ProviderConnectionService providerConnectionService,
                          SessionPolicyState sessionPolicyState, DbLockTimeout dbLockTimeout,
                          EntityManager entityManager, ContextService contextService,
                          McpInvocationService mcpInvocationService,
                          GrantDefaultService grantDefaultService) {
        this.owner = owner;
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
        this.entityManager = entityManager;
        this.contextService = contextService;
        this.mcpInvocationService = mcpInvocationService;
        this.grantDefaultService = grantDefaultService;
    }
    public Session beginDeleteIntent(String sessionId, String userId, String workspaceId) {
        Session lockedSession = lockForDelete(sessionId, userId, workspaceId);
        if (lockedSession.getDeleteRequestedAt() == null) {
            lockedSession.setDeleteRequestedAt(Instant.now());
            sessionRepository.saveAndFlush(lockedSession);
        }
        return lockedSession;
    }
    Session lockForDelete(String sessionId, String userId, String workspaceId) {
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
    public Session updateBinding(String sessionId, String userId, String workspaceId, String title,
                                 String provider, String model, String connectionId, Long revision,
                                 ContextTemplateService.TemplateSelection selection, boolean confirmed,
                                 boolean clearModelBinding) {
        return updateBinding(sessionId, userId, workspaceId, title, provider, model, connectionId,
                revision, selection, confirmed, clearModelBinding, null, false);
    }
    public Session updateBinding(String sessionId, String userId, String workspaceId, String title,
                                 String provider, String model, String connectionId, Long revision,
                                 ContextTemplateService.TemplateSelection selection, boolean confirmed,
                                 boolean clearModelBinding, String workingRootId,
                                 boolean clearWorkingRoot) {
        Session session = owner.lockCurrentForMutation(sessionId, userId, workspaceId);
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
            ProviderConnection target = owner.apiRequestTemplates.lockConnection(connectionId);
            owner.apiRequestTemplates.requireVisible(target, userId, workspaceId);
            owner.apiRequestTemplates.requireChat(target);
            if (target.getRevision() != revision) {
                throw ApiRequestTemplateService.conflict("STALE_PROVIDER_CONNECTION", "Connection revision changed");
            }
            if (session.getProviderConnectionId() != null && session.getContextTemplateId() != null) {
                var previous = owner.apiRequestTemplates.pinnedTemplate(session);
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
    public java.util.Optional<WorkingRootService.Effective> effectiveWorkingRoot(Session session) {
        if (owner.workingRoots != null) {
            return owner.workingRoots.effective(session);
        }
        return session == null || session.getWorkingRootId() == null
                ? java.util.Optional.empty()
                : java.util.Optional.of(new WorkingRootService.Effective(
                        session.getWorkingRootId(), WorkingRootService.SOURCE_SESSION_OVERRIDE));
    }
    void applyWorkingRootOverride(Session session, String workspaceId, String workingRootId,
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
        if (owner.workingRoots == null) {
            throw new IllegalStateException("WorkingRootService is unavailable");
        }
        WorkspaceRoot root = owner.workingRoots.requireOverrideRoot(workspaceId, workingRootId);
        if (!root.getId().equals(session.getWorkingRootId())) {
            session.setWorkingRootId(root.getId());
            recordWorkingRootChange(session, root.getId(), false);
        }
    }
    void recordWorkingRootChange(Session session, UUID rootId, boolean cleared) {
        if (owner.workingRootAudit == null || session == null || session.getId() == null) {
            return;
        }
        try {
            owner.workingRootAudit.recordDurableChange(session.getUserId(),
                    session.getWorkspaceId(), "session_working_root_changed", "session",
                    session.getId().toString(),
                    cleared ? "cleared=true" : "rootId=" + rootId);
        } catch (RuntimeException auditUnavailable) {
            SessionService.logger.warn("[LIFECYCLE] service=cp event=session_working_root_audit_failed"
                            + " sessionId={} failureType={}", session.getId(),
                    auditUnavailable.getClass().getSimpleName());
        }
    }
    public Session updateApiTemplate(String sessionId, String userId, String workspaceId,
                                     String layer, String templateId, int version, Long revision) {
        Session session = owner.lockCurrentForMutation(sessionId, userId, workspaceId);
        if (revision == null) {
            throw ApiRequestTemplateService.invalid("connectionRevision is required");
        }
        return updateBinding(sessionId, userId, workspaceId, null, session.getModelProvider(), session.getModelName(),
                session.getProviderConnectionId(), revision,
                new ContextTemplateService.TemplateSelection(layer, templateId, version), true, false);
    }
    void bindApiTemplate(Session session, ContextTemplateService.TemplateSelection selection) {
        if (session.getProviderConnectionId() == null) {
            if (selection != null) {
                throw ApiRequestTemplateService.invalid("Select a Connection before a template");
            }
            return;
        }
        ProviderConnection connection = providerConnectionService.requireUsableForOwner(session.getProviderConnectionId(),
                session.getUserId(), session.getWorkspaceId());
        owner.apiRequestTemplates.requireChat(connection);
        owner.apiRequestTemplates.requireModel(connection, session.getModelName());
        tools.jackson.databind.JsonNode ref = selection == null ? null :
                new tools.jackson.databind.ObjectMapper().createObjectNode().put("layer", selection.layer())
                        .put("templateId", selection.templateId()).put("version", selection.version());
        var snapshot = owner.apiRequestTemplates.resolve(connection, session.getModelName(), UUID.fromString(session.getUserId()),
                session.getWorkspaceId() == null ? null : UUID.fromString(session.getWorkspaceId()), ref);
        session.setContextTemplateLayer(snapshot.path("layer").asText());
        session.setContextTemplateId(UUID.fromString(snapshot.path("templateId").asText()));
        session.setContextTemplateVersion(snapshot.path("version").asInt());
    }
    void pinTemplateForUnboundProvider(Session session, String userId, String workspaceId,
                                               String provider, String modelName) {
        if (session.getContextTemplateId() != null) {
            return;
        }
        List<ProviderConnection> visible;
        try {
            visible = providerConnectionService.listVisibleEntities();
        } catch (RuntimeException unavailable) {
            SessionService.logger.warn("[LIFECYCLE] service=cp event=session_template_pin_skipped reason=connection_lookup "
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
            SessionService.logger.info("[LIFECYCLE] service=cp event=session_template_pin_skipped reason=ambiguous_api_type "
                    + "provider={} candidates={}", provider, candidates.size());
            return;
        }
        try {
            JsonNode snapshot = owner.apiRequestTemplates.resolve(first, modelName,
                    UUID.fromString(userId),
                    workspaceId == null ? null : UUID.fromString(workspaceId), null);
            session.setContextTemplateLayer(snapshot.path("layer").asText());
            session.setContextTemplateId(UUID.fromString(snapshot.path("templateId").asText()));
            session.setContextTemplateVersion(snapshot.path("version").asInt());
            SessionService.logger.info("[LIFECYCLE] service=cp event=session_template_pinned_without_binding "
                            + "provider={} connectionId={} layer={} templateSource={}",
                    provider, first.getId(), session.getContextTemplateLayer(),
                    snapshot.path("source").asText());
        } catch (CpApiException incompatible) {
            SessionService.logger.warn("[LIFECYCLE] service=cp event=session_template_pin_skipped reason=api_type "
                            + "provider={} connectionId={} code={}",
                    provider, first.getId(), incompatible.getCode());
        }
    }
    List<ProviderConnection> instanceConnections(String provider) {
        try {
            return entityManager.createQuery(
                            "select c from ProviderConnection c where c.enabled = true "
                                    + "and c.providerId = :provider and c.ownerType = :ownerType",
                            ProviderConnection.class)
                    .setParameter("provider", provider)
                    .setParameter("ownerType", ProviderConnection.OWNER_INSTANCE)
                    .getResultList();
        } catch (RuntimeException unavailable) {
            SessionService.logger.warn("[LIFECYCLE] service=cp event=session_template_pin_skipped "
                            + "reason=instance_lookup provider={} failureType={}",
                    provider, unavailable.getClass().getSimpleName());
            return List.of();
        }
    }
    static boolean ownsConnection(ProviderConnection connection, String userId, String workspaceId) {
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())) {
            return userId.equals(connection.getOwnerId());
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())) {
            return workspaceId != null && workspaceId.equals(connection.getOwnerId());
        }
        return ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType());
    }
    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
    void bindProviderConnection(
            Session session,
            String userId,
            String workspaceId,
            String providerConnectionId,
            String requestedProvider) {
        if (providerConnectionId == null || providerConnectionId.isBlank()) {
            if (requestedProvider == null && session.getModelName() == null) {
                return;
            }
            var candidates = owner.apiRequestTemplates.effectiveConnections(userId, workspaceId, requestedProvider);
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
            owner.apiRequestTemplates.lockConnection(providerConnectionId);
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
    String normalizeTitle(String title) {
        return title == null || title.isBlank() ? "Untitled" : title.trim();
    }
}
