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

/**
 * PLAN-0565: workspace membership management (spec/api-members-contract.md).
 *
 * <p>The full permission matrix is self-held here (spec §3): a caller's
 * membership in the <em>path</em> workspace plus the instance role decide every
 * branch, in the fixed order authorization → workspace existence → operation.
 * The 0559 interceptor/guard are deliberately untouched; with an
 * {@code X-Workspace-Id} header a VIEWER's writes are pre-empted with 403
 * WORKSPACE_READ_ONLY before reaching this service, and a non-member's request
 * is rejected with 403 WORKSPACE_FORBIDDEN at the tenant gate.</p>
 *
 * <p>PLAN-0610 W3-3: the <b>membership fact</b> is no longer read or written here — it comes from
 * {@link WorkspaceMembershipService}, the single seam over
 * {@code grant_preset_bindings(scope=workspace)} (bindings are the truth; the legacy
 * {@code workspace_users} row is mirrored until V89). This class keeps only the 0565 policy matrix,
 * the API shape and the audit rows, so the member surface, the tenant interceptor, D9 and the grant
 * evaluation can no longer disagree about who a member is (round-4 P2-5).</p>
 *
 * <p>All writes serialize on the workspace row lock ({@code findByIdForUpdate}) before any
 * membership read or mutation, so last-owner checks, duplicate-add checks and mutations share one
 * serialization point (spec §4). Last-owner protection is server-authoritative with no role
 * exception, including instance-ADMIN emergency removal.</p>
 */
@Service
public class WorkspaceMemberService {

    private static final Logger logger = LoggerFactory.getLogger(WorkspaceMemberService.class);
    /** task-1562: the add-member live search returns at most this many not-yet-member accounts. */
    private static final int MEMBER_CANDIDATE_LIMIT = 20;

    private final WorkspaceRepository workspaceRepository;
    private final UserRepository userRepository;
    private final WorkspaceMembershipService memberships;
    private final AuditLogger auditLogger;
    private final MaintenanceWriteFreeze writeFreeze;
    /** PLAN-0651 T1.3 (A7): the instance-administrator bypass is an action atom, not a role name. */
    private final RequesterAuthority requesterAuthority;
    /** task-52: the ONE capability projection (the same bean {@code /me/permissions} uses). */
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

    /** spec §3: GET list — OWNER/EDITOR see the list; VIEWER and outsiders do not. */
    @Transactional(readOnly = true)
    public List<MemberView> listMembers(String workspaceId, String callerUserId) {
        requireRosterRead(workspaceId, callerUserId);
        return memberships.members(UUID.fromString(workspaceId)).stream()
                .map(WorkspaceMemberService::toView)
                .toList();
    }

    /**
     * task-1562 (甲): not-yet-member accounts for the add-member live search.
     *
     * <p>Same gate as {@link #addMember}: a caller must pass {@link #authorize} and be the
     * workspace OWNER. Instance administrators without the workspace role are deliberately
     * refused, because they cannot add members either (PLAN-0565 ruling #3); showing them
     * candidates would advertise an operation they cannot perform.</p>
     *
     * <p>{@code q} is a case-insensitive substring over username/email/name, the same match
     * shape as the admin user list. Blank means "all candidates", still capped at
     * {@value #MEMBER_CANDIDATE_LIMIT}. Only ACTIVE, non-soft-deleted accounts qualify, and a
     * current workspace member is never a candidate (adding them would answer 409).</p>
     */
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

    /**
     * task-134 (D-1785): the member-roster read gate as a <b>reusable decision</b>.
     *
     * <p>The roster's policy matrix (spec §3) is: a member sees the roster, except a VIEWER; anyone
     * who is not a member at all is refused earlier by {@link #authorize} (403, with the
     * instance-scope {@code MANAGE_WORKSPACE_MEMBERS} bypass). {@code GET /workspaces/{id}/members}
     * is its first consumer; the workspace Agent delegation view (delegated child sessions) is the
     * second — it exposes roster-adjacent facts about <b>other members'</b> sessions, so it must not
     * be readable by a role the roster itself excludes.</p>
     *
     * <p>Extracted instead of re-stated: two copies of "who may read roster-level facts" is exactly
     * the semantic fork round-4 P2-5 removed. It is a role check here because the matrix is the
     * members contract's; it is not an instance-administrator role special-case (that bypass is the
     * {@code MANAGE_WORKSPACE_MEMBERS} action atom inside {@link #authorize}).</p>
     */
    @Transactional(readOnly = true)
    public void requireRosterRead(String workspaceId, String callerUserId) {
        Caller caller = authorize(workspaceId, callerUserId);
        if (WorkspaceRole.VIEWER.canonicalName().equals(caller.workspaceRole())) {
            throw forbidden();
        }
    }

