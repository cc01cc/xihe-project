package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionPermissionResolver;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceMemberPermissionDefault;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceMemberPermissionDefaultRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-1689: workspace-member permission defaults.
 *
 * <p>The stored row is the member's <b>new-session default</b>, never a live runtime ceiling.
 * Existing SessionParticipant rows are not rewritten when this value changes.</p>
 */
@Service
public class WorkspaceMemberPermissionService {

    private final WorkspaceMemberService memberService;
    private final WorkspaceMembershipService memberships;
    private final AgentPrincipalService agentPrincipalService;
    private final SessionPermissionResolver resolver;
    private final WorkspaceMemberPermissionDefaultRepository defaults;
    private final AuditLogger auditLogger;

    public WorkspaceMemberPermissionService(WorkspaceMemberService memberService,
                                            WorkspaceMembershipService memberships,
                                            AgentPrincipalService agentPrincipalService,
                                            SessionPermissionResolver resolver,
                                            WorkspaceMemberPermissionDefaultRepository defaults,
                                            AuditLogger auditLogger) {
        this.memberService = memberService;
        this.memberships = memberships;
        this.agentPrincipalService = agentPrincipalService;
        this.resolver = resolver;
        this.defaults = defaults;
        this.auditLogger = auditLogger;
    }

    @Transactional(readOnly = true)
    public MemberPermissionView get(String workspaceId, String principalKind, String principalId,
                                    String callerUserId) {
        memberService.requireRosterRead(workspaceId, callerUserId);
        Target target = requireTargetMember(workspaceId, principalKind, principalId);
        return view(workspaceId, target);
    }

    @Transactional
    public MemberPermissionView update(String workspaceId, String principalKind,
                                       String principalId, List<PermissionAtomInput> requested,
                                       String callerUserId) {
        memberService.requireMemberAdmin(workspaceId, callerUserId);
        Target target = requireTargetMember(workspaceId, principalKind, principalId);
        UUID workspaceUuid = UUID.fromString(workspaceId);
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                resolver.basePermission(workspaceId, target.kind(), target.id());
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = parseAtoms(requested);
        List<String> exceeding = resolver.exceedingAtoms(atoms, base);
        if (!exceeding.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "WORKSPACE_MEMBER_PERMISSION_EXCEEDS_BASE",
                    "workspaceDefault cannot exceed the member's base permission")
                    .withExtra(java.util.Map.of("exceedingAtoms", exceeding));
        }

        WorkspaceMemberPermissionDefault row = defaults
                .findByWorkspaceIdAndPrincipalKindAndPrincipalId(
                        workspaceUuid, target.kind(), target.id())
                .orElseGet(() -> new WorkspaceMemberPermissionDefault(
                        workspaceUuid, target.kind(), target.id(), new String[0],
                        parseUuidOrNull(callerUserId)));
        row.setPermission(resolver.encode(atoms));
        row.setUpdatedBy(parseUuidOrNull(callerUserId));
        defaults.save(row);
        auditLogger.recordDurableChange(callerUserId, workspaceId,
                "workspace_member_permission_default_changed", "workspace_member",
                target.kind() + ":" + target.id(), "atoms=" + atoms.size());
        return view(workspaceId, target);
    }

    @Transactional
    public void clear(String workspaceId, String principalKind, String principalId,
                      String callerUserId) {
        memberService.requireMemberAdmin(workspaceId, callerUserId);
        Target target = requireTargetMember(workspaceId, principalKind, principalId);
        defaults.findByWorkspaceIdAndPrincipalKindAndPrincipalId(
                        UUID.fromString(workspaceId), target.kind(), target.id())
                .ifPresent(defaults::delete);
        auditLogger.recordDurableChange(callerUserId, workspaceId,
                "workspace_member_permission_default_cleared", "workspace_member",
                target.kind() + ":" + target.id(), "atoms=0");
    }

    private MemberPermissionView view(String workspaceId, Target target) {
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                resolver.basePermission(workspaceId, target.kind(), target.id());
        Optional<Set<GrantIntersectionEvaluator.PermissionAtom>> configured =
                resolver.workspaceDefault(workspaceId, target.kind(), target.id());
        Set<GrantIntersectionEvaluator.PermissionAtom> preview =
                configured.map(value -> resolver.intersect(value, base)).orElse(base);
        return new MemberPermissionView(workspaceId, target.kind(), target.id(),
                resolver.views(base),
                configured.map(resolver::views).orElse(null),
                resolver.views(preview),
                configured.isPresent());
    }

    private Target requireTargetMember(String workspaceId, String principalKind,
                                       String principalId) {
        String kind = normalizeKind(principalKind);
        UUID id = parseUuid(principalId, "MEMBER_NOT_FOUND");
        if (SessionParticipant.KIND_HUMAN.equals(kind)) {
            if (memberships.roleOf(UUID.fromString(workspaceId), id).isEmpty()) {
                throw memberNotFound();
            }
            return new Target(kind, id);
        }
        try {
            agentPrincipalService.requireActiveWorkspaceBinding(id.toString(), workspaceId);
            return new Target(kind, id);
        } catch (RuntimeException unavailable) {
            throw memberNotFound();
        }
    }

    private static Set<GrantIntersectionEvaluator.PermissionAtom> parseAtoms(
            List<PermissionAtomInput> requested) {
        if (requested == null) {
            throw invalidPermissions();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = new LinkedHashSet<>();
        for (PermissionAtomInput input : requested) {
            if (input == null || input.actionClass() == null || input.actionClass().isBlank()) {
                throw invalidPermissions();
            }
            try {
                atoms.add(new GrantIntersectionEvaluator.PermissionAtom(
                        input.actionClass().trim(), input.resource()));
            } catch (IllegalArgumentException invalidAtom) {
                throw new CpApiException(HttpStatus.BAD_REQUEST,
                        "WORKSPACE_MEMBER_PERMISSION_INVALID",
                        "workspaceDefault contains an invalid atom")
                        .withExtra(java.util.Map.of("exceedingAtoms", List.of()));
            }
        }
        return Set.copyOf(atoms);
    }

    private static String normalizeKind(String principalKind) {
        if (principalKind == null) {
            throw invalidPermissions();
        }
        String kind = principalKind.trim().toUpperCase(java.util.Locale.ROOT);
        if (!SessionParticipant.KIND_HUMAN.equals(kind)
                && !SessionParticipant.KIND_AGENT.equals(kind)) {
            throw invalidPermissions();
        }
        return kind;
    }

    private static UUID parseUuid(String value, String code) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.NOT_FOUND, code, "Member not found");
        }
    }

    private static UUID parseUuidOrNull(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static CpApiException memberNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND",
                "Member not found");
    }

    private static CpApiException invalidPermissions() {
        return new CpApiException(HttpStatus.BAD_REQUEST,
                "WORKSPACE_MEMBER_PERMISSION_INVALID",
                "permission must be an array of {actionClass, resource} atoms");
    }

    public record PermissionAtomInput(String actionClass, String resource) {
    }

    public record MemberPermissionView(String workspaceId, String principalKind,
                                       UUID principalId,
                                       List<SessionParticipantService.PermissionAtomView>
                                               basePermission,
                                       List<SessionParticipantService.PermissionAtomView>
                                               workspaceDefault,
                                       List<SessionParticipantService.PermissionAtomView>
                                               sessionPermission,
                                       boolean defaultConfigured) {
    }

    private record Target(String kind, UUID id) {
    }
}
