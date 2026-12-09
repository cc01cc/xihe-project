package com.cc01cc.p.xihe.cp.service;

import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.chat.SessionAgentDefaults;
import com.cc01cc.p.xihe.cp.chat.SessionProviderDefaults;
import com.cc01cc.p.xihe.cp.chat.WorkspaceSessionDefaultRoster;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.service.workspace.WorkingRootService;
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
    /** task-542：冻结快照那一刻记一条会话级审计（fail-open，不进业务事务、失败不阻断会话）。 */
    private com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit sessionSnapshotAudit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSessionSnapshotAudit(
            com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit audit) {
        this.sessionSnapshotAudit = audit;
    }


    private static final Logger logger = LoggerFactory.getLogger(SessionService.class);

    /**
     * D-1236 (task-390): the only accepted value of the optional {@code scope} query parameter on
     * {@code GET /api/v1/sessions}. It selects the workspace-less ("独立会话") read face; any other
     * value is rejected by the controller with 400 INVALID_SCOPE.
     */
    public static final String SCOPE_WORKSPACELESS = "workspaceless";

    @org.springframework.beans.factory.annotation.Autowired
    private ApiRequestTemplateService apiRequestTemplates;

    @org.springframework.beans.factory.annotation.Autowired
    private SessionProviderDefaults sessionProviderDefaults;

    /** task-106 (field injection like {@link #sessionProviderDefaults}): default agent for new sessions. */
    @org.springframework.beans.factory.annotation.Autowired
    private SessionAgentDefaults sessionAgentDefaults;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkingRootService workingRoots;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cc01cc.p.xihe.cp.audit.AuditLogger workingRootAudit;

    private final SessionRepository sessionRepository;
    private final SessionParticipantService sessionParticipantService;
    /** PLAN-0668 D1: single visibility primitive shared with the roster guard. */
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
    // PLAN-0470 (decision #15): cross-domain Session cleanup goes through the
    // Context/MCP/Policy owner services inside this delete transaction — the
    // Session coordinator never injects their repositories.
    private final ContextService contextService;
    private final McpInvocationService mcpInvocationService;
    private final GrantDefaultService grantDefaultService;
    /** D-1438 (task-48): seeds the configured default roster into a workspace-less session. */
    private final WorkspacelessDefaultRoster workspacelessDefaultRoster;
    /** task-1477: snapshots the workspace default roster into a new workspace-bound session. */
    private final WorkspaceSessionDefaultRoster workspaceSessionDefaultRoster;
    /** MULTIUSER-001: hard active-session gate; {@code 0 = unlimited} keeps current behaviour. */
    private final MultiuserUsageService multiuserUsage;

    /** DEV-017 §3 / task-1520: computes and freezes the session configuration document. */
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

    /**
     * PLAN-0668 D1/D5 read-face list: owner ∨ invited enabled HUMAN participant. Managers stay out
     * (D1b), and this deliberately does not replace the owner-only {@link #list} used by nothing
     * else after the controller switch (kept for call-site stability in tests/clients).
     */
    @Transactional(readOnly = true)
    public List<Session> listReadable(String userId, String workspaceId) {
        return listReadable(userId, workspaceId, null);
    }

    /**
     * D-1236 (task-390): {@code scope=workspaceless} switches to the user-level workspace-less read
     * face, which needs no workspace context. The workspace hard gate stays on the no-scope path, so
     * the behaviour without the parameter is unchanged. Unknown scope values never reach here (the
     * controller answers 400 INVALID_SCOPE first).
     */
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

    /**
     * D-1236: workspace-less sessions readable by the caller. No workspace gate — these rows have
     * {@code workspace_id IS NULL} by definition (V145), so requiring a workspace would make the
     * read face unreachable for exactly the sessions it exists to list.
     */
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

    /**
     * PLAN-0647 D-47-05: resolve a Session by ROW ownership (id + user_id, archived excluded).
     * The caller decides what the row's workspace means; this method never reads TenantContext.
     */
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
            // No existence oracle for non-owners: the same 404 as a missing row.
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        return session;
    }

    /**
     * PLAN-0647 MVP (D-678/D-47-05): resolve a Session that lives outside any workspace.
     *
     * <p>A workspace Session answers 400 WORKSPACE_CONTEXT_REQUIRED instead of being adopted by
     * the interceptor's ThreadLocal fallback.</p>
     */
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

    /**
     * task-2088: an optional Session working-root override. {@code null} means "inherit the
     * Workspace default at each Run admission"; a non-null value must be an active root of the
     * Session's workspace.
     */
    @Transactional
    public Session createAgentSession(String userId, String workspaceId, String title,
                                      String modelProvider, String modelName,
                                      String providerConnectionId, String agentPrincipalId,
                                      ContextTemplateService.TemplateSelection templateSelection,
                                      String workingRootId) {
        // PLAN-0647 D-678: a workspace-less session has no workspace binding to check. The workspace
        // branch below stays byte-identical for every existing caller.
        if (workspaceId != null) {
            requireWorkspace(userId, workspaceId);
        }
        // task-106 (user ruling 2026-11-20 00:28, option A): a missing agent no longer fails outright.
        // Resolution order = the workspace default binding, then agent-config.defaultAgentPrincipalId
        // (workspace > workspace-default > user > instance). Every candidate is re-validated, so a stale
        // default is skipped; when nothing usable is left the 400 keeps its INVALID_REQUEST code and only
        // the text became actionable (no new error code, no CLI mock churn).
        if (agentPrincipalId == null || agentPrincipalId.isBlank()) {
            agentPrincipalId = sessionAgentDefaults.resolveOrNull(userId, workspaceId);
        }
        // D-686 (workspaceless) / task-1373: there is no per-Session cap column any more, so nothing is
        // stored here — but the active-binding gate the old `resolveCapFor` carried (D-49, fail-closed)
        // must stay, otherwise creating a Session with an agent principal whose binding was revoked
        // would start succeeding. `requireActiveWorkspaceBinding` is that gate without the cap payload.
        if (workspaceId != null && agentPrincipalId != null && !agentPrincipalId.isBlank()) {
            agentPrincipalService.requireActiveWorkspaceBinding(agentPrincipalId, workspaceId);
        }
        multiuserUsage.requireSessionCreateAllowed(UUID.fromString(userId));
        Session session = new Session(workspaceId, userId, normalizeTitle(title));
        session.setId(UUID.randomUUID());
        applyWorkingRootOverride(session, workspaceId, workingRootId, false);
        // Explicit values win. When the caller omits the binding bundle we still try the
        // agent-default -> effective-profile chain, but “nothing configured yet” is a legal
        // unbound Session. The target Agent's send/run admission is the only place that can
        // decide whether a model connection is required.
        SessionProviderDefaults.Defaults defaults = null;
        if (agentPrincipalId != null && !agentPrincipalId.isBlank() && isBlank(providerConnectionId) && isBlank(modelProvider) && isBlank(modelName)) {
            try {
                defaults = sessionProviderDefaults.resolveOrNull(userId, workspaceId, agentPrincipalId);
            } catch (CpApiException deferredConfigFault) {
                // A broken/deferred provider configuration must not prevent the durable Session
                // from existing. The failure resurfaces with the target Agent identity when that
                // Agent is actually asked to run.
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
        // task-2197: provider/model without a connection is not a binding. Leave the Session
        // unbound so the run-time chain (Agent intent → profile) decides, instead of pinning a
        // half-written bundle that admission would have to special-case.
        if (!isBlank(providerConnectionId)) {
            try {
                bindProviderConnection(session, userId, workspaceId, providerConnectionId, modelProvider);
                session.setModelProvider(modelProvider);
                session.setModelName(modelName);
            } catch (CpApiException explicitConnectionFailure) {
                if (defaults == null || !providerConnectionId.equals(defaults.providerConnectionId())) {
                    throw explicitConnectionFailure;
                }
                // A Connection discovered through the default profile may have gone stale between
                // resolution and locking. Keep the Session creatable and let the target Agent
                // surface the precise missing-connection reason on send.
                logger.warn("[LIFECYCLE] service=cp event=session_provider_defaults_bind_deferred "
                                + "agentPrincipalId={} connectionId={} code={}",
                        agentPrincipalId, providerConnectionId, explicitConnectionFailure.getCode());
                session.setModelProvider(null);
                session.setModelName(null);
                session.setProviderConnectionId(null);
                session.setConnectionRevision(null);
            }
        }
        // task-2209: a target may name (provider, model) before any usable connection exists
        // (UNVERIFIED / missing credential). The Session stays unbound — no fake connection — but
        // its request-template pin must still exist, otherwise admission answers the session-level
        // API_TYPE_REBIND_REQUIRED before the target ever gets a chance to report its own failure.
        // Pin only when the visible chat candidates agree on one API Type; an ambiguous library
        // must not guess a template.
        if (isBlank(session.getProviderConnectionId()) && !isBlank(modelProvider)) {
            pinTemplateForUnboundProvider(session, userId, workspaceId, modelProvider, modelName);
        }
        bindApiTemplate(session, templateSelection);
        // DEV-017 §3: freeze the merged configuration before the row is written.
        session.setConfigSnapshot(sessionConfigSnapshotService.compute(userId, workspaceId));
        Session saved = sessionRepository.save(session);
        // task-2197: an explicitly named Agent (or the configured default Agent) becomes the first
        // default TO target. It is an ordinary member row with the `to` delivery flag — no role.
        sessionParticipantService.ensureDefaultToParticipant(saved.getId(), agentPrincipalId);
        // D-1438 (task-48): an independent session has no workspace membership to derive people
        // from, so its default roster comes from the config chain (workspace-default > user >
        // instance). Rows are snapshotted here and are the single source of truth afterwards; a
        // stale principal is skipped with a WARN and never blocks the create.
        if (workspaceId == null) {
            workspacelessDefaultRoster.seed(saved, userId);
        } else {
            // task-1477: a workspace-bound session snapshots the same default roster, resolved with
            // this workspace and intersected with its current member/admission set. Rows are
            // independent after creation; workspace membership changes never rewrite this session.
            workspaceSessionDefaultRoster.seed(saved, userId);
        }
        return saved;
    }

    /**
     * 2026-11-04 P0（task-24）：老数据补救——把已存在的"裸会话"按默认绑定重绑。
     *
     * <p>幂等：已完整绑定 ⇒ 原样返回；只有连接、缺模板 ⇒ 只补模板快照；完全裸 ⇒ 按
     * {@link com.cc01cc.p.xihe.cp.chat.SessionProviderDefaults} 补齐 connection/model/template。</p>
     *
     * <p>刻意<b>不</b>放宽 {@code admissionSnapshot} 的 gate，也不改
     * {@code ChatSubmissionService} 用 session 行覆盖 body 的语义 —— 老会话必须被真正写回绑定，
     * 而不是让投递路径替它猜。</p>
     */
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
        // PLAN-0689 A6 (R4 / design §3-B): the provider default is keyed by the conversation's default
        // responder, which is the default-TO participant — the Session column is a copy that A7 drops.
        // An empty default TO (legacy/placeholder) keeps the previous NULL input: null means "no agent default",
        // so the chain falls through to the effective model-config profile and then fails closed with
        // PROVIDER_REQUIRED. It is not a fallback to another principal.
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
        // task-2197: a fork inherits the source's first default TO Agent when one exists. A Session
        // with an empty default TO set is a legal conversation, so the fork is legal too.
        UUID sourceDefaultToPrincipalId = sessionParticipantService
                .responderPrincipalIdFor(source.getId(), null);
        String agentPrincipalId = sourceDefaultToPrincipalId == null
                ? null : sourceDefaultToPrincipalId.toString();

        // task-1373: no per-Session cap column any more; keep the D-49 active-binding gate only.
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
        // DEV-017 §3: a fork copies the source's frozen document and never re-merges the upper
        // layers. It keeps each value's real source layer — a fork is the same owner continuing the
        // same conversation, not a subagent being narrowed.
        child.setConfigSnapshot(sessionConfigSnapshotService
                .inheritVerbatim(source.getConfigSnapshot(), source.getId()));
        Session savedChild = sessionRepository.saveAndFlush(child);
        // task-2197: a fork keeps the source's first default TO Agent, if any.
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

    /**
     * DEV-017 §3 / task-1520: the session read path returns the frozen column only. It never
     * re-resolves the config layers, so a later upper-layer change cannot rewrite this session.
     */
    @Transactional(readOnly = true)
    public JsonNode readConfigSnapshot(String sessionId, String userId, String workspaceId) {
        Session session = sessionReadAccess.requireReadable(userId, workspaceId, sessionId);
        return sessionConfigSnapshotService.read(session.getConfigSnapshot());
    }

    /**
     * task-1723 (D-1982): switch the Session's isolation mode. The row is re-read inside the
     * write transaction; the authorization decision happened in the controller's
     * {@code SessionConfigWriteGuard}. Only the next Run will freeze this value.
     */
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
        // PLAN-0668 D1: owner-only semantics preserved verbatim; the primitive lives in
        // SessionReadAccess so the read/roster guards cannot drift from it again.
        return sessionReadAccess.requireOwned(userId, workspaceId, sessionId);
    }

    /** task-1857: resolve one session only when it belongs to the requested workspace. */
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

    /**
     * PLAN-0668 D1/D1b read face: owner or invited enabled HUMAN participant. Managers are
     * deliberately excluded (they keep the existing roster read only); 404 otherwise.
     */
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

    /**
     * PLAN-0409 design #22: record the durable delete intent inside the same
     * short lock as the copying precheck. Commits before any cancellation /
     * job-close side effect runs lock-free, so a later fork claim is rejected
     * with SESSION_DELETING instead of racing the final delete transaction.
     * Re-entrant: a retry of Session DELETE resumes from here. No undo path.
     */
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
        // D-1247 (task-399): rename/delete of a workspace-less session must not depend on a
        // workspace context. A request that carries one keeps the original order (gate, then row
        // lock); without one the row decides — workspace rows still answer 409, independent rows
        // are judged by ownership alone.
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

    /**
     * task-2088: the PATCH surface may also set or clear the Session working-root override. The
     * change only affects subsequent Runs; an active Run keeps its frozen snapshot.
     */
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

    /**
     * The effective root projection for the Session read face. It never re-resolves for an active
     * Run; it only names the explicit override or the Workspace current default.
     */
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
        // PLAN-0647 D-678: a workspace-less session resolves the template chain user -> instance
        // (the workspace layer is skipped by the resolver when the id is null).
        var snapshot = apiRequestTemplates.resolve(connection, session.getModelName(), UUID.fromString(session.getUserId()),
                session.getWorkspaceId() == null ? null : UUID.fromString(session.getWorkspaceId()), ref);
        session.setContextTemplateLayer(snapshot.path("layer").asText());
        session.setContextTemplateId(UUID.fromString(snapshot.path("templateId").asText()));
        session.setContextTemplateVersion(snapshot.path("version").asInt());
    }

    /**
     * task-2209: pin the request template for an unbound Session whose target declares a model.
     *
     * <p>Only the template triple is pinned; the model/connection columns stay NULL so the row never
     * claims a binding it cannot execute. Non-ready connections are eligible because the API Type
     * (the template's only dependency here) is known before credentials are verified. If the visible
     * chat candidates disagree on API Type, nothing is pinned: a wrong template would be worse than
     * the admission refusal it tries to avoid.</p>
     */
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
            // Instance rows are shared with every consumer (the same last-resort rule
            // effectiveConnections follows) but listVisibleEntities only exposes them to the
            // instance admin. The template pin needs the API Type, not the admin role.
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
            // An embedding-only connection cannot provide a chat request template; leave the
            // Session unbound and let the target admission name the missing chat connection.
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

    /** Visible connection ownership: USER by caller, WORKSPACE by the Session's workspace, INSTANCE as shared. */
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
                // 2026-11-04 P0（task-24）：默认补齐解析不到可用连接 ⇒ 400 且原因可读。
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
            // PLAN-0505 I6/V10: take the same connection row lock as the delete
            // path so a concurrent connection delete cannot slip a dangling
            // session binding between its check and its delete.
            apiRequestTemplates.lockConnection(providerConnectionId);
            connection = providerConnectionService.requireUsableForOwner(
                    providerConnectionId, userId, workspaceId);
            if (requestedProvider != null && !requestedProvider.isBlank()
                    && !connection.getProviderId().equals(requestedProvider.trim())) {
                throw new IllegalArgumentException("Provider connection does not match model provider");
            }
            // task-418 (D-1247 residual): a workspace-less session belongs to its USER, so the
            // workspace-equality half does not apply to it — the caller's context is the server-side
            // ambient workspace (TenantContextInterceptor fallback), never the row's null column.
            // The user-equality half stays verbatim, and a workspace-bound row keeps BOTH halves
            // unchanged. Same shape as the task-399 fix in SessionReadAccess / lockForDelete; this is
            // the second, independent copy of that filter, reached by PATCH binding / api-template.
            boolean workspaceless = session.getWorkspaceId() == null;
            if ((!workspaceless && !java.util.Objects.equals(session.getWorkspaceId(), workspaceId))
                    || !session.getUserId().equals(userId)) {
                throw new IllegalArgumentException("Session ownership mismatch");
            }
        } catch (CpApiException e) {
            // task-425 A: CpApiException EXTENDS IllegalArgumentException, so the wrapper below would
            // otherwise re-code a deliberate refusal — measured: the creation path answered
            // 400 PROVIDER_CONNECTION_UNAVAILABLE for an unknown connection while PATCH answered
            // 404 PROVIDER_CONNECTION_NOT_FOUND for the very same input. Keep the domain code.
            throw e;
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_UNAVAILABLE", e.getMessage());
        }
        // task-418 / D-1256 ②: a workspace-less session belongs to its user and outlives any workspace
        // membership, so a WORKSPACE-scoped connection must not travel inside it (it would keep working
        // after the user leaves that workspace, and dangle if the workspace is deleted). USER and
        // INSTANCE connections stay bindable (D-922). Before this gate the same case was refused only
        // accidentally — SessionService#bindApiTemplate re-checks usability with the session's own null
        // workspace — and surfaced as a generic INVALID_REQUEST that told the user nothing.
        //
        // Deliberately OUTSIDE the wrapper above: CpApiException EXTENDS IllegalArgumentException, so a
        // problem code thrown inside that try is re-coded to PROVIDER_CONNECTION_UNAVAILABLE (measured
        // in this card's first run). That swallowing is task-425's family; this gate only keeps its own
        // code by standing outside it, and changes no other refusal's shape.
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
        // lockForDelete, not lockCurrentForMutation: the delete-intent marker set by
        // beginDeleteIntent is expected here (retry path) and must not self-reject.
        Session lockedSession = lockForDelete(sessionId, userId, workspaceId);

        // Branch rows first: child branches hold ON DELETE RESTRICT anchor FKs to
        // messages/chat_runs (V43), so message-first deletion 500s on any session
        // that owns a non-root branch (browser journey 2026-09-30 regression).
        // The bulk delete cascades branch-owned messages/runs/events/projections.
        sessionBranchRepository.deleteAllBySessionId(sessionId);

        // Delete metadata and context rows explicitly so this remains correct on old live schemas.
        chatAttachmentService.deleteSessionAttachments(sessionId);
        // Fork Message rows retain parent Run IDs only as nullable lineage; do not leave them dangling.
        messageRepository.clearRunReferencesToSession(sessionId);
        messageRepository.deleteBySessionId(sessionId);
        // PLAN-0470 (decision #15): Context/MCP/Policy rows are removed by their
        // owner services inside this same transaction — same order as before
        // (projections → events → MCP history → attempts → invocations → grants).
        contextService.deleteSessionData(sessionId);
        mcpInvocationService.deleteSessionHistories(sessionId);
        grantDefaultService.deleteSessionAgentGrants(lockedSession.getId());
        sessionRepository.delete(lockedSession);
        // T1.7: session mode, L4 rules and reuse fingerprints must not outlive the session.
        sessionPolicyState.clear(sessionId);
    }

    @Transactional(readOnly = true)
    /**
     * PLAN-0618 M1 (BL-178): chat and session creation must honour the same frozen-backend predicate as
     * file/exec/environment operations. Without this, a send on a docker workspace reaches the Runtime
     * and surfaces a raw transport error instead of the contract's {@code 503 BACKEND_DISABLED}.
     *
     * @return the workspace that passed the gate (callers that need the row can reuse it)
     */
    public com.cc01cc.p.xihe.cp.entity.Workspace requireBackendUsableWorkspace(String workspaceId) {
        com.cc01cc.p.xihe.cp.entity.Workspace workspace =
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

