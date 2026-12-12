package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomLabels;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.GrantabilityGuard;
import com.cc01cc.p.xihe.cp.policy.AgentBindingAtomPolicy;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class AgentPrincipalPresetBindingService {
    private static final Logger logger = LoggerFactory.getLogger(AgentPrincipalPresetBindingService.class);
    static final String RESOURCE_TYPE = "role_binding";
    static final String AUDIT_BIND = "agent_principal_role_bind";
    static final String AUDIT_UNBIND = "agent_principal_role_unbind";
    static final int ATOM_SUMMARY_LIMIT = 12;
    private final GrantPresetBindingRepository bindings;
    private final GrantPresetRepository roles;
    private final GrantPresetAtomRepository permissions;
    private final AgentPrincipalRepository principals;
    private final WorkspaceRepository workspaces;
    private final PresetGrantMaterializer materializer;
    private final AuditLogger audit;
    private final GrantabilityGuard grantability;
    private final AgentBindingAtomPolicy atomPolicy;
    private final InstanceOwnerRepository owners;
    public AgentPrincipalPresetBindingService(GrantPresetBindingRepository bindings,
                                            GrantPresetRepository roles,
                                            GrantPresetAtomRepository permissions,
                                            AgentPrincipalRepository principals,
                                            WorkspaceRepository workspaces,
                                            PresetGrantMaterializer materializer,
                                            AuditLogger audit,
                                            GrantabilityGuard grantability,
                                            AgentBindingAtomPolicy atomPolicy,
                                            InstanceOwnerRepository owners) {
        this.bindings = bindings;
        this.roles = roles;
        this.permissions = permissions;
        this.principals = principals;
        this.workspaces = workspaces;
        this.materializer = materializer;
        this.audit = audit;
        this.grantability = grantability;
        this.atomPolicy = atomPolicy;
        this.owners = owners;
    }
    public record AgentRoleBindingView(UUID bindingId, UUID principalId, UUID roleId, String name,
                                       String displayName, String description, String scopeType,
                                       UUID scopeId, String scopeName, boolean isSeed, int atomCount,
                                       List<String> atoms, UUID grantedBy, Instant grantedAt) {
    }
    @Transactional(readOnly = true)
    public List<AgentRoleBindingView> list(UUID principalId, String locale) {
        return viewOf(bindings.findBySubjectTypeAndSubjectId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId), locale);
    }
    @Transactional
    public AgentRoleBindingView bind(UUID principalId, UUID roleId, UUID actorUserId,
                                     UUID authWorkspaceId, boolean instanceTier,
                                     java.util.function.Predicate<UUID> canManageWorkspace,
                                     String locale) {
        owners.lockSingleton().orElseGet(() -> owners.save(new InstanceOwner()));
        GrantPreset role = roles.findByIdForUpdate(roleId).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND", "Role not found"));
        atomPolicy.assertAgentBindable(roleId);
        AccessScope scope = deriveScope(authWorkspaceId, instanceTier, canManageWorkspace);
        String auditWorkspaceId = scope.id() == null ? null : scope.id().toString();
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .filter(found -> found.getDisabledAt() == null)
                .orElseThrow(AgentPrincipalPresetBindingService::principalNotFound);
        atomPolicy.assertWithinCap(principal.getId(), roleId, scope.id());
        grantability.assertAgentTemplateGrantable(permissions.findByIdRoleId(roleId).stream()
                .map(GrantPresetAtom::actionClass)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new)),
                scope);
        boolean duplicate = bindings.findBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId).stream()
                .anyMatch(row -> roleId.equals(row.getRoleId())
                        && scope.type().equals(row.getScopeType())
                        && Objects.equals(scope.id(), row.getScopeId()));
        if (duplicate) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_BINDING_EXISTS",
                    "this agent principal already has that role binding in that scope");
        }
        GrantPresetBinding row = new GrantPresetBinding(roleId,
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, scope.type(), scope.id(), actorUserId);
        row.setId(UUID.randomUUID());
        row.setGrantedAt(Instant.now());
        row.setSeed(false);
        GrantPresetBinding saved = bindings.saveAndFlush(row);
        materializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorUserId, auditWorkspaceId);
        audit.recordDurableChange(actorUserId.toString(), auditWorkspaceId, AUDIT_BIND, RESOURCE_TYPE,
                saved.getId().toString(), auditDetail(roleId, saved.getId(), principalId, "bound"));
        logger.info("[POLICY] event=agent_principal_role_bind principalId={} roleId={} scope={}:{} actor={}",
                principalId, roleId, scope.type(), scope.id(), actorUserId);
        return viewOf(saved, role, locale);
    }
    @Transactional
    public void unbind(UUID principalId, UUID bindingId, UUID actorUserId, String auditWorkspaceId,
                       boolean instanceTier, java.util.function.Predicate<UUID> canManageWorkspace) {
        GrantPresetBinding peek = bindings.findById(bindingId)
                .filter(candidate -> GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(
                        candidate.getSubjectType()))
                .filter(candidate -> principalId.equals(candidate.getSubjectId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ROLE_BINDING_NOT_FOUND",
                        "Role binding not found"));
        owners.lockSingleton().orElseGet(() -> owners.save(new InstanceOwner()));
        roles.findByIdForUpdate(peek.getRoleId()).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND", "Role not found"));
        GrantPresetBinding row = bindings.findById(bindingId)
                .filter(candidate -> GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(
                        candidate.getSubjectType()))
                .filter(candidate -> principalId.equals(candidate.getSubjectId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ROLE_BINDING_NOT_FOUND",
                        "Role binding not found"));
        if (AccessScope.WORKSPACE.equals(row.getScopeType()) && !instanceTier
                && (row.getScopeId() == null || !canManageWorkspace.test(row.getScopeId()))) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_WORKSPACE_AGENTS is required in this binding's workspace");
        }
        if (row.isSeed()) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_BINDING_IMMUTABLE",
                    "a seed binding (created by default grants) cannot be removed from an agent principal");
        }
        bindings.delete(row);
        bindings.flush();
        String rowWorkspaceId = AccessScope.WORKSPACE.equals(row.getScopeType()) && row.getScopeId() != null
                ? row.getScopeId().toString() : auditWorkspaceId;
        materializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorUserId, rowWorkspaceId);
        audit.recordDurableChange(actorUserId.toString(), rowWorkspaceId, AUDIT_UNBIND, RESOURCE_TYPE,
                bindingId.toString(), auditDetail(row.getRoleId(), bindingId, principalId, "unbound"));
        logger.info("[POLICY] event=agent_principal_role_unbind principalId={} bindingId={} actor={}",
                principalId, bindingId, actorUserId);
    }
    public AgentPrincipal requirePrincipal(UUID principalId) {
        AgentPrincipal principal = principals.findById(principalId)
                .orElseThrow(AgentPrincipalPresetBindingService::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw principalNotFound();
        }
        return principal;
    }
    public void requireWorkspace(UUID workspaceId) {
        if (workspaces.findById(workspaceId).isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found");
        }
    }
    private AccessScope deriveScope(UUID authWorkspaceId, boolean instanceTier,
                                    java.util.function.Predicate<UUID> canManageWorkspace) {
        if (authWorkspaceId == null) {
            if (!instanceTier) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "binding at the instance scope requires MANAGE_AGENT_PRINCIPALS");
            }
            return AccessScope.instance();
        }
        if (!instanceTier && !canManageWorkspace.test(authWorkspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_WORKSPACE_AGENTS in the authorizing workspace is required");
        }
        requireWorkspace(authWorkspaceId);
        return AccessScope.workspace(authWorkspaceId);
    }
    private static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }
    private List<AgentRoleBindingView> viewOf(List<GrantPresetBinding> rows, String locale) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, GrantPreset> byId = new LinkedHashMap<>();
        for (GrantPreset role : roles.findAllById(rows.stream().map(GrantPresetBinding::getRoleId).toList())) {
            byId.put(role.getId(), role);
        }
        List<AgentRoleBindingView> views = new ArrayList<>(rows.size());
        for (GrantPresetBinding row : rows) {
            GrantPreset role = byId.get(row.getRoleId());
            if (role != null) {
                views.add(viewOf(row, role, locale));
            }
        }
        return views;
    }
    private AgentRoleBindingView viewOf(GrantPresetBinding row, GrantPreset role, String locale) {
        List<String> atomNames = new ArrayList<>();
        for (GrantPresetAtom permission : permissions.findByIdRoleId(role.getId())) {
            if (permission.actionClass() != null && !atomNames.contains(permission.actionClass())) {
                atomNames.add(permission.actionClass());
            }
        }
        atomNames.sort(String::compareTo);
        int atomCount = atomNames.size();
        List<String> summary = new ArrayList<>();
        for (String atom : atomNames) {
            if (summary.size() >= ATOM_SUMMARY_LIMIT) {
                break;
            }
            summary.add(PermissionAtomLabels.label(atom, locale));
        }
        String scopeName = AccessScope.WORKSPACE.equals(row.getScopeType()) && row.getScopeId() != null
                ? workspaces.findById(row.getScopeId()).map(workspace -> workspace.getName()).orElse(null)
                : null;
        return new AgentRoleBindingView(row.getId(), row.getSubjectId(), row.getRoleId(), role.getName(),
                role.getDisplayName(), role.getDescription(), row.getScopeType(), row.getScopeId(),
                scopeName, row.isSeed(), atomCount, List.copyOf(summary), row.getGrantedBy(),
                row.getGrantedAt());
    }
    private static String auditDetail(UUID roleId, UUID bindingId, UUID principalId, String result) {
        return "{\"roleId\":\"" + roleId + "\",\"bindingId\":\"" + bindingId
                + "\",\"principalId\":\"" + principalId + "\",\"result\":\"" + result + "\"}";
    }
}
