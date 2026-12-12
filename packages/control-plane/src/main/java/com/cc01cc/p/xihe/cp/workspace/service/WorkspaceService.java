package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
@Service
public class WorkspaceService implements AuditFailOpenMetricSource {
    static final Logger logger = LoggerFactory.getLogger(WorkspaceService.class);
    /** Allowed sandbox security profiles for the initial ExecutionSpec. */
    static final java.util.Set<String> ALLOWED_PROFILES =
            java.util.Set.of("strict", "coding", "isolated");
    /** Allowed sandbox images (allowlist only). */
    static final java.util.Set<String> ALLOWED_IMAGES =
            java.util.Set.of("xihe/workspace:latest");
    static final String DEFAULT_IMAGE = "xihe/workspace:latest";
    static final String DEFAULT_EXECUTION_MODE = "docker";
    /**
     * The Runtime's MXC probe has its own 3 s budget. A cold `wxc-exec --probe`
     * can exceed it once under load, so CP retries only that transient timeout;
     * a persistent failure or a missing executable is still returned unchanged.
     */
    static final int DIRECT_ATTACH_PROBE_ATTEMPTS = 2;
    static final String SANDBOX_PROBE_TIMEOUT_REASON =
            "SANDBOX_PROBE_FAILED: probe timed out";
    final WorkspaceRepository workspaceRepository;
    /** Workspace creation is audited once per creation, under this action name. */
    static final String AUDIT_WORKSPACE_CREATED = "workspace_created";
    /** Resource type for the {@code workspace_created} row (matches {@code workspace_deleted}). */
    static final String RESOURCE_TYPE_WORKSPACE = "workspace";
    /** Fail-open counter — audit writes dropped by {@link #writeCreatedAudit}. */
    final java.util.concurrent.atomic.AtomicLong createdAuditFailures =
            new java.util.concurrent.atomic.AtomicLong();
    final WorkspaceRootRepository workspaceRootRepository;
    final WorkspaceMembershipService memberships;
    final WorkspaceExecutionSpecService executionSpecService;
    final RestClient restClient;
    final String runtimeUrl;
    final String runtimeInboundToken;
    final JobStateService jobStateService;
    final tools.jackson.databind.ObjectMapper objectMapper;
    final WorkspaceEventManager workspaceEventManager;
    final AuditLogger auditLogger;
    final AuthzContext authzContext;
    final jakarta.persistence.EntityManager entityManager;
    /**
     * The default <b>set</b> a new workspace is born with lives in
     * {@code agent-config.defaultParticipants}, read through the same chain the session roster uses
     * ({@code workspace-default > user > instance}; the workspace layer does not exist yet during
     * its own create). A set is <b>materialized</b>, never read through at decision time.
     */
    final com.cc01cc.p.xihe.cp.config.ConfigService configService;
    /**
     * {@code AgentPrincipalService} depends on this service, so a plain constructor
     * parameter would cycle ({@code OAuthCredentialService} / {@code ApiRequestTemplateService} are the
     * precedent for the {@link org.springframework.beans.factory.ObjectProvider} shape).
     */
    final org.springframework.beans.factory.ObjectProvider<AgentPrincipalService> agentPrincipals;
    /** The "already materialized here?" probe, so a re-run never overwrites a local row. */
    final com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository workspaceAgents;
    /** See {@link #scheduleDefaultAgentMaterialization} — REQUIRES_NEW is mandatory there. */
    final org.springframework.transaction.support.TransactionTemplate defaultBindingTransaction;
    /** Evict the nested-repos TTL cache when roots change. */
    @org.springframework.beans.factory.annotation.Autowired
    WorkspaceNestedReposCache nestedReposCache;
    /** CP→Runtime direct_attach 注册推送。 */
    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceClient runtimeWorkspaceClient;
    /** Optional lifecycle port so delete does not claim a terminal was released. */
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.workspace.WorkspaceTerminalLifecyclePort>
            terminalSandboxes;
    final WorkspaceAccessSupport access;
    final WorkspaceLifecycleSupport lifecycle;
    final WorkspaceCreationSupport creation;
    final WorkspaceRootSupport roots;
    final WorkspaceMaterializationSupport materialization;
    final WorkspaceProbeSupport probe;
    final WorkspaceEnvPolicy envPolicy;
    /**
     * The workspace-count gate. The workspace slice is reachable from the
     * multiuser read face only through repositories, so a direct constructor edge is safe.
     */
    final MultiuserUsageService multiuserUsage;
    public WorkspaceService(WorkspaceRepository workspaceRepository,
                            WorkspaceRootRepository workspaceRootRepository,
                            WorkspaceMembershipService memberships,
                            WorkspaceExecutionSpecService executionSpecService,
                            @Qualifier("runtimeCleanupRestClient") RestClient restClient,
                            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
                            @Value("${cp.runtime-inbound-token:}") String runtimeInboundToken,
                            JobStateService jobStateService,
                            tools.jackson.databind.ObjectMapper objectMapper,
                            WorkspaceEventManager workspaceEventManager,
                            AuditLogger auditLogger,
                            AuthzContext authzContext,
                            jakarta.persistence.EntityManager entityManager,
                            com.cc01cc.p.xihe.cp.config.ConfigService configService,
                            org.springframework.beans.factory.ObjectProvider<AgentPrincipalService> agentPrincipals,
                            com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository workspaceAgents,
                            org.springframework.transaction.PlatformTransactionManager transactionManager,
                            WorkspaceEnvPolicy envPolicy,
                            MultiuserUsageService multiuserUsage) {
        this.workspaceRepository = workspaceRepository;
        this.workspaceRootRepository = workspaceRootRepository;
        this.memberships = memberships;
        this.executionSpecService = executionSpecService;
        this.restClient = restClient;
        this.runtimeUrl = runtimeUrl;
        this.runtimeInboundToken = runtimeInboundToken;
        this.jobStateService = jobStateService;
        this.objectMapper = objectMapper;
        this.workspaceEventManager = workspaceEventManager;
        this.auditLogger = auditLogger;
        this.authzContext = authzContext;
        this.entityManager = entityManager;
        this.configService = configService;
        this.agentPrincipals = agentPrincipals;
        this.workspaceAgents = workspaceAgents;
        // The materialization runs in an afterCommit callback, where the outer transaction is
        // already committed but its resources are still bound to the thread. REQUIRED would "join"
        // that finished transaction and fail with Hibernate's "no transaction is in progress".
        // REQUIRES_NEW suspends them and opens a real one.
        this.defaultBindingTransaction =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        this.defaultBindingTransaction.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.access = new WorkspaceAccessSupport(this);
        this.lifecycle = new WorkspaceLifecycleSupport(this);
        this.creation = new WorkspaceCreationSupport(this);
        this.roots = new WorkspaceRootSupport(this);
        this.materialization = new WorkspaceMaterializationSupport(this);
        this.probe = new WorkspaceProbeSupport(this);
        this.envPolicy = envPolicy;
        this.multiuserUsage = multiuserUsage;
    }

