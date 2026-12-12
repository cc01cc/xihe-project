package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class CapabilityProjectionService {
    private final AuthzContext authzContext;
    private final AuthorizationGrantRepository grants;
    private final WorkspaceMembershipService memberships;
    private final WorkspaceRepository workspaces;
    public CapabilityProjectionService(AuthzContext authzContext,
                                       AuthorizationGrantRepository grants,
                                       WorkspaceMembershipService memberships,
                                       WorkspaceRepository workspaces) {
        this.authzContext = authzContext;
        this.grants = grants;
        this.memberships = memberships;
        this.workspaces = workspaces;
    }
    public record AtomView(String actionClass, String resource, List<AtomSource> sources) {
    }
    public record AtomSource(String source, String roleName, String scopeType, String scopeId,
                             String grantId) {
    }
    public record WorkspacePermissions(String workspaceId, String workspaceRole,
                                       boolean workspaceAdmin, List<AtomView> permissions) {
    }
    public record SelfPermissions(String userId, List<String> instanceCapabilities,
                                  List<AtomView> instancePermissions,
                                  List<WorkspacePermissions> workspaces) {
    }
    public CapabilitiesView capabilitiesFor(UUID userId) {
        if (userId == null) {
            return CapabilitiesView.NONE;
        }
        AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(userId);
        Set<UUID> adminWorkspaces = new LinkedHashSet<>();
        if (capabilities.workspaceAdminAll()) {
            for (WorkspaceMembershipService.WorkspaceRoleRef ref
                    : memberships.workspaceRolesOf(userId)) {
                adminWorkspaces.add(ref.workspaceId());
            }
        } else {
            adminWorkspaces.addAll(capabilities.workspaceAdminWorkspaces());
        }
        List<String> workspaceAdminOf = adminWorkspaces.stream()
                .map(UUID::toString)
                .sorted()
                .toList();
        return new CapabilitiesView(capabilities.isInstanceAdmin(), capabilities.isInstanceSuper(),
                workspaceAdminOf);
    }
    public List<String> instanceCapabilities(UUID userId) {
        if (userId == null) {
            return List.of();
        }
        AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(userId);
        return capabilities.authorities().stream()
                .map(CapabilityProjectionService::atomOfAuthority)
                .filter(atom -> atom != null)
                .sorted()
                .toList();
    }
    @Transactional(readOnly = true)
    public SelfPermissions permissionsFor(UUID userId) {
        if (userId == null) {
            return new SelfPermissions(null, List.of(), List.of(), List.of());
        }
        List<AtomView> instanceAtoms = atoms(grants.findScopedGrants(
                AuthzContext.SUBJECT_USER, userId, GrantSources.EVALUATION_SOURCES, null));
        List<WorkspacePermissions> workspaceViews = new ArrayList<>();
        for (WorkspaceMembershipService.WorkspaceRoleRef ref : memberships.workspaceRolesOf(userId)) {
            Map.Entry<UUID, WorkspaceMembershipService.WorkspaceRoleRef> entry =
                    Map.entry(ref.workspaceId(), ref);
            UUID workspaceId = entry.getKey();
            Workspace workspace = workspaces.findById(workspaceId).orElse(null);
            if (workspace == null || workspace.getDeletedAt() != null) {
                continue;
            }
            List<AuthorizationGrant> workspaceRows = grants.findScopedGrants(
                            AuthzContext.SUBJECT_USER, userId, GrantSources.EVALUATION_SOURCES,
                            workspaceId).stream()
                    .filter(row -> "workspace".equals(row.getScopeType()))
                    .toList();
            workspaceViews.add(new WorkspacePermissions(workspaceId.toString(),
                    entry.getValue().role().canonicalName(),
                    authzContext.canWorkspaceAdmin(userId, workspaceId),
                    atoms(workspaceRows)));
        }
        workspaceViews.sort(Comparator.comparing(WorkspacePermissions::workspaceId));
        return new SelfPermissions(userId.toString(), instanceCapabilities(userId), instanceAtoms,
                workspaceViews);
    }
    private static List<AtomView> atoms(List<AuthorizationGrant> rows) {
        Map<String, AtomView> grouped = new LinkedHashMap<>();
        for (AuthorizationGrant row : rows) {
            JsonNode permissions = row.getPermissions();
            if (permissions == null || !permissions.isArray() || permissions.isEmpty()) {
                continue;
            }
            JsonNode atom = permissions.get(0);
            String actionClass = atom.path("actionClass").asText(null);
            if (actionClass == null || actionClass.isBlank()) {
                continue;
            }
            String resource = atom.path("resource").asText(null);
            String effectiveResource = resource == null ? "*" : resource;
            AtomSource source = new AtomSource(row.getSource(), row.getRoleName(), row.getScopeType(),
                    row.getScopeId() == null ? null : row.getScopeId().toString(),
                    row.getId() == null ? null : row.getId().toString());
            String key = actionClass + '\u0000' + effectiveResource;
            AtomView existing = grouped.get(key);
            if (existing == null) {
                grouped.put(key, new AtomView(actionClass, effectiveResource, List.of(source)));
            } else {
                List<AtomSource> merged = new ArrayList<>(existing.sources());
                merged.add(source);
                grouped.put(key, new AtomView(actionClass, effectiveResource, List.copyOf(merged)));
            }
        }
        List<AtomView> atoms = new ArrayList<>(grouped.values());
        atoms.sort(Comparator.comparing(AtomView::actionClass).thenComparing(AtomView::resource));
        return atoms;
    }
    private static String atomOfAuthority(String authority) {
        if (authority == null || !authority.startsWith(PermissionAtomCatalog.AUTHORITY_PREFIX)) {
            return null;
        }
        return authority.substring(PermissionAtomCatalog.AUTHORITY_PREFIX.length());
    }
}
