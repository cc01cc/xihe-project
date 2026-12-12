package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class WorkspaceMembershipService {
    private static final Logger logger = LoggerFactory.getLogger(WorkspaceMembershipService.class);
    private static final String SUBJECT_USER = AuthzContext.SUBJECT_USER;
    private static final Map<String, WorkspaceRole> ROLE_BY_NAME = Map.of(
            SystemGrantPresetCatalog.WS_OWNER, WorkspaceRole.OWNER,
            SystemGrantPresetCatalog.WS_EDITOR, WorkspaceRole.EDITOR,
            SystemGrantPresetCatalog.WS_VIEWER, WorkspaceRole.VIEWER);
    private final GrantPresetRepository roles;
    private final GrantPresetBindingRepository bindings;
    private final UserRepository users;
    private final PresetGrantMaterializer materializer;
    private final AuditLogger audit;
    public WorkspaceMembershipService(GrantPresetRepository roles,
                                      GrantPresetBindingRepository bindings,
                                      UserRepository users,
                                      PresetGrantMaterializer materializer,
                                      AuditLogger audit) {
        this.roles = roles;
        this.bindings = bindings;
        this.users = users;
        this.materializer = materializer;
        this.audit = audit;
    }
    public record Member(UUID userId, String username, String email, String name,
                         WorkspaceRole role, Instant joinedAt) {
    }
    public record WorkspaceRoleRef(UUID workspaceId, WorkspaceRole role) {
    }
    @Transactional(readOnly = true)
    public Optional<WorkspaceRole> roleOf(UUID workspaceId, UUID userId) {
        if (workspaceId == null || userId == null) {
            return Optional.empty();
        }
        if (users.findById(userId).filter(WorkspaceMembershipService::isActiveHuman).isEmpty()) {
            return Optional.empty();
        }
        Map<UUID, String> roleNames = roleNamesById();
        return bindings
                .findBySubjectTypeAndScopeTypeAndScopeId(SUBJECT_USER, AccessScope.WORKSPACE,
                        workspaceId)
                .stream()
                .filter(binding -> userId.equals(binding.getSubjectId()))
                .map(binding -> workspaceRoleOf(roleNames, binding))
                .filter(Objects::nonNull)
                .findFirst();
    }
    @Transactional(readOnly = true)
    public boolean isMember(UUID workspaceId, UUID userId) {
        return roleOf(workspaceId, userId).isPresent();
    }
    @Transactional(readOnly = true)
    public boolean isOwner(UUID workspaceId, UUID userId) {
        return roleOf(workspaceId, userId)
                .map(role -> role.canonicalName().equals("OWNER"))
                .orElse(false);
    }
    @Transactional(readOnly = true)
    public Optional<UUID> ownerOf(UUID workspaceId) {
        if (workspaceId == null) {
            return Optional.empty();
        }
        return members(workspaceId).stream()
                .filter(member -> member.role().canonicalName().equals("OWNER"))
                .min(Comparator.comparing(Member::joinedAt))
                .map(Member::userId);
    }
    @Transactional(readOnly = true)
    public long countOwners(UUID workspaceId) {
        return members(workspaceId).stream()
                .filter(member -> member.role().canonicalName().equals("OWNER"))
                .count();
    }
    @Transactional(readOnly = true)
    public List<WorkspaceRoleRef> workspaceRolesOf(UUID userId) {
        if (userId == null) {
            return List.of();
        }
        Map<UUID, String> roleNames = roleNamesById();
        List<WorkspaceRoleRef> refs = new ArrayList<>();
        for (GrantPresetBinding binding : bindings.findBySubjectTypeAndSubjectIdAndScopeType(
                SUBJECT_USER, userId, AccessScope.WORKSPACE)) {
            WorkspaceRole role = workspaceRoleOf(roleNames, binding);
            if (role != null) {
                refs.add(new WorkspaceRoleRef(binding.getScopeId(), role));
            }
        }
        refs.sort(Comparator.comparing(WorkspaceRoleRef::workspaceId));
        return refs;
    }
    @Transactional(readOnly = true)
    public List<Member> members(UUID workspaceId) {
        Map<UUID, String> roleNames = roleNamesById();
        Map<UUID, BindingFact> boundBySubject = new LinkedHashMap<>();
        for (GrantPresetBinding binding : bindings.findBySubjectTypeAndScopeTypeAndScopeId(
                SUBJECT_USER, AccessScope.WORKSPACE, workspaceId)) {
            String roleName = roleNames.get(binding.getRoleId());
            WorkspaceRole role = roleName == null ? null : ROLE_BY_NAME.get(roleName);
            if (role == null) {
                continue;
            }
            boundBySubject.put(binding.getSubjectId(),
                    new BindingFact(role, binding.getGrantedAt()));
        }
        Map<UUID, User> identities = new LinkedHashMap<>();
        if (!boundBySubject.isEmpty()) {
            users.findAllById(boundBySubject.keySet())
                    .forEach(user -> identities.put(user.getId(), user));
        }
        List<Member> members = new ArrayList<>();
        for (Map.Entry<UUID, BindingFact> entry : boundBySubject.entrySet()) {
            User user = identities.get(entry.getKey());
            if (user == null || !isActiveHuman(user)) {
                continue;
            }
            members.add(new Member(user.getId(), user.getUsername(), user.getEmail(),
                    user.getName(), entry.getValue().role(), entry.getValue().joinedAt()));
        }
        members.sort(Comparator.comparing(Member::joinedAt).thenComparing(Member::username));
        return members;
    }
    @Transactional
    public void assign(UUID workspaceId, UUID userId, WorkspaceRole role, UUID actorUserId) {
        if (workspaceId == null || userId == null || role == null) {
            throw new IllegalArgumentException("workspaceId, userId and role are required");
        }
        String roleName = roleNameOf(role);
        GrantPreset accessRole = roles.findByName(roleName)
                .orElseThrow(() -> new IllegalStateException(
                        "System role " + roleName + " is missing (V87 must have been applied)"));
        Map<UUID, String> roleNames = roleNamesById();
        List<GrantPresetBinding> existing = bindings
                .findBySubjectTypeAndScopeTypeAndScopeId(SUBJECT_USER, AccessScope.WORKSPACE,
                        workspaceId)
                .stream()
                .filter(binding -> userId.equals(binding.getSubjectId()))
                .filter(binding -> ROLE_BY_NAME.containsKey(roleNames.get(binding.getRoleId())))
                .toList();
        bindings.deleteAll(existing);
        bindings.flush();
        bindings.save(new GrantPresetBinding(accessRole.getId(), SUBJECT_USER, userId,
                AccessScope.WORKSPACE, workspaceId, actorUserId));
        bindings.flush();
        materializer.materializeSubject(SUBJECT_USER, userId, actorUserId, null);
        audit.recordDurableChange(actorUserId == null ? null : actorUserId.toString(),
                workspaceId.toString(), "workspace_membership_bound", "workspace_member",
                userId.toString(), "role=" + role.canonicalName());
        logger.info("[POLICY] event=workspace_membership_bound workspace={} user={} role={}",
                workspaceId, userId, role.canonicalName());
    }
    @Transactional
    public void remove(UUID workspaceId, UUID userId, UUID actorUserId) {
        if (workspaceId == null || userId == null) {
            throw new IllegalArgumentException("workspaceId and userId are required");
        }
        Map<UUID, String> roleNames = roleNamesById();
        List<GrantPresetBinding> existing = bindings
                .findBySubjectTypeAndScopeTypeAndScopeId(SUBJECT_USER, AccessScope.WORKSPACE,
                        workspaceId)
                .stream()
                .filter(binding -> userId.equals(binding.getSubjectId()))
                .filter(binding -> ROLE_BY_NAME.containsKey(roleNames.get(binding.getRoleId())))
                .toList();
        bindings.deleteAll(existing);
        bindings.flush();
        materializer.materializeSubject(SUBJECT_USER, userId, actorUserId, null);
        audit.recordDurableChange(actorUserId == null ? null : actorUserId.toString(),
                workspaceId.toString(), "workspace_membership_unbound", "workspace_member",
                userId.toString(), "role=" + existing.size());
        logger.info("[POLICY] event=workspace_membership_unbound workspace={} user={}",
                workspaceId, userId);
    }
    public static String roleNameOf(WorkspaceRole role) {
        return switch (role.canonicalName()) {
            case "OWNER" -> SystemGrantPresetCatalog.WS_OWNER;
            case "VIEWER" -> SystemGrantPresetCatalog.WS_VIEWER;
            default -> SystemGrantPresetCatalog.WS_EDITOR;
        };
    }
    private static WorkspaceRole workspaceRoleOf(Map<UUID, String> roleNames,
            GrantPresetBinding binding) {
        String roleName = roleNames.get(binding.getRoleId());
        return roleName == null ? null : ROLE_BY_NAME.get(roleName);
    }
    private Map<UUID, String> roleNamesById() {
        Map<UUID, String> names = new LinkedHashMap<>();
        Set<UUID> wanted = new LinkedHashSet<>();
        for (GrantPreset role : roles.findByNameIn(ROLE_BY_NAME.keySet())) {
            names.put(role.getId(), role.getName());
            wanted.add(role.getId());
        }
        return names;
    }
    private record BindingFact(WorkspaceRole role, Instant joinedAt) {
    }
    private static boolean isActiveHuman(User user) {
        return user != null && user.getStatus() == UserStatus.ACTIVE
                && user.getDeletedAt() == null;
    }
    public static CpApiException forbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                "Workspace access denied");
    }
}