    Workspace createWorkspaceLocked(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<WorkspaceRoot> validatedRoots, String defaultRootPath,
            String executionMode, String idempotencyKey, String requestHash,
            WorkspaceEnvDeclaration runtimeEnv) {
        this.lifecycle.requireNonBlank(name, "name");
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
        // The creator is the owner through the WS_OWNER workspace-scope binding — the only owner
        // fact there is.
        memberships.assign(workspace.getId(), UUID.fromString(ownerId), WorkspaceRole.OWNER,
                UUID.fromString(ownerId));
        // Every declared root gets its own stable UUID; position is display order only.
        for (WorkspaceRoot root : validatedRoots) {
            root.setId(UUID.randomUUID());
            root.setWorkspaceId(workspace.getId());
            root.setCreatedBy("user:" + ownerId);
            workspaceRootRepository.save(root);
        }
        WorkspaceRoot defaultRoot = selectDefaultRoot(validatedRoots, defaultRootPath);
        if (defaultRoot != null) {
            workspace.setDefaultWorkingRootId(defaultRoot.getId());
            workspace.setHostPath(defaultRoot.getHostPath());
            workspace.setAccess(defaultRoot.getAccess());
            workspace = workspaceRepository.save(workspace);
        }
        String initialSpec = "docker".equals(executionMode)
                ? "{\"image\":\"" + image + "\",\"profile\":\"" + profile + "\"}"
                : "{}";
        if (runtimeEnv != null) {
            initialSpec = runtimeEnv.mergeIntoSandboxSpec(initialSpec);
        }
        executionSpecService.createExecutionSpec(workspace.getId().toString(), initialSpec, ownerId, "create");
        // A default SET is materialized, never read through at decision
        // time. The rows this writes are the workspace's own truth from here on — removable and
        // extendable per workspace — and a later edit to the upper default only affects workspaces
        // created after it.
        this.materialization.scheduleDefaultAgentMaterialization(workspace.getId(), ownerId);
        // 事务提交后把 hostPath + roots 登记到 Runtime；
        // best-effort，失败不阻断 create（发现面/根操作会懒重试或全量重推）。
        Workspace registeredWorkspace = workspace;
        List<WorkspaceRoot> registeredRoots = validatedRoots;
        this.roots.scheduleAfterCommit(() -> this.roots.pushWorkspaceRegistration(registeredWorkspace, registeredRoots));
        this.creation.writeCreatedAudit(ownerId, workspace, storageMode, executionMode, validatedRoots.size());
        logger.info("Workspace created: id={} name={} storageRef={} storageMode={} executionMode={} profile={} image={} roots={}",
                workspace.getId(), workspace.getName(), workspace.getStorageRef(),
                storageMode, executionMode, profile, image, validatedRoots.size());
        return workspace;
    }

