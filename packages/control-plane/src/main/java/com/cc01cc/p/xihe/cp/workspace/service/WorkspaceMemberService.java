package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.MemberView;
import com.cc01cc.p.xihe.cp.workspace.MemberCandidateView;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.policy.MaintenanceWriteFreeze;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class WorkspaceMemberService {
    private static final Logger logger = LoggerFactory.getLogger(WorkspaceMemberService.class);
    private static final int MEMBER_CANDIDATE_LIMIT = 20;
    private final WorkspaceRepository workspaceRepository;
    private final UserRepository userRepository;
    private final WorkspaceMembershipService memberships;
    private final AuditLogger auditLogger;
    private final MaintenanceWriteFreeze writeFreeze;
    private final RequesterAuthority requesterAuthority;
    private final CapabilityProjectionService capabilityProjection;
    public WorkspaceMemberService(WorkspaceRepository workspaceRepository,
            UserRepository userRepository,
            WorkspaceMembershipService memberships,
            AuditLogger auditLogger,
            MaintenanceWriteFreeze writeFreeze,
            RequesterAuthority requesterAuthority,
            CapabilityProjectionService capabilityProjection) {
        this.workspaceRepository = workspaceRepository;
        this.userRepository = userRepository;
        this.memberships = memberships;
        this.auditLogger = auditLogger;
        this.writeFreeze = writeFreeze;
        this.requesterAuthority = requesterAuthority;
        this.capabilityProjection = capabilityProjection;
    }
    @Transactional(readOnly = true)
    public List<MemberView> listMembers(String workspaceId, String callerUserId) {
        requireRosterRead(workspaceId, callerUserId);
        return memberships.members(UUID.fromString(workspaceId)).stream()
                .map(WorkspaceMemberService::toView)
                .toList();
    }
    @Transactional(readOnly = true)
    public List<MemberCandidateView> listMemberCandidates(String workspaceId, String q,
            String callerUserId) {
        Caller caller = authorize(workspaceId, callerUserId);
        requireOwner(caller);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        Set<UUID> memberIds = memberships.members(workspaceUuid).stream()
                .map(WorkspaceMembershipService.Member::userId)
                .collect(Collectors.toSet());
        Specification<User> spec = candidateSpec(memberIds, needle);
        return userRepository.findAll(spec,
                        PageRequest.of(0, MEMBER_CANDIDATE_LIMIT,
                                Sort.by(Sort.Direction.ASC, "username")))
                .getContent().stream()
                .map(user -> new MemberCandidateView(user.getId(), user.getUsername(),
                        user.getEmail(), user.getName()))
                .toList();
    }
    private static Specification<User> candidateSpec(Set<UUID> memberIds, String needle) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("status"), UserStatus.ACTIVE));
            predicates.add(cb.isNull(root.get("deletedAt")));
            if (!needle.isEmpty()) {
                String pattern = "%" + needle + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("username")), pattern),
                        cb.like(cb.lower(root.get("email")), pattern),
                        cb.like(cb.lower(root.get("name")), pattern)));
            }
            if (!memberIds.isEmpty()) {
                predicates.add(cb.not(root.get("id").in(memberIds)));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }
    @Transactional(readOnly = true)
    public void requireRosterRead(String workspaceId, String callerUserId) {
        Caller caller = authorize(workspaceId, callerUserId);
        if (WorkspaceRole.VIEWER.canonicalName().equals(caller.workspaceRole())) {
            throw forbidden();
        }
    }
    @Transactional(readOnly = true)
    public void requireMemberAdmin(String workspaceId, String callerUserId) {
        requireOwner(authorize(workspaceId, callerUserId));
    }
    @Transactional
    public MemberView addMember(String workspaceId, String username, String role,
            String callerUserId) {
        writeFreeze.requireWritable("workspace member add");
        Caller caller = authorize(workspaceId, callerUserId);
        requireOwner(caller);
        WorkspaceRole targetRole = requireAssignableRole(role);
        String targetUsername = requireUsername(username);
        lockWorkspace(workspaceId);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        User target = userRepository.findByUsername(targetUsername)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND",
                        "No registered account for this username"));
        if (memberships.isMember(workspaceUuid, target.getId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "MEMBER_ALREADY_EXISTS",
                    "User is already a member of this workspace");
        }
        memberships.assign(workspaceUuid, target.getId(), targetRole, actor(callerUserId));
        auditLogger.recordDurableChange(callerUserId, workspaceId, "workspace_member_added",
                "workspace_member", target.getId().toString(), "role=" + targetRole.name());
        logger.info("Member added: workspace={} user={} role={}", workspaceId,
                target.getId(), targetRole);
        return toView(new WorkspaceMembershipService.Member(target.getId(), target.getUsername(),
                target.getEmail(), target.getName(), targetRole, java.time.Instant.now()));
    }
    @Transactional
    public MemberView updateMemberRole(String workspaceId, String targetUserId, String role,
            String callerUserId) {
        writeFreeze.requireWritable("workspace member role change");
        Caller caller = authorize(workspaceId, callerUserId);
        requireOwner(caller);
        WorkspaceRole newRole = requireAssignableRole(role);
        UUID targetId = requireTargetUserId(targetUserId);
        lockWorkspace(workspaceId);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        WorkspaceRole currentRole = requireMemberRole(workspaceUuid, targetId);
        if (isOwner(currentRole) && memberships.countOwners(workspaceUuid) <= 1) {
            throw lastOwner();
        }
        User identity = requireIdentity(targetId);
        memberships.assign(workspaceUuid, targetId, newRole, actor(callerUserId));
        auditLogger.recordDurableChange(callerUserId, workspaceId, "workspace_member_role_changed",
                "workspace_member", targetId.toString(),
                "role=" + currentRole.canonicalName() + "->" + newRole.canonicalName());
        logger.info("Member role changed: workspace={} user={} role={}->{}", workspaceId,
                targetId, currentRole.canonicalName(), newRole.canonicalName());
        return toView(new WorkspaceMembershipService.Member(targetId, identity.getUsername(),
                identity.getEmail(), identity.getName(), newRole, java.time.Instant.now()));
    }
    @Transactional
    public void removeMember(String workspaceId, String targetUserId, String callerUserId) {
        writeFreeze.requireWritable("workspace member removal");
        Caller caller = authorize(workspaceId, callerUserId);
        boolean owner = "OWNER".equals(caller.workspaceRole());
        if (!owner && !caller.instanceAdmin()) {
            throw forbidden();
        }
        UUID targetId = requireTargetUserId(targetUserId);
        lockWorkspace(workspaceId);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        WorkspaceRole currentRole = requireMemberRole(workspaceUuid, targetId);
        if (isOwner(currentRole) && memberships.countOwners(workspaceUuid) <= 1) {
            throw lastOwner();
        }
        memberships.remove(workspaceUuid, targetId, actor(callerUserId));
        auditLogger.recordDurableChange(callerUserId, workspaceId, "workspace_member_removed",
                "workspace_member", targetId.toString(), "role=" + currentRole.canonicalName());
        logger.info("Member removed: workspace={} user={} role={} emergency={}", workspaceId,
                targetId, currentRole.canonicalName(), !owner);
    }
    @Transactional(readOnly = true)
    public CapabilityProjectionService.SelfPermissions effectivePermissions(
            String workspaceId, String targetUserId, String callerUserId) {
        requireWorkspaceId(workspaceId);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        UUID target;
        try {
            target = targetUserId == null ? null : UUID.fromString(targetUserId);
        } catch (IllegalArgumentException malformed) {
            target = null;
        }
        if (target == null) {
            throw memberNotFound();
        }
        boolean self = callerUserId != null && callerUserId.equals(target.toString());
        if (!self) {
            try {
                authorize(workspaceId, callerUserId);
            } catch (CpApiException refused) {
                throw memberNotFound();
            }
            if (memberships.roleOf(workspaceUuid, target).isEmpty()) {
                throw memberNotFound();
            }
        }
        return capabilityProjection.permissionsFor(target);
    }
    private static CpApiException memberNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND",
                "Member not found");
    }
    private Caller authorize(String workspaceId, String callerUserId) {
        requireWorkspaceId(workspaceId);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        boolean instanceAdmin = callerUserId != null
                && requesterAuthority.holdsActionAtom(UUID.fromString(callerUserId),
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS, workspaceUuid);
        Optional<WorkspaceRole> membership = callerUserId == null ? Optional.empty()
                : memberships.roleOf(workspaceUuid, UUID.fromString(callerUserId));
        if (membership.isEmpty()) {
            if (!instanceAdmin) {
                requesterAuthority.logActionAtomDenied(
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
                        callerUserId == null ? null : UUID.fromString(callerUserId), workspaceUuid);
                throw forbidden();
            }
            workspaceRepository.findByIdAndDeletedAtIsNull(workspaceUuid)
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                            "WORKSPACE_NOT_FOUND", "Workspace not found"));
            return new Caller(null, true);
        }
        return new Caller(membership.get().canonicalName(), instanceAdmin);
    }
    private void requireOwner(Caller caller) {
        if (!"OWNER".equals(caller.workspaceRole())) {
            throw forbidden();
        }
    }
    private WorkspaceRole requireMemberRole(UUID workspaceId, UUID targetId) {
        return memberships.roleOf(workspaceId, targetId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND",
                        "Target user is not a member of this workspace"));
    }
    private User requireIdentity(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND",
                        "Target user is not a member of this workspace"));
    }
    private void lockWorkspace(String workspaceId) {
        workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
    }
    private static boolean isOwner(WorkspaceRole role) {
        return "OWNER".equals(role.canonicalName());
    }
    private WorkspaceRole requireAssignableRole(String role) {
        if (role != null) {
            try {
                WorkspaceRole parsed = WorkspaceRole.valueOf(role);
                if (parsed == WorkspaceRole.EDITOR || parsed == WorkspaceRole.VIEWER) {
                    return parsed;
                }
            } catch (IllegalArgumentException e) {
                logger.debug("Invalid member role value");
            }
        }
        throw invalidRequest();
    }
    private String requireUsername(String username) {
        if (username == null || username.isBlank()) {
            throw invalidRequest();
        }
        NameFormat.require(username, "username", NameFormat.USERNAME_MAX_LENGTH);
        return username.trim();
    }
    private UUID requireTargetUserId(String targetUserId) {
        try {
            return UUID.fromString(targetUserId);
        } catch (IllegalArgumentException e) {
            logger.debug("Invalid member target user id");
            throw invalidRequest();
        }
    }
    private void requireWorkspaceId(String workspaceId) {
        try {
            UUID.fromString(workspaceId);
        } catch (IllegalArgumentException e) {
            logger.debug("Invalid workspace id");
            throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
    }
    private static UUID actor(String callerUserId) {
        try {
            return callerUserId == null ? null : UUID.fromString(callerUserId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    private static MemberView toView(WorkspaceMembershipService.Member member) {
        return new MemberView(member.userId(), member.username(), member.email(),
                member.name(), member.role().canonicalName(), member.joinedAt());
    }
    private static CpApiException forbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                "Workspace access denied");
    }
    private static CpApiException lastOwner() {
        return new CpApiException(HttpStatus.CONFLICT, "LAST_OWNER",
                "Cannot remove or downgrade the last owner of this workspace");
    }
    private static CpApiException invalidRequest() {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "Invalid member request");
    }
    private record Caller(String workspaceRole, boolean instanceAdmin) {
    }
}
