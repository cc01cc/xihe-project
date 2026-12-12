package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class AuthzContext {
    private static final Logger logger = LoggerFactory.getLogger(AuthzContext.class);
    public static final String SUBJECT_USER = "user";
    private static final Capabilities EMPTY = new Capabilities(Set.of(), false, Set.of());
    public record Capabilities(Set<String> authorities, boolean workspaceAdminAll,
                               Set<UUID> workspaceAdminWorkspaces) {
        public boolean isInstanceSuper() {
            return authorities.contains(PermissionAtomCatalog.authorityOf(
                    PermissionAtomCatalog.CAP_INSTANCE_SUPER));
        }
        public boolean isInstanceAdmin() {
            return authorities.contains(PermissionAtomCatalog.authorityOf(
                    PermissionAtomCatalog.CAP_INSTANCE_ADMIN));
        }
        public boolean canWorkspaceAdmin(UUID workspaceId) {
            return workspaceAdminAll
                    || (workspaceId != null && workspaceAdminWorkspaces.contains(workspaceId));
        }
        public boolean holdsCapability(String atom, UUID workspaceId) {
            return switch (atom) {
                case PermissionAtomCatalog.CAP_INSTANCE_SUPER ->
                        authorities.contains(PermissionAtomCatalog.authorityOf(
                                PermissionAtomCatalog.CAP_INSTANCE_SUPER));
                case PermissionAtomCatalog.CAP_INSTANCE_ADMIN ->
                        authorities.contains(PermissionAtomCatalog.authorityOf(
                                PermissionAtomCatalog.CAP_INSTANCE_ADMIN));
                case PermissionAtomCatalog.CAP_WORKSPACE_ADMIN -> workspaceId == null
                        ? workspaceAdminAll() : canWorkspaceAdmin(workspaceId);
                default -> false;
            };
        }
    }
    private record Cached(Capabilities capabilities, long expiresAtNanos) {
    }
    private final GrantPresetBindingRepository bindingRepository;
    private final GrantPresetAtomRepository permissionRepository;
    private final ConcurrentHashMap<UUID, Cached> cache = new ConcurrentHashMap<>();
    private final long ttlNanos;
    public AuthzContext(GrantPresetBindingRepository bindingRepository,
                        GrantPresetAtomRepository permissionRepository,
                        @Value("${cp.capability-cache-ttl-ms:30000}") long ttlMs) {
        this.bindingRepository = bindingRepository;
        this.permissionRepository = permissionRepository;
        this.ttlNanos = Math.max(0L, ttlMs) * 1_000_000L;
    }
    public Capabilities capabilitiesFor(UUID subjectId) {
        if (subjectId == null) {
            return EMPTY;
        }
        long now = System.nanoTime();
        if (ttlNanos > 0L) {
            Cached cached = cache.get(subjectId);
            if (cached != null && cached.expiresAtNanos() - now > 0L) {
                return cached.capabilities();
            }
        }
        Capabilities resolved = resolve(subjectId);
        if (ttlNanos > 0L) {
            cache.put(subjectId, new Cached(resolved, now + ttlNanos));
        }
        return resolved;
    }
    public Set<String> authoritiesFor(UUID subjectId) {
        return capabilitiesFor(subjectId).authorities();
    }
    public boolean isInstanceSuper(UUID subjectId) {
        return capabilitiesFor(subjectId).isInstanceSuper();
    }
    public boolean isInstanceAdmin(UUID subjectId) {
        return capabilitiesFor(subjectId).isInstanceAdmin();
    }
    public boolean canWorkspaceAdmin(UUID subjectId, UUID workspaceId) {
        Capabilities capabilities = capabilitiesFor(subjectId);
        return capabilities.canWorkspaceAdmin(workspaceId);
    }
    public boolean canWorkspaceAdmin(String workspaceId) {
        UUID subjectId = currentSubjectId();
        UUID workspace = parseWorkspaceId(workspaceId);
        return subjectId != null && workspace != null && canWorkspaceAdmin(subjectId, workspace);
    }
    public boolean isInstanceAdmin() {
        UUID subjectId = currentSubjectId();
        return subjectId != null && isInstanceAdmin(subjectId);
    }
    public boolean isInstanceSuper() {
        UUID subjectId = currentSubjectId();
        return subjectId != null && isInstanceSuper(subjectId);
    }
    public Set<String> currentAuthorities() {
        UUID subjectId = currentSubjectId();
        return subjectId == null ? Set.of() : authoritiesFor(subjectId);
    }
    private static UUID currentSubjectId() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    private static UUID parseWorkspaceId(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(workspaceId.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    public void invalidate(UUID subjectId) {
        if (subjectId != null) {
            cache.remove(subjectId);
        }
    }
    public void invalidateAll() {
        cache.clear();
    }
    private Capabilities resolve(UUID subjectId) {
        List<GrantPresetBinding> bindings = bindingRepository
                .findBySubjectTypeAndSubjectId(SUBJECT_USER, subjectId);
        if (bindings.isEmpty()) {
            return EMPTY;
        }
        Set<UUID> roleIds = new LinkedHashSet<>();
        bindings.forEach(binding -> roleIds.add(binding.getRoleId()));
        Map<UUID, List<GrantPresetAtom>> permissionsByRole = new HashMap<>();
        for (GrantPresetAtom permission : permissionRepository.findByIdRoleIdIn(roleIds)) {
            permissionsByRole.computeIfAbsent(permission.roleId(), ignored -> new ArrayList<>())
                    .add(permission);
        }
        Set<String> authorities = new HashSet<>();
        Set<UUID> workspaceAdminWorkspaces = new HashSet<>();
        boolean workspaceAdminAll = false;
        for (GrantPresetBinding binding : bindings) {
            for (GrantPresetAtom permission : permissionsByRole.getOrDefault(
                    binding.getRoleId(), List.of())) {
                String atom = permission.actionClass();
                if (!PermissionAtomCatalog.isCapabilityAtom(atom)) {
                    continue;
                }
                if (AccessScope.INSTANCE.equals(binding.getScopeType())) {
                    if (PermissionAtomCatalog.CAP_WORKSPACE_ADMIN.equals(atom)) {
                        workspaceAdminAll = true;
                    } else {
                        authorities.add(PermissionAtomCatalog.authorityOf(atom));
                    }
                } else if (PermissionAtomCatalog.CAP_WORKSPACE_ADMIN.equals(atom)
                        && binding.getScopeId() != null) {
                    workspaceAdminWorkspaces.add(binding.getScopeId());
                } else {
                    logger.warn("[POLICY] event=capability_scope_violation atom={} scopeType={}",
                            atom, binding.getScopeType());
                }
            }
        }
        if (authorities.isEmpty() && !workspaceAdminAll && workspaceAdminWorkspaces.isEmpty()) {
            return EMPTY;
        }
        return new Capabilities(Set.copyOf(authorities), workspaceAdminAll,
                Set.copyOf(workspaceAdminWorkspaces));
    }
}