    private static WorkspaceRoot selectDefaultRoot(List<WorkspaceRoot> roots,
                                                   String defaultRootPath) {
        if (roots == null || roots.isEmpty()) {
            return null;
        }
        if (defaultRootPath == null || defaultRootPath.isBlank()) {
            if (roots.size() == 1) {
                return roots.get(0);
            }
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DEFAULT_WORKING_ROOT_REQUIRED",
                    "A multi-root workspace must name defaultRootPath explicitly");
        }
        for (WorkspaceRoot root : roots) {
            if (PathKey.sameLexical(root.getHostPath(), defaultRootPath)) {
                return root;
            }
        }
        throw new CpApiException(
                org.springframework.http.HttpStatus.BAD_REQUEST,
                "DEFAULT_WORKING_ROOT_INVALID",
                "defaultRootPath does not match a declared root");
    }

    // ---------------------------------------------------------------- multi-root

    /**
     * 声明根路径解析：绝对路径原样归一化；相对路径按 Workspace hostPath 解析为绝对路径。
     *
     * <p>盘符根的存储值是 {@code "c:"}，直接 {@code Path.of("c:").resolve("sub")} 会得到
     * drive-relative 的 {@code "c:sub"}，跟着进程 cwd 走；{@code Path.of("d:").isAbsolute()}
     * 在 Java 侧也是 false。所以入参先走 {@link PathKey#runtimeHostPath(String)} 变成 {@code "c:/"}
     * 形态再判定与 resolve，盘符根结果再补一次分隔符。非盘符根的出站值逐字节不变，因此不改变
     * {@link PathKey#lexical(String)} 的语义。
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
        // 其余情况严格保留既有形态（非盘符根路径的出站字节逐字节不变）。
        return isDriveRoot(primaryPath) ? toForwardSlash(resolved.toString()) : resolved.toString();
    }
    /** Runtime 只认 {@code <letter>:/} 作盘符根；非盘符根一律原样返回。 */
    static String driveRootForm(String resolved) {
        return isDriveRoot(resolved) ? PathKey.runtimeHostPath(PathKey.lexical(resolved)) : resolved;
    }
    static boolean isDriveRoot(String value) {
        if (value == null) {
            return false;
        }
        String lexical = PathKey.lexical(value);
        return lexical != null && lexical.length() == 2 && Character.isLetter(lexical.charAt(0))
                && lexical.charAt(1) == ':';
    }
    static String toForwardSlash(String value) {
        return value.replace('\\', '/');
    }

    /**
     * The account's first active workspace, or empty.
     *
     * <p>This is <b>read-only</b>: a fresh account starts empty and the user creates the first
     * workspace explicitly ({@code POST /api/v1/workspaces}), so all workspaces have an explicit
     * creator (WS_OWNER).</p>
     *
     * <p>{@link #findCurrentWorkspace(String)} shares this implementation: the resolved "current"
     * workspace and the auth-response {@code workspaceId} must never disagree.</p>
     */
    @Transactional(readOnly = true)
    public Optional<Workspace> firstActiveWorkspace(String userId) { return this.access.firstActiveWorkspace(userId); }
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
        return this.creation.createWorkspace(name, description, ownerId, profile, image, storageMode,
                hostPath, executionMode, idempotencyKey, null);
    }
    @Transactional
    public Workspace createWorkspaceWithRuntimeEnv(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            String executionMode, String idempotencyKey, WorkspaceEnvDeclaration runtimeEnv) {
        return this.creation.createWorkspace(name, description, ownerId, profile, image, storageMode,
                hostPath, executionMode, idempotencyKey, runtimeEnv);
    }
    @Transactional
    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String executionMode, String idempotencyKey) {
        return this.creation.createWorkspace(name, description, ownerId, profile, image, storageMode,
                hostPath, roots, executionMode, idempotencyKey, null);
    }
    @Transactional
    public Workspace createWorkspaceWithRuntimeEnv(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String executionMode, String idempotencyKey,
            WorkspaceEnvDeclaration runtimeEnv) {
        return this.creation.createWorkspace(name, description, ownerId, profile, image, storageMode,
                hostPath, roots, executionMode, idempotencyKey, runtimeEnv);
    }

    /**
     * Create with an explicit default working root. The controller calls this overload
     * only when the request named {@code defaultRootPath}, so existing callers keep their exact
     * overload shape.
     */
    @Transactional
    public Workspace createWorkspaceWithRuntimeEnv(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String defaultRootPath, String executionMode,
            String idempotencyKey, WorkspaceEnvDeclaration runtimeEnv) {
        return this.creation.createWorkspace(name, description, ownerId, profile, image, storageMode,
                hostPath, roots, defaultRootPath, executionMode, idempotencyKey, runtimeEnv);
    }
    @Transactional(readOnly = true)
    public Optional<Workspace> findCurrentWorkspace(String userId) { return this.access.findCurrentWorkspace(userId); }
    @Transactional(readOnly = true)
    public Workspace getWorkspace(String id) { return this.access.getWorkspace(id); }
    @Transactional(readOnly = true)
    public List<Workspace> getWorkspacesByUser(String userId) { return this.access.getWorkspacesByUser(userId); }
    /**
     * Number of active workspaces the user belongs to. Reuses
     * the same query the fallback resolution uses, so "is the fallback
     * unambiguous?" and "what would the fallback be?" can never disagree.
     */
    @Transactional(readOnly = true)
    public int countActiveMemberWorkspaces(String userId) { return this.access.countActiveMemberWorkspaces(userId); }
    @Transactional(readOnly = true)
    public Workspace requireActiveWorkspace(String workspaceId) { return this.access.requireActiveWorkspace(workspaceId); }
    @Transactional(readOnly = true)
    public Optional<Workspace> findActiveWorkspace(String workspaceId) { return this.access.findActiveWorkspace(workspaceId); }
    @Transactional(readOnly = true)
    public Workspace requireAccessibleWorkspace(String workspaceId, String userId) { return this.access.requireAccessibleWorkspace(workspaceId, userId); }
    /**
     * Request-context workspace access. Unlike
     * {@link #requireAccessibleWorkspace(String, String)} this hides existence
     * behind the same 403 the tenant header contract uses.
     */
    @Transactional(readOnly = true)
    public String requireContextWorkspace(String workspaceId, String userId) { return this.access.requireContextWorkspace(workspaceId, userId); }
    /**
     * Membership is one fact ({@link WorkspaceMembershipService} over
     * {@code grant_preset_bindings}); the tenant gate and the member API all read it here rather
     * than a separate membership table.
     */
    @Transactional(readOnly = true)
    public boolean isWorkspaceMember(String workspaceId, String userId) { return this.access.isWorkspaceMember(workspaceId, userId); }
    /**
     * Entry-layer access gate for the OAuth orchestration
     * entries: lookup ignores deletedAt and any member passes; failures
     * keep the {@code workspace_not_found} / {@code workspace_forbidden} codes that the OAuth
     * entry maps to its 400/401 responses. OAuth's credential service itself does not
     * touch Workspace data.
     *
     * <p>"Owner" and "member" are the same fact now — the {@code WS_OWNER} /
     * {@code WS_EDITOR} / {@code WS_VIEWER} binding — so this is a single seam read; there is no
     * owner column to consult.</p>
     */
    @Transactional(readOnly = true)
    public void requireOwnerOrMemberAccess(String workspaceId, String userId) { this.access.requireOwnerOrMemberAccess(workspaceId, userId); }
    /**
     * The {@code ownerId} the workspace wire view reports. It is derived from the earliest-granted
     * {@code WS_OWNER} binding (the creator unless ownership was handed over). {@code null} only for
     * a workspace that somehow has no owner binding.
     */
    @Transactional(readOnly = true)
    public String ownerIdOf(UUID workspaceId) { return this.access.ownerIdOf(workspaceId); }
    @Transactional(readOnly = true)
    public String resolveWorkspaceRole(String workspaceId, String userId) { return this.access.resolveWorkspaceRole(workspaceId, userId); }
    @Transactional
    public Workspace updateWorkspace(String workspaceId, String ownerId, String name, String description) {
        return this.lifecycle.updateWorkspace(workspaceId, ownerId, name, description, null);
    }
    @Transactional
    public Workspace updateWorkspace(String workspaceId, String ownerId, String name, String description,
            WorkspaceEnvDeclaration runtimeEnv) {
        return this.lifecycle.updateWorkspace(workspaceId, ownerId, name, description, runtimeEnv);
    }

    /** Rebind the Workspace default working root; only subsequent Runs observe it. */
    @Transactional
    public Workspace updateWorkspace(String workspaceId, String ownerId, String name, String description,
            WorkspaceEnvDeclaration runtimeEnv, String defaultWorkingRootId) {
        Workspace workspace = this.lifecycle.updateWorkspace(workspaceId, ownerId, name, description,
                runtimeEnv);
        if (defaultWorkingRootId != null && !defaultWorkingRootId.isBlank()) {
            this.roots.setDefaultRoot(workspaceId, defaultWorkingRootId, ownerId);
        }
        return workspace;
    }
    @Transactional
    public Workspace changeExecutionMode(String workspaceId, String actorId, boolean admin,
            String executionMode) { return this.lifecycle.changeExecutionMode(workspaceId, actorId, admin, executionMode); }
    /**
     * Logical delete is authorized by <b>capability</b>, not by ownership alone.
     *
     * <p>Two sufficient conditions: the caller is the workspace's {@code WS_OWNER}, or the caller
     * administers the workspace — {@code cap:workspace:admin} at instance scope or at this
     * workspace's scope, or {@code cap:instance:admin}
     * ({@link AuthzContext#canWorkspaceAdmin(UUID, UUID)}). In practice this union is "holds
     * {@code cap:workspace:admin} for this workspace": the {@code WS_OWNER} role's atom set already
     * contains {@code workspace:admin}.</p>
     *
     * <p>The content {@code delete} atom is deliberately not accepted: it is a content operation
     * (delete a file, delete a tool product), and accepting it here would let every {@code WS_EDITOR}
     * member delete the whole workspace. Workspace lifecycle is a workspace-administration question,
     * not a content question.</p>
     *
     * <p>Denial keeps the existing {@code 403 WORKSPACE_FORBIDDEN} contract (no new error code). The
     * audit row records {@code actor} / {@code owner} / {@code crossOwner} so a cross-owner
     * administrative delete is distinguishable from an owner's self-service delete. The delete itself
     * is unchanged: soft delete ({@code deleted_at}), WorkspaceStorage untouched, Runtime notification
     * after commit, best-effort.</p>
     */
    @Transactional
    public Workspace deleteWorkspace(String workspaceId, String actorId) { return this.lifecycle.deleteWorkspace(workspaceId, actorId); }
    /**
     * The materialization pass itself (see {@link #scheduleDefaultAgentMaterialization}). Reads the
     * committed configuration and writes one {@code REQUIRES_NEW} transaction per entry, so a single
     * refusal cannot undo the bindings that were written before it. Idempotent per binding row: an
     * existing local row is <b>never</b> rewritten — after creation the local rows are the only source
     * of truth.
     *
     * <p>Public so a test can drive the same pass twice (idempotency and the
     * "upper default changed, existing workspace unchanged" reverse proof); production reaches it
     * exclusively through the after-commit schedule of {@code createWorkspace}.</p>
     *
     * @return the number of binding rows written (0 when nothing is configured or everything landed)
     */
    public int materializeDefaultAgents(UUID workspaceId, String ownerId) { return this.materialization.materializeDefaultAgents(workspaceId, ownerId); }
    public long createdAuditFailureCount() { return this.creation.createdAuditFailureCount(); }

    @Override
    public String auditFailOpenComponent() {
        return "workspace_created";
    }

    @Override
    public long auditFailOpenFailureCount() {
        return createdAuditFailureCount();
    }
    /**
     * Add a root to an existing workspace.  The root is available immediately;
     * the shadow repo is created lazily on first checkpoint capture.
     */
    @Transactional
    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias) {
        return this.roots.addRoot(workspaceId, actorId, path, alias, null);
    }

    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias,
                                 String access) {
        return this.roots.addRoot(workspaceId, actorId, path, alias, access);
    }
    /**
     * Soft-delete a root.  Shadow repo is archived in-place; historical slices
     * are frozen-readable but execute-revert is rejected with 409 ROOT_DELETED.
     *
     * <p>The Workspace default root is protected only while it is the current default
     * ({@code 409 DEFAULT_WORKING_ROOT_IN_USE}); an unarchived Session override and a non-terminal
     * Run snapshot also block deletion. A historical root id equal to the Workspace id has no
     * special protection. Once released, the root is soft-deleted and future captures stop.</p>
     */
    @Transactional
    public void deleteRoot(String workspaceId, String rootId, String actorId) { this.roots.deleteRoot(workspaceId, rootId, actorId); }
    /**
     * 发现面懒重试入口。仅 direct_attach + hostPath 形态会推送；
     * managed 工作区返回 false（有界懒重试不得改变托管路径语义）。
     */
    public boolean registerWorkspaceWithRuntimeBestEffort(String workspaceId) { return this.roots.registerWorkspaceWithRuntimeBestEffort(workspaceId); }
    /**
     * Patch a root's alias or position.  Position change triggers sequential
     * shift of sibling roots (soft-deleted rows do not participate).
     */
    @Transactional
    public WorkspaceRoot patchRoot(String workspaceId, String rootId, String actorId,
                                   String alias, Integer position) {
        return this.roots.patchRoot(workspaceId, rootId, actorId, alias, position, null);
    }

    public WorkspaceRoot patchRoot(String workspaceId, String rootId, String actorId,
                                   String alias, Integer position, String access) {
        return this.roots.patchRoot(workspaceId, rootId, actorId, alias, position, access);
    }
    @Transactional(readOnly = true)
    public List<WorkspaceRoot> listRoots(String workspaceId) { return this.roots.listRoots(workspaceId); }
    public Map<String, Object> capabilitySnapshot(Workspace workspace) { return this.probe.capabilitySnapshot(workspace); }
    /**
     * Public capability preflight. Reuses the Workspace
     * storage/execution/host-path normalization, but a reachable Runtime that
     * reports {@code available:false} is a valid result returned with its
     * {@code reason} rather than a 503. Only an unreachable Runtime or invalid
     * JSON maps to {@code 502 RUNTIME_UNAVAILABLE}.
     */
    public Map<String, Object> preflightDirectAttach(String storageMode, String hostPath,
            String executionMode) { return this.probe.preflightDirectAttach(storageMode, hostPath, executionMode); }
}