    /** task-1689: the owner-only gate used by the member permission-default write face. */
    @Transactional(readOnly = true)
    public void requireMemberAdmin(String workspaceId, String callerUserId) {
        requireOwner(authorize(workspaceId, callerUserId));
    }

    /** spec §3: POST — OWNER only (instance ADMIN cannot add, ruling #3). */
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

    /** spec §3: PATCH role — OWNER only; unique OWNER downgrade is rejected. */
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

    /** spec §3: DELETE — workspace OWNER, or instance-ADMIN emergency removal (ruling #3). */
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

    /**
     * task-52: the effective capability atoms of ONE member of this workspace.
     *
     * <p>The shape and the evaluation are the SAME as {@code GET /api/v1/me/permissions}: this
     * method only decides <b>who may look</b>, and {@link CapabilityProjectionService#permissionsFor}
     * does all the resolving — no second rule, and nothing inside it changes. Parity is therefore
     * structural, and it is machine-checked: for the self view the atom set and the {@code sources}
     * keys have an empty symmetric difference against that workspace's entry in
     * {@code /me/permissions}.</p>
     *
     * <p>Authorization: the caller always sees their own atoms; another subject needs the instance
     * {@code MANAGE_WORKSPACE_MEMBERS} atom or this workspace's member-management atom (an OWNER
     * passes through its workspace role). Every refusal — missing atom, not a member, unknown user
     * id — answers the SAME {@code 404 MEMBER_NOT_FOUND} body on purpose (D-1437): this endpoint
     * must never become an existence oracle.</p>
     */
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
                // Same body as "not a member": the caller may not learn whether the id exists.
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
        // PLAN-0651 T1.3 (A7, D51-26): the instance-administrator bypass is the instance-scope
        // MANAGE_WORKSPACE_MEMBERS atom (ADMIN/SUPER_ADMIN hold it through the seeded roles). It
        // replaces the former capability read and the transitional instance-role string. WS_OWNER
        // deliberately does NOT hold this atom: it keeps managing members through its workspace
        // role (the owner branch below), so this atom only restores the previous instance-admin
        // reach — it grants no new workspace-scope power.
        boolean instanceAdmin = callerUserId != null
                && requesterAuthority.holdsActionAtom(UUID.fromString(callerUserId),
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS, workspaceUuid);
        Optional<WorkspaceRole> membership = callerUserId == null ? Optional.empty()
                : memberships.roleOf(workspaceUuid, UUID.fromString(callerUserId));
        if (membership.isEmpty()) {
            if (!instanceAdmin) {
                // PLAN-0651 T1.5 (proposal B): the member-face denial joins the canonical
                // action_atom_denied stream — atom layer only (B4), source=none expected here.
                requesterAuthority.logActionAtomDenied(
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
                        callerUserId == null ? null : UUID.fromString(callerUserId), workspaceUuid);
                throw forbidden();
            }
            // Ruling #3: instance ADMIN bypasses the membership gate, but an
            // unknown or deleted workspace stays 404 (spec §3.2).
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

    /** The target's current workspace role, or 404 MEMBER_NOT_FOUND (the 0565 contract code). */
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
        // 用户 2026-11-03/04 裁定（v23/v29）：username 只允许 字母/汉字/数字 且不得数字开头、
        // 不得含空格与符号。对**原始输入**判定（不 trim）：含空格即非法，静默 trim 会把前导空格
        // 当成合法。长度上限取 username 面的 32（列宽 VARCHAR(32)），不是 agent 名的 64。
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
