package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;

@Service
public class WorkspaceService {

    private static final Logger logger = LoggerFactory.getLogger(WorkspaceService.class);

    /** Allowed sandbox security profiles for initial ExecutionSpec (PLAN-262 decision 10/13). */
    private static final java.util.Set<String> ALLOWED_PROFILES =
            java.util.Set.of("strict", "coding", "isolated");

    /** Allowed sandbox images (PLAN-262 decision 13: allowlist only). */
    private static final java.util.Set<String> ALLOWED_IMAGES =
            java.util.Set.of("xihe/workspace:latest");

    private static final String DEFAULT_IMAGE = "xihe/workspace:latest";
    private static final String DEFAULT_EXECUTION_MODE = "docker";
    /**
     * The Runtime's MXC probe has its own 3 s budget. A cold `wxc-exec --probe`
     * can exceed it once under load, so CP retries only that transient timeout;
     * a persistent failure or a missing executable is still returned unchanged.
     */
    private static final int DIRECT_ATTACH_PROBE_ATTEMPTS = 2;
    private static final String SANDBOX_PROBE_TIMEOUT_REASON =
            "SANDBOX_PROBE_FAILED: probe timed out";

    private final WorkspaceRepository workspaceRepository;
    /** task-575: workspace creation is audited once per creation, under this action name. */
    static final String AUDIT_WORKSPACE_CREATED = "workspace_created";

    /** task-575: resource type for the {@code workspace_created} row (matches {@code workspace_deleted}). */
    static final String RESOURCE_TYPE_WORKSPACE = "workspace";

    /** task-575: fail-open counter — audit writes dropped by {@link #writeCreatedAudit}. */
    private final java.util.concurrent.atomic.AtomicLong createdAuditFailures =
            new java.util.concurrent.atomic.AtomicLong();

    private final WorkspaceRootRepository workspaceRootRepository;
    private final WorkspaceMembershipService memberships;
    private final WorkspaceExecutionSpecService executionSpecService;
    private final RestTemplate restTemplate;
    private final String runtimeUrl;
    private final String serviceToken;
    private final JobStateService jobStateService;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final WorkspaceEventManager workspaceEventManager;
    private final AuditLogger auditLogger;
    private final AuthzContext authzContext;
    private final jakarta.persistence.EntityManager entityManager;
    /**
     * task-932 (D-1922 / 根源1): the default <b>set</b> a new workspace is born with lives in
     * {@code agent-runtime.defaultParticipants}, read through the same chain the session roster uses
     * ({@code workspace-default > user > instance}; the workspace layer cannot exist yet during its own
     * create). A set is <b>materialized</b>, never read through at decision time.
     */
    private final com.cc01cc.p.xihe.cp.config.ConfigService configService;
    /**
     * task-932: {@code AgentPrincipalService} depends on this service, so a plain constructor
     * parameter would cycle ({@code OAuthCredentialService} / {@code ApiRequestTemplateService} are the
     * precedent for the {@link org.springframework.beans.factory.ObjectProvider} shape).
     */
    private final org.springframework.beans.factory.ObjectProvider<AgentPrincipalService> agentPrincipals;
    /** task-932: the "already materialized here?" probe, so a re-run never overwrites a local row. */
    private final com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository workspaceAgents;
    /** task-932: see {@link #scheduleDefaultAgentMaterialization} — REQUIRES_NEW is mandatory there. */
    private final org.springframework.transaction.support.TransactionTemplate defaultBindingTransaction;

    /** PLAN-0641 T2.3/T2.4: evict the nested-repos TTL cache when roots change. */
    @org.springframework.beans.factory.annotation.Autowired
    private WorkspaceNestedReposCache nestedReposCache;

    /** PLAN-0641 T7.5 (BL-260): CP→Runtime direct_attach 注册推送。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceClient runtimeWorkspaceClient;

    public WorkspaceService(WorkspaceRepository workspaceRepository,
                            WorkspaceRootRepository workspaceRootRepository,
                            WorkspaceMembershipService memberships,
                            WorkspaceExecutionSpecService executionSpecService,
                            @Qualifier("runtimeCleanupRestTemplate") RestTemplate restTemplate,
                            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
                            @Value("${cp.agent-api-token:dev-token-not-secure}") String serviceToken,
                            JobStateService jobStateService,
                            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                            WorkspaceEventManager workspaceEventManager,
                            AuditLogger auditLogger,
                            AuthzContext authzContext,
                            jakarta.persistence.EntityManager entityManager,
                            com.cc01cc.p.xihe.cp.config.ConfigService configService,
                            org.springframework.beans.factory.ObjectProvider<AgentPrincipalService> agentPrincipals,
                            com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository workspaceAgents,
                            org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.workspaceRepository = workspaceRepository;
        this.workspaceRootRepository = workspaceRootRepository;
        this.memberships = memberships;
        this.executionSpecService = executionSpecService;
        this.restTemplate = restTemplate;
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
        this.jobStateService = jobStateService;
        this.objectMapper = objectMapper;
        this.workspaceEventManager = workspaceEventManager;
        this.auditLogger = auditLogger;
        this.authzContext = authzContext;
        this.entityManager = entityManager;
        this.configService = configService;
        this.agentPrincipals = agentPrincipals;
        this.workspaceAgents = workspaceAgents;
        // task-932: the materialization runs in an afterCommit callback, where the outer transaction is
        // already committed but its resources are still bound to the thread. REQUIRED would "join" that
        // finished transaction and fail exactly like the ChatRunRepository lease writes did
        // (Hibernate: "no transaction is in progress"). REQUIRES_NEW suspends them and opens a real one.
        this.defaultBindingTransaction =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        this.defaultBindingTransaction.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * PLAN-0614 (blank start, decision #3): the account's first active workspace, or empty.
     *
     * <p>This is <b>read-only</b>. The pre-0614 {@code getOrCreateDefaultWorkspace} created a
     * {@code managed_import + docker} "Default Workspace" on first use — a workspace nobody chose a
     * directory for, whose first chat could only fail while the docker backend is frozen (BL-171).
     * Since 0614 a fresh account starts empty and the user creates the first workspace explicitly
     * ({@code POST /api/v1/workspaces}), so all workspaces have an explicit creator (WS_OWNER).</p>
     *
     * <p>{@link #findCurrentWorkspace(String)} shares this implementation: the resolved "current"
     * workspace and the auth-response {@code workspaceId} must never disagree.</p>
     */
    @Transactional(readOnly = true)
    public Optional<Workspace> firstActiveWorkspace(String userId) {
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        try {
            return memberWorkspaces(UUID.fromString(userId)).stream().findFirst();
        } catch (IllegalArgumentException e) {
            // Non-UUID subjects (legacy service token / tests) have no membership by definition.
            return Optional.empty();
        }
    }

