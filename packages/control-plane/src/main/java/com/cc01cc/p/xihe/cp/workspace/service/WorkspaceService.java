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
    static final java.util.Set<String> ALLOWED_PROFILES =
            java.util.Set.of("strict", "coding", "isolated");
    static final java.util.Set<String> ALLOWED_IMAGES =
            java.util.Set.of("xihe/workspace:latest");
    static final String DEFAULT_IMAGE = "xihe/workspace:latest";
    static final String DEFAULT_EXECUTION_MODE = "docker";
    static final int DIRECT_ATTACH_PROBE_ATTEMPTS = 2;
    static final String SANDBOX_PROBE_TIMEOUT_REASON =
            "SANDBOX_PROBE_FAILED: probe timed out";
    final WorkspaceRepository workspaceRepository;
    static final String AUDIT_WORKSPACE_CREATED = "workspace_created";
    static final String RESOURCE_TYPE_WORKSPACE = "workspace";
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
    final com.cc01cc.p.xihe.cp.config.ConfigService configService;
    final org.springframework.beans.factory.ObjectProvider<AgentPrincipalService> agentPrincipals;
    final com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository workspaceAgents;
    final org.springframework.transaction.support.TransactionTemplate defaultBindingTransaction;
    @org.springframework.beans.factory.annotation.Autowired
    WorkspaceNestedReposCache nestedReposCache;
    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceClient runtimeWorkspaceClient;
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
        memberships.assign(workspace.getId(), UUID.fromString(ownerId), WorkspaceRole.OWNER,
                UUID.fromString(ownerId));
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
        this.materialization.scheduleDefaultAgentMaterialization(workspace.getId(), ownerId);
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
        return isDriveRoot(primaryPath) ? toForwardSlash(resolved.toString()) : resolved.toString();
    }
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
    @Transactional(readOnly = true)
    public Optional<Workspace> firstActiveWorkspace(String userId) { return this.access.firstActiveWorkspace(userId); }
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
    @Transactional(readOnly = true)
    public int countActiveMemberWorkspaces(String userId) { return this.access.countActiveMemberWorkspaces(userId); }
    @Transactional(readOnly = true)
    public Workspace requireActiveWorkspace(String workspaceId) { return this.access.requireActiveWorkspace(workspaceId); }
    @Transactional(readOnly = true)
    public Optional<Workspace> findActiveWorkspace(String workspaceId) { return this.access.findActiveWorkspace(workspaceId); }
    @Transactional(readOnly = true)
    public Workspace requireAccessibleWorkspace(String workspaceId, String userId) { return this.access.requireAccessibleWorkspace(workspaceId, userId); }
    @Transactional(readOnly = true)
    public String requireContextWorkspace(String workspaceId, String userId) { return this.access.requireContextWorkspace(workspaceId, userId); }
    @Transactional(readOnly = true)
    public boolean isWorkspaceMember(String workspaceId, String userId) { return this.access.isWorkspaceMember(workspaceId, userId); }
    @Transactional(readOnly = true)
    public void requireOwnerOrMemberAccess(String workspaceId, String userId) { this.access.requireOwnerOrMemberAccess(workspaceId, userId); }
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
    @Transactional
    public Workspace deleteWorkspace(String workspaceId, String actorId) { return this.lifecycle.deleteWorkspace(workspaceId, actorId); }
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
    @Transactional
    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias) {
        return this.roots.addRoot(workspaceId, actorId, path, alias, null);
    }
    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias,
                                 String access) {
        return this.roots.addRoot(workspaceId, actorId, path, alias, access);
    }
    @Transactional
    public void deleteRoot(String workspaceId, String rootId, String actorId) { this.roots.deleteRoot(workspaceId, rootId, actorId); }
    public boolean registerWorkspaceWithRuntimeBestEffort(String workspaceId) { return this.roots.registerWorkspaceWithRuntimeBestEffort(workspaceId); }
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
    public Map<String, Object> preflightDirectAttach(String storageMode, String hostPath,
            String executionMode) { return this.probe.preflightDirectAttach(storageMode, hostPath, executionMode); }
}