    /**
     * Creates a workspace with an explicit storage/execution selection. The
     * Runtime probe is deliberately completed before the row is persisted for
     * direct-attach, so an unavailable backend cannot create a misleading
     * ready-looking workspace.
     */
    @Transactional
    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            String executionMode, String idempotencyKey) {
        return createWorkspace(name, description, ownerId, profile, image,
                storageMode, hostPath, null, executionMode, idempotencyKey);
    }

    @Transactional
    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String executionMode, String idempotencyKey) {
        requireNonBlank(ownerId, "ownerId");
        String normalizedStorageMode = normalizeStorageMode(storageMode);
        String normalizedExecutionMode = normalizeExecutionMode(executionMode, normalizedStorageMode);

        // PLAN-0639 M1: roots[] and hostPath are mutually exclusive.
        boolean hasRoots = roots != null && !roots.isEmpty();
        boolean hasHostPath = hostPath != null && !hostPath.isBlank();
        if (hasRoots && hasHostPath) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "roots[] and hostPath are mutually exclusive");
        }

        List<WorkspaceRoot> validatedRoots;
        String normalizedHostPath;
        if (hasRoots) {
            // task-958 (R50/R54/R55): only windows-host can address every declared root.
            WorkspaceBackendPolicy.requireRootCountSupported(normalizedExecutionMode, roots.size());
            validatedRoots = normalizeRoots(roots, normalizedStorageMode);
            normalizedHostPath = validatedRoots.get(0).getHostPath();
        } else {
            normalizedHostPath = normalizeHostPath(hostPath, normalizedStorageMode);
            validatedRoots = List.of();
        }

        String normalizedProfile = normalizeProfileForExecution(profile, normalizedExecutionMode);
        String normalizedImage = normalizeImageForExecution(image, normalizedExecutionMode);
        String normalizedIdempotencyKey = normalizeIdempotencyKey(idempotencyKey);
        String requestHash = requestHash(name, description, normalizedProfile, normalizedImage,
                normalizedStorageMode, normalizedHostPath, normalizedExecutionMode);

        if (normalizedIdempotencyKey != null) {
            Optional<Workspace> existing = workspaceRepository
                    .findByCreateIdempotencyKeyAndDeletedAtIsNull(normalizedIdempotencyKey)
                    .filter(workspace -> memberships.isOwner(workspace.getId(),
                            UUID.fromString(ownerId)));
            if (existing.isPresent()) {
                if (!requestHash.equals(existing.get().getCreateRequestHash())) {
                    throw new CpApiException(
                            org.springframework.http.HttpStatus.CONFLICT,
                            "IDEMPOTENCY_KEY_REUSE",
                            "Idempotency-Key was already used with a different workspace request");
                }
                return existing.get();
            }
        }

        if ("direct_attach".equals(normalizedStorageMode)) {
            probeDirectAttach(normalizedStorageMode, normalizedHostPath, normalizedExecutionMode);
        }

        return createWorkspaceLocked(name, description, ownerId, normalizedProfile, normalizedImage,
                normalizedStorageMode, normalizedHostPath, validatedRoots, normalizedExecutionMode,
                normalizedIdempotencyKey, requestHash);
    }

    /** The interceptor and /workspaces/current view of {@link #firstActiveWorkspace}. */
    @Transactional(readOnly = true)
    public Optional<Workspace> findCurrentWorkspace(String userId) {
        return firstActiveWorkspace(userId);
    }

    @Transactional(readOnly = true)
    public Workspace getWorkspace(String id) {
        return requireActiveWorkspace(id);
    }

    @Transactional(readOnly = true)
    public List<Workspace> getWorkspacesByUser(String userId) {
        return memberWorkspaces(UUID.fromString(userId));
    }

    /**
     * PLAN-0608 (T1.4): number of active workspaces the user belongs to. Reuses
     * the same query the fallback resolution uses, so "is the fallback
     * unambiguous?" and "what would the fallback be?" can never disagree.
     */
    @Transactional(readOnly = true)
    public int countActiveMemberWorkspaces(String userId) {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        try {
            return memberWorkspaces(UUID.fromString(userId)).size();
        } catch (IllegalArgumentException e) {
            // Non-UUID subject (legacy service token / tests): treat as no workspace.
            return 0;
        }
    }

    /**
     * PLAN-0610 W3-3/W4b: the workspaces a subject belongs to = workspace-scope role bindings. This is
     * the single membership fact since V89 dropped {@code workspace_users}; a membership granted
     * through {@code PUT /api/v1/bindings} is visible immediately.
     */
    @Transactional(readOnly = true)
    private List<Workspace> memberWorkspaces(UUID userId) {
        return workspaceRepository.findActiveByMemberBinding(userId);
    }

    @Transactional(readOnly = true)
    public Workspace requireActiveWorkspace(String workspaceId) {
        return findActiveWorkspace(workspaceId)
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
    }

    @Transactional(readOnly = true)
    public Optional<Workspace> findActiveWorkspace(String workspaceId) {
        return workspaceRepository.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId));
    }

    @Transactional(readOnly = true)
    public Workspace requireAccessibleWorkspace(String workspaceId, String userId) {
        Workspace workspace = requireActiveWorkspace(workspaceId);
        if (userId == null
                || !memberships.isMember(UUID.fromString(workspaceId), UUID.fromString(userId))) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
        return workspace;
    }

    /**
     * PLAN-0559: request-context workspace access. Unlike
     * {@link #requireAccessibleWorkspace(String, String)} this hides existence
     * behind the same 403 the tenant header contract uses.
     */
    @Transactional(readOnly = true)
    public String requireContextWorkspace(String workspaceId, String userId) {
        String normalized = TenantContext.normalizeWorkspaceId(workspaceId);
        if (normalized == null || !isWorkspaceMember(normalized, userId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.FORBIDDEN,
                    "WORKSPACE_FORBIDDEN",
                    "Workspace access denied");
        }
        return normalized;
    }

    /**
     * PLAN-0610 W3-3: membership is one fact ({@link WorkspaceMembershipService} over
     * {@code grant_preset_bindings}); the tenant gate, D9 and the member API all read it here instead of
     * {@code workspace_users} (round-4 P2-5).
     */
    @Transactional(readOnly = true)
    public boolean isWorkspaceMember(String workspaceId, String userId) {
        if (userId == null) {
            return false;
        }
        UUID workspaceUuid = UUID.fromString(workspaceId);
        return workspaceRepository.findByIdAndDeletedAtIsNull(workspaceUuid).isPresent()
                && memberships.isMember(workspaceUuid, UUID.fromString(userId));
    }

    /**
     * PLAN-0470 #20: entry-layer access gate for the OAuth orchestration
     * entries. Preserves the pre-#20 semantics exactly: lookup ignores
     * deletedAt and either the workspace owner or any member passes; failures
     * keep the historical {@code workspace_not_found} /
     * {@code workspace_forbidden} codes that the OAuth entry maps to its
     * existing 400/401 responses. OAuth's credential service itself no longer
     * touches Workspace data.
     *
     * <p>W3-3: "owner" and "member" are the same fact now — the {@code WS_OWNER} /
     * {@code WS_EDITOR} / {@code WS_VIEWER} binding — so this is a single seam read; the legacy
     * {@code workspaces.owner_id} column is no longer consulted (V88 backfilled the binding from
     * it, V89 drops the column).</p>
     */
    @Transactional(readOnly = true)
    public void requireOwnerOrMemberAccess(String workspaceId, String userId) {
        Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId))
                .orElseThrow(() -> new IllegalArgumentException("workspace_not_found"));
        if (userId == null || !memberships.isMember(workspace.getId(), UUID.fromString(userId))) {
            throw new IllegalArgumentException("workspace_forbidden");
        }
    }

    /**
     * PLAN-0610 W4b: the {@code ownerId} the workspace wire view reports. The column is gone, so it
     * is derived from the earliest-granted {@code WS_OWNER} binding (the creator unless ownership was
     * handed over). {@code null} only for a workspace that somehow has no owner binding.
     */
    @Transactional(readOnly = true)
    public String ownerIdOf(UUID workspaceId) {
        return memberships.ownerOf(workspaceId).map(UUID::toString).orElse(null);
    }

    @Transactional(readOnly = true)
    public String resolveWorkspaceRole(String workspaceId, String userId) {
        if (userId == null) {
            return null;
        }
        return memberships.roleOf(UUID.fromString(workspaceId), UUID.fromString(userId))
                .map(WorkspaceRole::canonicalName)
                .orElse(null);
    }

    @Transactional
    public Workspace updateWorkspace(String workspaceId, String ownerId, String name, String description) {
        Workspace workspace = workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
        ensureOwner(workspace, ownerId);
        if (name != null) {
            requireNonBlank(name, "name");
            workspace.setName(name.trim());
        }
        if (description != null) {
            workspace.setDescription(description);
        }
        return workspaceRepository.save(workspace);
    }

    @Transactional
    public Workspace changeExecutionMode(String workspaceId, String actorId, boolean admin,
            String executionMode) {
        Workspace workspace = workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
        if (!admin && (actorId == null || !memberships.isOwner(workspace.getId(),
                UUID.fromString(actorId)))) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
        String normalizedMode = normalizeExecutionMode(executionMode, workspace.getStorageMode());
        if (normalizedMode.equals(workspace.getExecutionMode())) {
            return workspace;
        }
        if (jobStateService.hasRunningForWorkspace(workspaceId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "WORKSPACE_BUSY",
                    "Stop active jobs before changing execution mode");
        }
        if ("direct_attach".equals(workspace.getStorageMode())) {
            probeDirectAttach("direct_attach", workspace.getHostPath(), normalizedMode);
        }
        String previousMode = workspace.getExecutionMode();
        workspace.setExecutionMode(normalizedMode);
        String sandboxSpec = workspace.getSandboxSpec();
        if (sandboxSpec == null || sandboxSpec.isBlank()) {
            sandboxSpec = "{\"image\":\"" + DEFAULT_IMAGE + "\",\"profile\":\"coding\"}";
        }
        workspaceRepository.save(workspace);
        executionSpecService.createExecutionSpec(workspaceId, sandboxSpec,
                actorId == null ? "admin" : actorId, "execution-mode-change");
        auditLogger.recordDurableChange(actorId, workspaceId, "workspace_execution_mode_changed",
                "workspace", workspaceId,
                "actorType=" + (admin ? "admin" : "user") + " from=" + previousMode + " to=" + normalizedMode);
        return workspace;
    }

    /**
     * BL-174: logical delete is authorized by <b>capability</b>, not by ownership alone.
     *
     * <p>Two sufficient conditions (user decision 2026-11-01, "方案 A"; narrowed the same day):</p>
     * <ol>
     *   <li>the caller is the workspace's {@code WS_OWNER} (pre-BL-174 behaviour);</li>
     *   <li>the caller administers the workspace — {@code cap:workspace:admin} at instance scope or at
     *       this workspace's scope, or {@code cap:instance:admin}
     *       ({@link AuthzContext#canWorkspaceAdmin(UUID, UUID)}).</li>
     * </ol>
     *
     * <p>In practice this union is "holds {@code cap:workspace:admin} for this workspace": the
     * {@code WS_OWNER} role's atom set already contains {@code workspace:admin}. A role that needs to
     * delete a workspace is therefore given the <b>workspace administration capability</b> — never the
     * content {@code delete} atom.</p>
     *
     * <p><b>Why the content atom is not accepted (v2 narrowing):</b> {@code delete} is a content
     * operation atom (delete a file, delete a tool product). Accepting it here let every
     * {@code WS_EDITOR} member — whose atoms are read/write/delete/exec — delete the whole workspace,
     * which is a worse regression than the original defect. Workspace lifecycle is a
     * workspace-administration question, not a content question.</p>
     *
     * <p>Why: the pre-BL-174 gate was owner-only, so an instance super administrator (and any
     * operator holding only the admin capability) got 404 on a workspace whose sandbox had to be
     * cleaned up — the only remaining path was editing the database directly, which loses this API's
     * audit trail and the Runtime notification.</p>
     *
     * <p>Denial keeps the existing {@code 403 WORKSPACE_FORBIDDEN} contract (no new error code). The
     * audit row records {@code actor} / {@code owner} / {@code crossOwner} so a cross-owner
     * administrative delete is distinguishable from an owner's self-service delete. The delete itself
     * is unchanged: soft delete ({@code deleted_at}), WorkspaceStorage untouched, Runtime notification
     * after commit, best-effort.</p>
     */
    @Transactional
    public Workspace deleteWorkspace(String workspaceId, String actorId) {
        Workspace workspace = workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
        authorizeWorkspaceDelete(workspace, actorId);
        workspace.setDeletedAt(Instant.now());
        workspaceRepository.save(workspace);
        recordWorkspaceDeleted(workspace, actorId);

        // Runtime owns the ephemeral Sandbox. WorkspaceStorage remains untouched.
        // STO-1: the Runtime notification must not run inside the delete
        // transaction (it would hold the workspace row lock across a remote call),
        // and a Runtime outage must not roll back an already-written logical
        // delete. Register it for after-commit and treat it as best-effort: the DB
        // delete is authoritative, and the Runtime reconciles orphan containers at
        // startup (cleanup_orphans).
        String storageRef = workspace.getStorageRef();
        Runnable cleanup = () -> {
            // PLAN-0344 T1.3：Runtime 在 destroying 窗口内枚举存活 job；
            // 枚举失败（null）→ CP 把该 workspace 全部 running 档案落 orphaned
            // （fail-closed），不留悬空 running。
            Set<String> aliveJobIds = notifyRuntimeDeleteBestEffort(workspaceId, storageRef);
            try {
                jobStateService.markOrphanedForWorkspace(workspaceId, aliveJobIds);
            } catch (RuntimeException e) {
                logger.error(
                        "JOB_ORPHAN_MARK_FAILED workspaceId={} reason={} (running archives stay for reconciliation)",
                        workspaceId, e.getMessage(), e);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        cleanup.run();
                    } finally {
                        workspaceEventManager.completeWorkspace(workspaceId, "workspace_deleted");
                    }
                }
            });
        } else {
            try {
                cleanup.run();
            } finally {
                workspaceEventManager.completeWorkspace(workspaceId, "workspace_deleted");
            }
        }

        logger.info("Workspace logically deleted: id={} name={}", workspaceId, workspace.getName());
        return workspace;
    }

    private Workspace createWorkspaceLocked(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<WorkspaceRoot> validatedRoots,
            String executionMode, String idempotencyKey, String requestHash) {
        requireNonBlank(name, "name");
        Workspace workspace = new Workspace(name.trim());
        workspace.setDescription(description);
        workspace.setStorageBackend("host_directory");
        workspace.setStorageMode(storageMode);
        workspace.setHostPath(hostPath);
        workspace.setExecutionMode(executionMode);
        workspace.setCreateIdempotencyKey(idempotencyKey);
        workspace.setCreateRequestHash(requestHash);
        workspace = workspaceRepository.save(workspace);
        workspace.setStorageRef(workspace.getId().toString());
        workspace = workspaceRepository.save(workspace);
        // PLAN-0610 W3-3/W4b: the creator is the owner through the WS_OWNER workspace-scope binding —
        // the only remaining owner fact (V89 dropped workspaces.owner_id and workspace_users).
        memberships.assign(workspace.getId(), UUID.fromString(ownerId), WorkspaceRole.OWNER,
                UUID.fromString(ownerId));

        // PLAN-0639 M1: persist root rows (root[0].id = workspace.id for the primary root).
        for (int i = 0; i < validatedRoots.size(); i++) {
            WorkspaceRoot root = validatedRoots.get(i);
            root.setId(i == 0 ? workspace.getId() : UUID.randomUUID());
            root.setWorkspaceId(workspace.getId());
            root.setCreatedBy("user:" + ownerId);
            workspaceRootRepository.save(root);
        }

        String initialSpec = "docker".equals(executionMode)
                ? "{\"image\":\"" + image + "\",\"profile\":\"" + profile + "\"}"
                : "{}";
        executionSpecService.createExecutionSpec(workspace.getId().toString(), initialSpec, ownerId, "create");
        // task-932 (D-1922 / 根源1): a default SET is materialized, never read through at decision
        // time. The rows this writes are the workspace's own truth from here on — removable and
        // extendable per workspace — and a later edit to the upper default only affects workspaces
        // created after it.
        scheduleDefaultAgentMaterialization(workspace.getId(), ownerId);
        // PLAN-0641 T7.5 (BL-260)：事务提交后把 hostPath + roots 登记到 Runtime；
        // best-effort，失败不阻断 create（发现面/根操作会懒重试或全量重推）。
        Workspace registeredWorkspace = workspace;
        List<WorkspaceRoot> registeredRoots = validatedRoots;
        scheduleAfterCommit(() -> pushWorkspaceRegistration(registeredWorkspace, registeredRoots));
        writeCreatedAudit(ownerId, workspace, storageMode, executionMode, validatedRoots.size());
        logger.info("Workspace created: id={} name={} storageRef={} storageMode={} executionMode={} profile={} image={} roots={}",
                workspace.getId(), workspace.getName(), workspace.getStorageRef(),
                storageMode, executionMode, profile, image, validatedRoots.size());
        return workspace;
    }

    /**
     * task-932 (D-1922 / 根源1, user ruling 2026-11-24): materialize the <b>default agent set</b> of a
     * just-created workspace into its own {@code workspace_agents} rows.
     *
     * <p>The default set is {@code agent-runtime.defaultParticipants} read through the same
     * {@code workspace-default > user > instance} chain the workspace-less session roster uses
     * ({@code WorkspacelessDefaultRoster}); the {@code workspace} layer cannot exist yet while its own
     * workspace is being created. Only {@code AGENT} entries are relevant here — a workspace binding is
     * by definition an agent principal.</p>
     *
     * <h2>Why after the commit, and why in a new transaction</h2>
     * <p>The binding is written through {@code AgentPrincipalService#setWorkspaceCap}, whose gates are
     * not satisfiable inside this transaction:</p>
     * <ol>
     *   <li>the actor must already hold {@code MANAGE_WORKSPACE_AGENTS} here, and that grant is the
     *       {@code WS_OWNER} binding written seconds earlier by {@code memberships.assign}. The
     *       authority read runs in a {@code REPEATABLE_READ} {@code REQUIRES_NEW} transaction, so it
     *       cannot see an uncommitted row on the same thread — the check would 403 every create;</li>
     *   <li>a refusal thrown by a participating {@code @Transactional} call would mark this creation
     *       transaction rollback-only, and the caller's catch would then die at commit with
     *       {@code UnexpectedRollbackException}. That is the exact trap the class javadoc of
     *       {@code FirstRunContentSeeder} describes for the seed.</li>
     * </ol>
     * <p>After the commit both problems are gone: the owner binding is durable and visible, and a
     * failure can no longer corrupt it. {@link #defaultBindingTransaction} still has to be
     * {@code REQUIRES_NEW}, because in the afterCommit phase the outer transaction's resources are
     * bound to the thread while the transaction itself is finished — a {@code REQUIRED} template joins
     * it and Hibernate answers "no transaction is in progress" (same finding as the
     * {@code ChatRunRepository} lease writes).</p>
     *
     * <p><b>Never blocks the create.</b> Every entry is guarded separately, the whole pass is caught,
     * and the only observable outcome is a WARN line — the workspace exists either way.</p>
     */
    private void scheduleDefaultAgentMaterialization(UUID workspaceId, String ownerId) {
        scheduleAfterCommit(() -> {
            // The after-commit phase runs after the creator's request scope has been unwound
            // (FirstRunContentSeeder clears TenantContext before the outer transaction commits),
            // but AgentPrincipalService's gates and the durable-audit row assume "the acting user is
            // the current user". Bind it for this callback only and restore whatever was there.
            String previousUser = TenantContext.getUserId();
            TenantContext.setUserId(ownerId);
            try {
                materializeDefaultAgents(workspaceId, ownerId);
            } catch (RuntimeException failure) {
                logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_materialization_failed"
                                + " workspaceId={} failureType={} detail={}",
                        workspaceId, failure.getClass().getSimpleName(), failure.getMessage());
            } finally {
                // Restore only the identity slot: clear() would also drop a caller's workspace/capability
                // context when this pass runs inline (no active transaction).
                TenantContext.setUserId(previousUser);
            }
        });
    }

    /**
     * The materialization pass itself (see {@link #scheduleDefaultAgentMaterialization}). Reads the
     * committed configuration and writes one {@code REQUIRES_NEW} transaction per entry, so a single
     * refusal cannot undo the bindings that were written before it. Idempotent per binding row: an
     * existing local row is <b>never</b> rewritten — after creation the local rows are the only source
     * of truth (D-1922).
     *
     * <p>Public only so the task-932 test can drive the same pass twice (idempotency and the
     * "upper default changed, existing workspace unchanged" reverse proof); production reaches it
     * exclusively through the after-commit schedule of {@code createWorkspace}.</p>
     *
     * @return the number of binding rows written (0 when nothing is configured or everything landed)
     */
    public int materializeDefaultAgents(UUID workspaceId, String ownerId) {
        AgentPrincipalService principalService = agentPrincipals.getIfAvailable();
        if (principalService == null) {
            logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                    + " reason=NO_AGENT_PRINCIPAL_SERVICE", workspaceId);
            return 0;
        }
        String raw;
        try {
            raw = configService.resolve(WorkspacelessDefaultRoster.DOMAIN,
                    WorkspacelessDefaultRoster.KEY, UUID.fromString(ownerId), null);
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                            + " reason=CONFIG_UNREADABLE failureType={}",
                    workspaceId, unreadable.getClass().getSimpleName());
            return 0;
        }
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidJson) {
            logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                    + " reason=INVALID_JSON", workspaceId);
            return 0;
        }
        if (!parsed.isArray()) {
            logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                    + " reason=NOT_AN_ARRAY", workspaceId);
            return 0;
        }
        int created = 0;
        for (JsonNode entry : parsed) {
            String principalIdText = entry.path("principalId").asText("");
            if (!com.cc01cc.p.xihe.cp.entity.SessionParticipant.KIND_AGENT
                    .equals(entry.path("principalKind").asText(""))) {
                continue;
            }
            UUID principalId;
            try {
                principalId = UUID.fromString(principalIdText);
            } catch (IllegalArgumentException malformed) {
                logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped workspaceId={}"
                        + " principalId={} reason=MALFORMED_ID", workspaceId, principalIdText);
                continue;
            }
            if (workspaceAgents.findById(new com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId(
                    principalIdText, workspaceId.toString())).isPresent()) {
                // Local row wins, always: the operator may have narrowed its cap or an earlier pass
                // already wrote it. Re-deriving the baseline here would silently undo that edit.
                continue;
            }
            try {
                Boolean written = defaultBindingTransaction.execute(status -> {
                    // "exists and not disabled" — the same second validation the resolution chain
                    // applies, now moved to the WRITE side (D-1922 revision of D-1438).
                    if (!principalService.isSessionAgentUsable(null, principalId)) {
                        logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped"
                                + " workspaceId={} principalId={} reason=PRINCIPAL_MISSING_OR_DISABLED",
                                workspaceId, principalId);
                        return false;
                    }
                    // task-1015: default materialization is a SYSTEM write, not a human bind.
                    // It still validates existence/visibility, but never reuses the owner-only
                    // binding rule (which silently dropped every default for non-owner creators).
                    com.cc01cc.p.xihe.cp.entity.WorkspaceAgent materialized =
                            principalService.materializeDefaultWorkspaceAgent(ownerId, workspaceId, principalId);
                    if (materialized == null) {
                        logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped"
                                + " workspaceId={} principalId={} reason=CREATOR_CANNOT_SEE_PRINCIPAL",
                                workspaceId, principalId);
                        return false;
                    }
                    return true;
                });
                if (Boolean.TRUE.equals(written)) {
                    created++;
                }
            } catch (RuntimeException refused) {
                logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped workspaceId={}"
                                + " principalId={} reason={} detail={}",
                        workspaceId, principalId, refused.getClass().getSimpleName(), refused.getMessage());
            }
        }
        if (created > 0) {
            logger.info("[LIFECYCLE] service=cp event=workspace_default_agents_materialized workspaceId={}"
                    + " rows={}", workspaceId, created);
        }
        return created;
    }

    /**
     * task-575: creating a workspace is a user-facing action that carries an authorization fact (the
     * creator becomes WS_OWNER through {@code memberships.assign}), so it leaves one durable audit row.
     *
     * <p>Fail-open by design: the two audit rules meet here — a record class failure must not become an
     * availability failure (task-542), and a missing audit path must still be observable (task-548).
     * So the write never propagates: it increments a counter and logs a greppable event name instead.</p>
     */
    private void writeCreatedAudit(String ownerId, Workspace workspace, String storageMode,
            String executionMode, int rootCount) {
        try {
            auditLogger.recordDurableChange(ownerId, workspace.getId().toString(),
                    AUDIT_WORKSPACE_CREATED, RESOURCE_TYPE_WORKSPACE, workspace.getId().toString(),
                    "storageMode=" + AuditLogger.escapeField(storageMode)
                            + "; executionMode=" + AuditLogger.escapeField(executionMode)
                            + "; rootCount=" + rootCount
                            + "; name=" + AuditLogger.escapeField(workspace.getName()));
        } catch (RuntimeException error) {
            createdAuditFailures.incrementAndGet();
            logger.warn("[LIFECYCLE] service=cp event=workspace_created_audit_failed workspaceId={} failureType={}",
                    workspace.getId(), error.getClass().getName());
        }
    }

    /** task-575: how many {@code workspace_created} audit writes were dropped (fail-open) since start. */
    /** task-597: exposed for the observability outlet ({@code AuditFailOpenMetrics}); read-only. */
    public long createdAuditFailureCount() {
        return createdAuditFailures.get();
    }

    private String normalizeStorageMode(String storageMode) {
        if (storageMode == null || storageMode.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "storageMode is required: the docker workspace backend is frozen, so a workspace must be"
                            + " created explicitly as direct_attach with hostPath + executionMode"
                            + " (windows-mxc|windows-host)");
        }
        String normalized = storageMode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("managed_import", "direct_attach").contains(normalized)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_STORAGE_MODE",
                    "storageMode must be managed_import or direct_attach");
        }
        return normalized;
    }

    private String normalizeExecutionMode(String executionMode, String storageMode) {
        String normalized = executionMode == null || executionMode.isBlank()
                ? ("direct_attach".equals(storageMode) ? "windows-mxc" : DEFAULT_EXECUTION_MODE)
                : executionMode.trim().toLowerCase(java.util.Locale.ROOT);
        boolean valid = Set.of("docker", "windows-mxc", "windows-host").contains(normalized);
        if (!valid || ("managed_import".equals(storageMode) && !"docker".equals(normalized))
                || ("direct_attach".equals(storageMode) && "docker".equals(normalized))) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_EXECUTION_MODE",
                    "executionMode is incompatible with storageMode");
        }
        return normalized;
    }

    private String normalizeHostPath(String hostPath, String storageMode) {
        if ("direct_attach".equals(storageMode)) {
            requireNonBlank(hostPath, "hostPath");
            // task-517: store the LEXICAL canonical form on the way in (\ -> /, no trailing slash,
            // lowercase); . / .. / UNC / \\?\ are rejected fail-closed, not normalised.
            String lexical = PathKey.lexical(hostPath);
            if (lexical == null || lexical.isEmpty()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_HOST_PATH",
                        "hostPath is ambiguous or not a plain absolute path: " + hostPath);
            }
            return lexical;
        }
        if (hostPath != null && !hostPath.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_HOST_PATH",
                    "hostPath is only allowed for direct_attach");
        }
        return null;
    }

    // ---------------------------------------------------------------- PLAN-0639: multi-root

    /**
     * PLAN-0639 M1: validate and canonicalise a root list.  Each root.path must be an absolute
     * directory; canonical (lowercase) uniqueness within the workspace; fully-nested roots are
     * allowed, partial overlap is rejected.
     *
     * @return ordered list of {@link WorkspaceRoot} to persist (id not yet set for new roots).
     */
    private List<WorkspaceRoot> normalizeRoots(List<Map<String, String>> roots, String storageMode) {
        if (!"direct_attach".equals(storageMode)) {
            if (roots != null && !roots.isEmpty()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "roots[] is only allowed for direct_attach");
            }
            return List.of();
        }
        if (roots == null || roots.isEmpty()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "roots[] is required for direct_attach (or use legacy hostPath)");
        }

        List<WorkspaceRoot> result = new java.util.ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();

        for (int i = 0; i < roots.size(); i++) {
            Map<String, String> entry = roots.get(i);
            String path = entry.get("path");
            requireNonBlank(path, "roots[" + i + "].path");
            // task-517: store the LEXICAL canonical form; \ -> /, trailing slash, lowercase.
            String canonical = PathKey.lexical(path);
            if (canonical == null || canonical.isEmpty()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "roots[" + i + "].path is ambiguous or not a plain path: " + path);
            }
            if (!seenPaths.add(canonical)) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "Duplicate root path after canonicalization: " + canonical);
            }
            WorkspaceRoot root = new WorkspaceRoot();
            root.setPosition(i);
            root.setHostPath(canonical);
            String alias = entry.get("alias");
            if (alias != null && !alias.isBlank()) {
                root.setAlias(alias.trim().length() > 128 ? alias.trim().substring(0, 128) : alias.trim());
            }
            result.add(root);
        }

        // Overlap detection: fully-nested allowed, partial overlap rejected.
        for (int i = 0; i < result.size(); i++) {
            for (int j = i + 1; j < result.size(); j++) {
                requireNoPartialOverlap(result.get(i).getHostPath(), result.get(j).getHostPath());
            }
        }

        return result;
    }

    /**
     * PLAN-0639 D39-3/D39-5b (task-17): fully-nested roots are allowed, partial overlap is
     * rejected with {@code 400 INVALID_ROOT_OVERLAP}.
     *
     * <p>Compares on canonical path form: lowercase, {@code /} separators (Windows roots are
     * stored with {@code \}, which the path-component check must not misread as a different
     * root), no trailing separator. Nested = one is a component prefix of the other; partial =
     * one is a textual prefix of the other without the component boundary (e.g. {@code /a} vs
     * {@code /a2}). Equality is handled by the caller (duplicate-path rules).</p>
     */
    private static void requireNoPartialOverlap(String first, String second) {
        String a = comparablePath(first);
        String b = comparablePath(second);
        if (a.isEmpty() || b.isEmpty() || a.equals(b)) {
            return;
        }
        if (a.startsWith(b + "/") || b.startsWith(a + "/")) {
            return; // fully nested: one contains the other
        }
        if (a.startsWith(b) || b.startsWith(a)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_ROOT_OVERLAP",
                    "Roots partially overlap: " + first + " vs " + second);
        }
    }

    private static String comparablePath(String value) {
        // task-505: the single lexical normalisation (was a fourth hand-written variant).
        String normalized = PathKey.lexical(value);
        return normalized == null ? "" : normalized;
    }

    /**
     * PLAN-0639 M1: add a root to an existing workspace.  The root is available immediately;
     * the shadow repo is created lazily on first checkpoint capture.
     */
    @Transactional
    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias) {
        Workspace workspace = requireActiveWorkspace(workspaceId);
        requireOwnerOrAdmin(workspace, actorId);
        // PLAN-0641 M2 T3.2 (conservative ruling): declaring a root changes the root set
        // of every later capture, so an in-flight run's rollback target would be
        // incomplete at declaration time. The B1 two-step confirm lets the user wait.
        if (hasNonTerminalRuns(workspaceId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ROOT_IN_USE",
                    "The workspace has a run in progress; declare roots after it finishes");
        }

        List<WorkspaceRoot> existing = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        // task-958 (R50/R54/R55): declaring a second root is allowed only where the
        // runtime file layer can address it; "selectable" must mean "manageable".
        WorkspaceBackendPolicy.requireRootCountSupported(
                workspace.getExecutionMode(), existing.size() + 1);
        int nextPosition = existing.stream().mapToInt(WorkspaceRoot::getPosition).max().orElse(-1) + 1;

        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("path", path);
        if (alias != null) {
            entry.put("alias", alias);
        }
        List<WorkspaceRoot> validated = normalizeRoots(List.of(entry), workspace.getStorageMode());

        WorkspaceRoot root = validated.get(0);

        // PLAN-0639 M1: pre-check against active roots to map DB unique-key violations to 409.
        String canonical = root.getHostPath();
        boolean duplicatePath = existing.stream()
                .anyMatch(r -> r.getHostPath() != null
                        && PathKey.sameLexical(r.getHostPath(), canonical));
        if (duplicatePath) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ROOT_PATH_CONFLICT",
                    "An active root already exists at path: " + canonical);
        }

        // PLAN-0639 D39-3 (task-17): POST /roots must honour the same "no partial overlap"
        // rule as creation. normalizeRoots only sees this one entry, so compare it against the
        // active set here (fully-nested still allowed, partial overlap → 400 INVALID_ROOT_OVERLAP).
        for (WorkspaceRoot existingRoot : existing) {
            requireNoPartialOverlap(root.getHostPath(), existingRoot.getHostPath());
        }

        root.setId(UUID.randomUUID());
        root.setWorkspaceId(UUID.fromString(workspaceId));
        root.setPosition(nextPosition);
        root.setCreatedBy("user:" + actorId);
        workspaceRootRepository.save(root);

        // Bump execution spec so Runtime picks up the new root.
        executionSpecService.createExecutionSpec(workspaceId, "{}", actorId, "root_added");
        // PLAN-0641 T2.4: the new root must re-project into the discovery face immediately.
        nestedReposCache.evict(workspaceId);
        // PLAN-0641 M2 T3.3: declaration is a durable change (actor, rootId, relative path).
        auditLogger.recordDurableChange(actorId, workspaceId, "workspace_root_declared",
                "workspace_root", root.getId().toString(),
                "position=" + root.getPosition()
                        + " path=" + auditRootPath(workspace, root));
        // PLAN-0641 T7.5 (BL-260)：声明后推全量 roots（覆盖语义，天然幂等）。
        List<WorkspaceRoot> allRoots = new java.util.ArrayList<>(existing);
        allRoots.add(root);
        Workspace currentWorkspace = workspace;
        scheduleAfterCommit(() -> pushWorkspaceRegistration(currentWorkspace, allRoots));
        return root;
    }

    /**
     * PLAN-0639 M1: soft-delete a root.  Shadow repo is archived in-place; historical slices
     * are frozen-readable but execute-revert is rejected with 409 ROOT_DELETED.
     *
     * <p>PLAN-0639 task-17: the primary root ({@code rootId == workspaceId}, position 0) is
     * immutable — {@code captureRoots} always puts it first, so a deletable primary root would
     * contradict the "a deleted root stops capturing" rule. DELETE on it answers
     * {@code 409 PRIMARY_ROOT_IMMUTABLE}.</p>
     */
    @Transactional
    public void deleteRoot(String workspaceId, String rootId, String actorId) {
        Workspace workspace = requireActiveWorkspace(workspaceId);
        requireOwnerOrAdmin(workspace, actorId);

        if (rootId.equals(workspaceId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "PRIMARY_ROOT_IMMUTABLE",
                    "The primary root cannot be deleted: it equals the workspace itself");
        }

        WorkspaceRoot root = workspaceRootRepository.findByIdAndDeletedAtIsNull(UUID.fromString(rootId))
                .filter(r -> r.getWorkspaceId().equals(UUID.fromString(workspaceId)))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "ROOT_NOT_FOUND",
                        "Root not found or already deleted"));

        // Guard: refuse if any non-terminal run has slices attributed to this root.
        if (hasNonTerminalRunForRoot(workspaceId, rootId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ROOT_IN_USE",
                    "Root has slices from non-terminal runs; wait or cancel those runs first");
        }

        root.setDeletedAt(Instant.now());
        workspaceRootRepository.save(root);
        executionSpecService.createExecutionSpec(workspaceId, "{}", actorId, "root_deleted");
        // PLAN-0641 T2.4: undeleted roots must re-enter the discovery face.
        nestedReposCache.evict(workspaceId);
        // PLAN-0641 M2 T3.3: undeclaration is a durable change (actor, rootId, relative path).
        auditLogger.recordDurableChange(actorId, workspaceId, "workspace_root_deleted",
                "workspace_root", rootId,
                "position=" + root.getPosition() + " path=" + auditRootPath(workspace, root));
        // PLAN-0641 T7.5 (BL-260)：删除后重推剩余 roots，避免 Runtime 保留已删根。
        List<WorkspaceRoot> remainingRoots = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        Workspace currentWorkspace = workspace;
        scheduleAfterCommit(() -> pushWorkspaceRegistration(currentWorkspace, remainingRoots));
    }

    /**
     * PLAN-0641 T7.5 (BL-260)：把 direct_attach 工作区的 hostPath + 全量 roots 推给 Runtime。
     * 托管形态（无 hostPath）不发；日志只含 ws id / roots 数量 / 结果，不含凭据与文件内容。
     */
    private boolean pushWorkspaceRegistration(Workspace workspace, List<WorkspaceRoot> roots) {
        if (workspace == null || runtimeWorkspaceClient == null
                || !"direct_attach".equals(workspace.getStorageMode())) {
            return false;
        }
        String primaryPath = workspace.getHostPath();
        if (primaryPath == null || primaryPath.isBlank()) {
            return false;
        }
        // task-1164: primaryPath is the STORED lexical form, so a drive-root workspace holds "c:".
        // The Runtime registration route rejects that with 400 (`Path::is_absolute()` is false for
        // a bare drive letter), which used to surface as 502. Wrap on the way out only.
        String outboundPrimary = PathKey.runtimeHostPath(primaryPath);
        List<Map<String, String>> payload = new java.util.ArrayList<>();
        payload.add(Map.of("rootId", workspace.getId().toString(), "hostPath", outboundPrimary));
        if (roots != null) {
            for (WorkspaceRoot root : roots) {
                if (root == null || root.getId() == null || root.getHostPath() == null
                        || root.getHostPath().isBlank()) {
                    continue;
                }
                if (root.getId().equals(workspace.getId())) {
                    continue; // 主根已按 workspace 身份放在首位
                }
                // 声明根行可能保存 workspace 相对路径（legacy hostPath 形态）；Runtime 注册
                // 契约要求绝对宿主路径，这里统一解析到绝对路径再下发（T7.2 实测 400 修复）。
                payload.add(Map.of("rootId", root.getId().toString(),
                        "hostPath", absoluteRootPath(primaryPath, root.getHostPath())));
            }
        }
        String executionMode = workspace.getExecutionMode() == null || workspace.getExecutionMode().isBlank()
                ? "windows-host" : workspace.getExecutionMode();
        return runtimeWorkspaceClient.registerWorkspace(
                workspace.getId().toString(), outboundPrimary, executionMode, payload);
    }

    /**
     * 声明根路径解析：绝对路径原样归一化；相对路径按主根 hostPath 解析为绝对路径。
     *
     * <p>task-1167（1164 的两条同族残留，都出自这一个函数）：</p>
     *
     * <p><b>残留 2（会静默解错目录）</b>：存储值是 lexical 形态，盘符根工作区存的就是 {@code "c:"}。
     * {@code Path.of("c:").resolve("sub\\dir")} 得到 {@code "c:sub\\dir"} —— 这是 <b>drive-relative</b>
     * 路径，Windows 会拿「该盘符的当前目录」去补前缀，也就是跟着进程 cwd 走；canonicalize 于是
     * 在错误目录上静默成功或静默失败，读到的不是声明的那棵树。所以基座必须先取
     * {@link PathKey#runtimeHostPath(String)} 的 {@code "c:/"}（真正基于盘符根），而不是 {@code "c:"}。</p>
     *
     * <p><b>残留 1（会被 400 拒）</b>：二级声明根本身是盘符根时，存储值是 {@code "d:"}，
     * {@code Path.of("d:").isAbsolute()} 在 Java 侧同样是 false（与 Rust 的 {@code Path::is_absolute()}
     * 一致），于是它被当成相对路径参与 resolve，出站值仍是 {@code "d:"} ⇒ Runtime 注册路由
     * {@code main.rs:2771} 回 400，spec 路由则更糟：{@code canonicalize("d:")} 静默解到 D 盘的当前目录。</p>
     *
     * <p>修法只在<b>出站边界</b>：入参先走 {@code runtimeHostPath}，让 {@code "d:"} / {@code "c:"}
     * 以 {@code "d:/"} / {@code "c:/"} 的绝对形态参与判定与 resolve；结果若是盘符根再补一次分隔符。
     * <b>非盘符根的出站值保持逐字节不变</b>（{@code <盘符>:\<父>\one} + {@code vendor\lib} 仍是
     * {@code "<盘符>:\<父>\one\vendor\lib"}），因此本卡的改动不触碰 {@link PathKey#lexical(String)} 的语义。</p>
     */
    static String absoluteRootPath(String primaryPath, String rootPath) {
        if (rootPath == null || rootPath.isBlank()) {
            return null;
        }
        java.nio.file.Path candidate = java.nio.file.Path.of(PathKey.runtimeHostPath(rootPath));
        if (candidate.isAbsolute()) {
            return driveRootForm(candidate.normalize().toString());
        }
        if (primaryPath == null || primaryPath.isBlank()) {
            return null;
        }
        java.nio.file.Path resolved = java.nio.file.Path.of(PathKey.runtimeHostPath(primaryPath))
                .resolve(candidate).normalize();
        // 相对根落在盘符根主根下时，输出统一成 Runtime 的 {@code c:/...} 形态：基座是 {@code c:/}
        // 才可能这样解析，而上游（spec 路由）本来就按 lexical 形态消费，同形可省一次转换。
        // 其余情况严格保留既有形态（本卡不动非盘符根路径的出站字节）。
        return isDriveRoot(primaryPath) ? toForwardSlash(resolved.toString()) : resolved.toString();
    }

    /** Runtime 只认 {@code <letter>:/} 作盘符根；非盘符根一律原样返回。 */
    private static String driveRootForm(String resolved) {
        return isDriveRoot(resolved) ? PathKey.runtimeHostPath(PathKey.lexical(resolved)) : resolved;
    }

    private static boolean isDriveRoot(String value) {
        if (value == null) {
            return false;
        }
        String lexical = PathKey.lexical(value);
        return lexical != null && lexical.length() == 2 && Character.isLetter(lexical.charAt(0))
                && lexical.charAt(1) == ':';
    }

    private static String toForwardSlash(String value) {
        return value.replace('\\', '/');
    }

    /**
     * PLAN-0641 T7.5 (BL-260)：发现面懒重试入口。仅 direct_attach + hostPath 形态会推送；
     * managed 工作区返回 false（有界懒重试不得改变托管路径语义）。
     */
    public boolean registerWorkspaceWithRuntimeBestEffort(String workspaceId) {
        Workspace workspace = requireActiveWorkspace(workspaceId);
        if (!"direct_attach".equals(workspace.getStorageMode())
                || workspace.getHostPath() == null || workspace.getHostPath().isBlank()) {
            return false;
        }
        List<WorkspaceRoot> roots = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        return pushWorkspaceRegistration(workspace, roots);
    }

    /** PLAN-0641 T7.5：事务提交后执行；无事务上下文时立即执行。 */
    private void scheduleAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /**
     * PLAN-0639 M1: patch a root's alias or position.  Position change triggers sequential
     * shift of sibling roots (soft-deleted rows do not participate).
     */
    @Transactional
    public WorkspaceRoot patchRoot(String workspaceId, String rootId, String actorId,
                                   String alias, Integer position) {
        Workspace workspace = requireActiveWorkspace(workspaceId);
        requireOwnerOrAdmin(workspace, actorId);

        WorkspaceRoot root = workspaceRootRepository.findByIdAndDeletedAtIsNull(UUID.fromString(rootId))
                .filter(r -> r.getWorkspaceId().equals(UUID.fromString(workspaceId)))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "ROOT_NOT_FOUND",
                        "Root not found or already deleted"));

        if (alias != null) {
            root.setAlias(alias.isBlank() ? null
                    : (alias.trim().length() > 128 ? alias.trim().substring(0, 128) : alias.trim()));
        }

        if (position != null && !position.equals(root.getPosition())) {
            List<WorkspaceRoot> siblings = workspaceRootRepository
                    .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
            int oldPos = root.getPosition();
            int newPos = Math.max(0, Math.min(position, siblings.size() - 1));
            for (WorkspaceRoot sibling : siblings) {
                if (sibling.getId().equals(root.getId())) {
                    continue;
                }
                int sp = sibling.getPosition();
                if (oldPos < newPos && sp > oldPos && sp <= newPos) {
                    sibling.setPosition(sp - 1);
                    workspaceRootRepository.save(sibling);
                } else if (oldPos > newPos && sp >= newPos && sp < oldPos) {
                    sibling.setPosition(sp + 1);
                    workspaceRootRepository.save(sibling);
                }
            }
            root.setPosition(newPos);
        }

        workspaceRootRepository.save(root);
        // PLAN-0641 T2.4: alias/position changes must not keep stale discovery answers.
        nestedReposCache.evict(workspaceId);
        return root;
    }

    /** PLAN-0639 M1: list active roots of a workspace in position order. */
    @Transactional(readOnly = true)
    public List<WorkspaceRoot> listRoots(String workspaceId) {
        return workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
    }

    private void requireOwnerOrAdmin(Workspace workspace, String actorId) {
        boolean isOwner = memberships.isOwner(workspace.getId(), UUID.fromString(actorId));
        UUID actorUuid = UUID.fromString(actorId);
        boolean isWsAdmin = authzContext.capabilitiesFor(actorUuid).canWorkspaceAdmin(workspace.getId());
        if (!isOwner && !isWsAdmin) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.FORBIDDEN,
                    "WORKSPACE_FORBIDDEN",
                    "Only the workspace owner or a workspace admin can manage roots");
        }
    }

    /**
     * PLAN-0639 M1: approximate guard — true if any non-terminal run has checkpoint slices
     * attributed to this root.  Precise attribution lands with PLAN-0630.
     */
    private boolean hasNonTerminalRunForRoot(String workspaceId, String rootId) {
        String sql = "SELECT COUNT(*) FROM run_checkpoints rc "
                + "JOIN chat_runs cr ON cr.id = rc.source_run_id "
                + "WHERE rc.workspace_id = '" + workspaceId + "' AND rc.root_id = '" + rootId + "' "
                + "AND cr.status NOT IN ('succeeded','failed','cancelled')";
        Object result = entityManager.createNativeQuery(sql).getSingleResult();
        return result instanceof Number n && n.longValue() > 0;
    }

    /**
     * PLAN-0641 M2 T3.2 (conservative ruling): is any run in this workspace still
     * non-terminal? Declaring a root is refused while so, because the new root changes the
     * root set of every later capture and the in-flight run's rollback target would be
     * incomplete at declaration time. Path-overlap (option ii) stays a separate future
     * project — this guard is cheap and never wrong, only strict.
     */
    private boolean hasNonTerminalRuns(String workspaceId) {
        // T7.2 实测修正：ambiguous/partial 也是终态（capture 已落切片），否则一次异常终态会让
        // “声明根”永久 409 ROOT_IN_USE。与 RunCheckpointService 的非终态白名单保持一致。
        String sql = "SELECT COUNT(*) FROM chat_runs WHERE workspace_id = :workspaceId "
                + "AND status IN ('accepted','queued','running','streaming','awaiting_approval','dispatching','cancelling')";
        Object result = entityManager.createNativeQuery(sql)
                .setParameter("workspaceId", UUID.fromString(workspaceId))
                .getSingleResult();
        return result instanceof Number n && n.longValue() > 0;
    }

    /**
     * PLAN-0641 M2 T3.3: audit detail path — workspace-relative POSIX path when the root
     * sits inside the workspace, otherwise a redacted marker. Host-absolute paths never
     * enter the audit detail (they are owner/admin-only on the API surface).
     */
    private static String auditRootPath(Workspace workspace, WorkspaceRoot root) {
        String base = workspace.getHostPath();
        String candidate = root.getHostPath();
        if (base == null || candidate == null) {
            return "<unknown>";
        }
        String normalizedBase = PathKey.lexical(base);
        String normalizedCandidate = PathKey.lexical(candidate);
        if (normalizedBase == null || normalizedBase.isEmpty() || normalizedCandidate == null) {
            return "<unknown>";
        }
        if (PathKey.sameLexical(candidate, base)) {
            return ".";
        }
        if (!PathKey.withinLexical(candidate, base)) {
            return "<outside-workspace>";
        }
        return normalizedCandidate.substring(normalizedBase.length() + 1);
    }

    private String normalizeProfileForExecution(String profile, String executionMode) {
        if (!"docker".equals(executionMode) && profile != null && !profile.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_PROFILE",
                    "profile is only allowed for docker execution");
        }
        return normalizeProfile(profile);
    }

    private String normalizeImageForExecution(String image, String executionMode) {
        if (!"docker".equals(executionMode) && image != null && !image.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_IMAGE",
                    "image is only allowed for docker execution");
        }
        return normalizeImage(image);
    }

    private String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String normalized = idempotencyKey.trim();
        if (normalized.length() > 128) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters");
        }
        return normalized;
    }

    private String requestHash(String name, String description, String profile, String image,
            String storageMode, String hostPath, String executionMode) {
        String canonical = String.join("\u0000", List.of(
                name == null ? "" : name.trim(), description == null ? "" : description,
                profile == null ? "" : profile, image == null ? "" : image,
                storageMode, hostPath == null ? "" : hostPath, executionMode));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(String.format("%02x", value));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public Map<String, Object> capabilitySnapshot(Workspace workspace) {
        if (!"direct_attach".equals(workspace.getStorageMode())) {
            return Map.of(
                    "contractVersion", "v1",
                    "backendKind", "docker",
                    "backendRevision", "builtin",
                    "maturity", "stable",
                    "executionMode", "docker",
                    "available", true);
        }
        try {
            return probeDirectAttachSnapshot("direct_attach", workspace.getHostPath(),
                    workspace.getExecutionMode());
        } catch (CpApiException e) {
            logger.warn("DIRECT_ATTACH_CAPABILITY_UNAVAILABLE workspaceId={} executionMode={} code={}",
                    workspace.getId(), workspace.getExecutionMode(), e.getCode());
            return Map.of(
                    "contractVersion", "v1",
                    "backendKind", workspace.getExecutionMode(),
                    "backendRevision", "builtin",
                    "maturity", "experimental",
                    "executionMode", workspace.getExecutionMode(),
                    "available", false,
                    "reason", e.getCode());
        }
    }

    /**
     * Public capability preflight (PLAN-0384 T1.3/V2). Reuses the Workspace
     * storage/execution/host-path normalization, but a reachable Runtime that
     * reports {@code available:false} is a valid result returned with its
     * {@code reason} rather than a 503. Only an unreachable Runtime or invalid
     * JSON maps to {@code 502 RUNTIME_UNAVAILABLE}.
     */
    public Map<String, Object> preflightDirectAttach(String storageMode, String hostPath,
            String executionMode) {
        String requested = storageMode == null || storageMode.isBlank() ? "direct_attach" : storageMode;
        String normalizedStorageMode = normalizeStorageMode(requested);
        if (!"direct_attach".equals(normalizedStorageMode)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_STORAGE_MODE",
                    "capability preflight only supports storageMode=direct_attach");
        }
        String normalizedExecutionMode = normalizeExecutionMode(executionMode, normalizedStorageMode);
        String normalizedHostPath = normalizeHostPath(hostPath, normalizedStorageMode);
        final Map<String, Object> snapshot;
        try {
            snapshot = probeDirectAttachSnapshotWithRetry(normalizedStorageMode,
                    normalizedHostPath, normalizedExecutionMode);
        } catch (CpApiException e) {
            // probeDirectAttachSnapshot only throws for transport/parse failures;
            // a reachable Runtime reporting unavailable is returned normally.
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_GATEWAY,
                    "RUNTIME_UNAVAILABLE",
                    "Runtime capability probe is unavailable",
                    e);
        }
        Map<String, Object> body = new LinkedHashMap<>(snapshot);
        body.put("checkedAt", Instant.now().toString());
        return body;
    }

    private Map<String, Object> probeDirectAttach(String storageMode, String hostPath, String executionMode) {
        Map<String, Object> snapshot = probeDirectAttachSnapshotWithRetry(storageMode, hostPath,
                executionMode);
        if (!Boolean.TRUE.equals(snapshot.get("available"))) {
            String reason = snapshot.get("reason") instanceof String value ? value : "CAPABILITY_UNAVAILABLE";
            throw new CpApiException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "DIRECT_ATTACH_UNAVAILABLE",
                    "direct attach backend is unavailable: " + reason);
        }
        return snapshot;
    }

    /**
     * CP-side absorption of the Runtime's cold-start MXC probe timeout. The
     * second attempt is bounded (exactly one retry) and only fires for the
     * explicit {@code SANDBOX_PROBE_FAILED: probe timed out} reason, so an
     * unavailable backend or a missing executable keeps its original outcome.
     */
    private Map<String, Object> probeDirectAttachSnapshotWithRetry(String storageMode,
            String hostPath, String executionMode) {
        Map<String, Object> snapshot = probeDirectAttachSnapshot(storageMode, hostPath,
                executionMode);
        for (int attempt = 1; attempt < DIRECT_ATTACH_PROBE_ATTEMPTS
                && isTransientProbeTimeout(snapshot); attempt++) {
            logger.warn("DIRECT_ATTACH_PROBE_TRANSIENT_TIMEOUT executionMode={} attempt={} reason={}",
                    executionMode, attempt, snapshot.get("reason"));
            snapshot = probeDirectAttachSnapshot(storageMode, hostPath, executionMode);
        }
        return snapshot;
    }

    private boolean isTransientProbeTimeout(Map<String, Object> snapshot) {
        if (Boolean.TRUE.equals(snapshot.get("available"))) {
            return false;
        }
        Object reason = snapshot.get("reason");
        return reason instanceof String text && text.startsWith(SANDBOX_PROBE_TIMEOUT_REASON);
    }

    /**
     * Raw Runtime direct-attach capability projection. A reachable Runtime that
     * reports {@code available:false} is returned as-is (its {@code reason} is
     * preserved); only an unreachable Runtime, a non-2xx response, or invalid
     * JSON throws {@code DIRECT_ATTACH_PROBE_FAILED}.
     */
    private Map<String, Object> probeDirectAttachSnapshot(String storageMode, String hostPath,
            String executionMode) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(serviceToken);
            Map<String, String> body = Map.of(
                    "storageMode", storageMode,
                    // task-1164: the Runtime's path grammar rejects the canonical drive root `c:`
                    // (Rust `is_absolute()` is false there) with 400, which used to surface as
                    // 502 RUNTIME_UNAVAILABLE. Restore the root separator ONLY on this outbound
                    // hop; comparisons and stored values stay on PathKey.lexical.
                    "hostPath", PathKey.runtimeHostPath(hostPath),
                    "executionMode", executionMode);
            ResponseEntity<String> response = restTemplate.postForEntity(
                    runtimeUrl + "/internal/v1/runtime/capabilities/direct-attach/probe",
                    new HttpEntity<>(body, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                logger.error("DIRECT_ATTACH_PROBE_REJECTED executionMode={} status={}",
                        executionMode, response.getStatusCode());
                throw new CpApiException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "DIRECT_ATTACH_PROBE_FAILED",
                        "Runtime direct-attach probe was rejected");
            }
            final JsonNode root;
            try {
                root = objectMapper.readTree(response.getBody());
            } catch (JsonProcessingException e) {
                logger.error("DIRECT_ATTACH_PROBE_INVALID_RESPONSE executionMode={} reason={}",
                        executionMode, e.getMessage(), e);
                throw new CpApiException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "DIRECT_ATTACH_PROBE_FAILED",
                        "Runtime direct-attach probe returned invalid JSON");
            }
            return objectMapper.convertValue(root, new TypeReference<Map<String, Object>>() {});
        } catch (CpApiException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.error("DIRECT_ATTACH_PROBE_FAILED executionMode={} reason={}", executionMode, e.getMessage(), e);
            throw new CpApiException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "DIRECT_ATTACH_PROBE_FAILED",
                    "Runtime direct-attach probe failed");
        }
    }

    private String normalizeProfile(String profile) {
        String normalized = profile == null || profile.isBlank()
                ? "coding" : profile.trim().toLowerCase(java.util.Locale.ROOT);
        if (!ALLOWED_PROFILES.contains(normalized)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_PROFILE",
                    "profile must be one of: strict, coding, isolated");
        }
        return normalized;
    }

    private String normalizeImage(String image) {
        String normalized = image == null || image.isBlank() ? DEFAULT_IMAGE : image.trim();
        if (!ALLOWED_IMAGES.contains(normalized)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_IMAGE",
                    "image must be one of the allowlisted images: xihe/workspace:latest");
        }
        return normalized;
    }

    /** BL-174: owner ∪ workspace administration ({@code cap:workspace:admin}). */
    private void authorizeWorkspaceDelete(Workspace workspace, String actorId) {
        UUID actor = parseSubjectOrNull(actorId);
        if (actor != null
                && (memberships.isOwner(workspace.getId(), actor)
                        || authzContext.canWorkspaceAdmin(actor, workspace.getId()))) {
            return;
        }
        throw new CpApiException(
                org.springframework.http.HttpStatus.FORBIDDEN,
                "WORKSPACE_FORBIDDEN",
                "Workspace delete requires ownership or workspace administration");
    }

    /** BL-174 audit: who deleted whose workspace (no request body or secret is recorded). */
    private void recordWorkspaceDeleted(Workspace workspace, String actorId) {
        String owner = memberships.ownerOf(workspace.getId()).map(UUID::toString).orElse(null);
        boolean crossOwner = owner != null && !owner.equals(actorId);
        auditLogger.recordDurableChange(actorId, workspace.getId().toString(), "workspace_deleted",
                "workspace", workspace.getId().toString(),
                "actor=" + (actorId == null ? "unknown" : actorId)
                        + " owner=" + (owner == null ? "none" : owner)
                        + " crossOwner=" + crossOwner);
    }

    private static UUID parseSubjectOrNull(String subjectId) {
        try {
            return subjectId == null ? null : UUID.fromString(subjectId);
        } catch (IllegalArgumentException invalidSubject) {
            return null;
        }
    }

    /**
     * PLAN-0610 W4b: ownership is the {@code WS_OWNER} binding (V89 dropped
     * {@code workspaces.owner_id}). A malformed or unknown subject is the same 404 as "not the
     * owner" so existence never leaks. Still used by the update path; delete now uses
     * {@link #authorizeWorkspaceDelete(Workspace, String)} (BL-174).
     */
    private void ensureOwner(Workspace workspace, String ownerId) {
        UUID actor;
        try {
            actor = ownerId == null ? null : UUID.fromString(ownerId);
        } catch (IllegalArgumentException invalidOwner) {
            actor = null;
        }
        if (actor == null || !memberships.isOwner(workspace.getId(), actor)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
    }

    /**
     * Best-effort Runtime sandbox cleanup, invoked after the delete transaction
     * has committed. It never throws and never blocks rollback; failures are
     * recorded with an explicit code and reconciled later by the Runtime's
     * startup orphan cleanup.
     *
     * @return Runtime 枚举到的存活 jobId 集合；枚举失败/调用失败时为 {@code null}
     *         （调用方按 fail-closed 处理）
     */
    private Set<String> notifyRuntimeDeleteBestEffort(String workspaceId, String storageRef) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(serviceToken);
            Map<String, String> body = new LinkedHashMap<>();
            body.put("workspaceId", workspaceId);
            if (storageRef != null && !storageRef.isBlank()) {
                body.put("storageRef", storageRef);
            }
            ResponseEntity<String> response = restTemplate.postForEntity(
                    runtimeUrl + "/internal/v1/runtime/workspaces/delete",
                    new HttpEntity<>(body, headers),
                    String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                logger.error(
                        "RUNTIME_CLEANUP_FAILED workspaceId={} status={} (deferred to Runtime orphan reconciliation)",
                        workspaceId, response.getStatusCode());
                return null;
            }
            var root = objectMapper.readTree(response.getBody());
            if (root.path("jobsEnumerationFailed").asBoolean(false)) {
                return null;
            }
            Set<String> aliveJobIds = new LinkedHashSet<>();
            for (var node : root.path("jobIds")) {
                if (node.isTextual()) {
                    aliveJobIds.add(node.asText());
                }
            }
            return aliveJobIds;
        } catch (Exception e) {
            logger.error(
                    "RUNTIME_CLEANUP_FAILED workspaceId={} storageRef={} reason={} (deferred to Runtime orphan reconciliation)",
                    workspaceId, storageRef, e.getMessage(), e);
            return null;
        }
    }

    private void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    field + " is required");
        }
    }
}


