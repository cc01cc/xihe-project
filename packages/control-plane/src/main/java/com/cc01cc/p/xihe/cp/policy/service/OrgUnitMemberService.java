package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.auth.service.UserLifecycleService;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.instance.OrgUnitWireView;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitKind;
import com.cc01cc.p.xihe.cp.principal.service.AgentLifecycleService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Service
public class OrgUnitMemberService {
    public static final String MANAGE_MEMBERS_ATOM = ToolFaceRegistry.ACTION_MANAGE_ORG_UNIT_MEMBERS;
    public static final String AUDIT_EVENT = "org_membership_moved";
    public static final String REMOVED_AUDIT_EVENT = "org_membership_deactivated";
    private final OrgUnitReadRepository units;
    private final OrgUnitMemberRepository members;
    private final OrgUnitAccess access;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final AgentPrincipalRepository principals;
    private final UserLifecycleService userLifecycle;
    private final AgentLifecycleService agentLifecycle;
    public OrgUnitMemberService(OrgUnitReadRepository units, OrgUnitMemberRepository members,
                                OrgUnitAccess access, AuditLogger audit, ObjectMapper objectMapper,
                                AgentPrincipalRepository principals,
                                UserLifecycleService userLifecycle,
                                AgentLifecycleService agentLifecycle) {
        this.units = units;
        this.members = members;
        this.access = access;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.principals = principals;
        this.userLifecycle = userLifecycle;
        this.agentLifecycle = agentLifecycle;
    }
    @Transactional
    public OrgUnitWireView.MemberMoved move(String unitIdValue, String memberIdValue,
                                            String memberKindValue, boolean confirmAffected) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_MEMBERS_ATOM);
        OrgUnitReadRepository.UnitRow unit = requireUnit(unitIdValue, scope);
        String memberKind = requireKind(memberKindValue);
        UUID memberId = requireMemberId(memberIdValue);
        requireGuardPlacementAllowed(unit, memberKind, memberId);
        List<UUID> affected = members.ownedWorkspaceIds(memberKind, memberId);
        if (!affected.isEmpty() && !confirmAffected) {
            throw new CpApiException(HttpStatus.CONFLICT, "ORG_UNIT_MOVE_CONFIRMATION_REQUIRED",
                    "this move affects " + affected.size() + " workspace(s) owned by the subject;"
                            + " resend with confirmAffected=true");
        }
        UUID fromUnitId = members.findUnitOf(memberKind, memberId).orElse(null);
        members.place(memberKind, memberId, unit.id());
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("memberKind", memberKind);
        detail.put("memberId", memberId.toString());
        detail.put("fromOrgUnitId", fromUnitId == null ? null : fromUnitId.toString());
        detail.put("toOrgUnitId", unit.id().toString());
        var affectedNode = detail.putArray("affectedWorkspaceIds");
        affected.forEach(id -> affectedNode.add(id.toString()));
        audit.recordInstanceDurableChange(access.currentActorId(), AUDIT_EVENT, "org_unit_member",
                memberId.toString(), detail.toString());
        return new OrgUnitWireView.MemberMoved(memberId, fromUnitId, unit.id(), affected, AUDIT_EVENT);
    }
    @Transactional(readOnly = true)
    public OrgUnitWireView.MemberCandidateList candidates(String unitIdValue,
                                                         String memberKindValue, String query) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_MEMBERS_ATOM);
        requireUnit(unitIdValue, scope);
        String memberKind = requireKind(memberKindValue);
        List<OrgUnitWireView.MemberCandidate> rows = members
                .findUnassignedCandidates(memberKind, query == null ? null : query.trim())
                .stream()
                .map(row -> new OrgUnitWireView.MemberCandidate(
                        row.memberKind(), row.memberId(), row.displayName(), row.origin()))
                .toList();
        return new OrgUnitWireView.MemberCandidateList(rows);
    }
    @Transactional
    public void remove(String unitIdValue, String memberIdValue, String memberKindValue) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_MEMBERS_ATOM);
        OrgUnitReadRepository.UnitRow unit = requireUnit(unitIdValue, scope);
        String memberKind = requireKind(memberKindValue);
        UUID memberId = requireMemberId(memberIdValue);
        UUID currentUnit = members.findUnitOf(memberKind, memberId).orElse(null);
        if (currentUnit == null || !currentUnit.equals(unit.id())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "ORG_UNIT_MEMBER_NOT_FOUND",
                    "that subject is not a member of this org unit");
        }
        boolean alreadyDeactivated = "human".equals(memberKind)
                ? userLifecycle.deactivateForOrgRemoval(access.currentActorId(), memberId)
                : agentLifecycle.disable(UUID.fromString(access.currentActorId()), memberId);
        members.removeAll(memberKind, memberId);
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("memberKind", memberKind);
        detail.put("memberId", memberId.toString());
        detail.put("orgUnitId", unit.id().toString());
        detail.put("subjectAction", "deactivated");
        detail.put("alreadyDeactivated", alreadyDeactivated);
        audit.recordInstanceDurableChange(access.currentActorId(), REMOVED_AUDIT_EVENT,
                "org_unit_member", memberId.toString(), detail.toString());
    }
    private void requireGuardPlacementAllowed(OrgUnitReadRepository.UnitRow target,
                                              String memberKind, UUID memberId) {
        if (!OrgUnitMemberRepository.KIND_AGENT_PRINCIPAL.equals(memberKind)) {
            return;
        }
        boolean isGuard = principals.findById(memberId)
                .map(principal -> principal.isSystemPreset())
                .orElse(false);
        if (!isGuard) {
            return;
        }
        boolean targetIsCentral = target.kind() != null
                && OrgUnitKind.parse(target.kind()).stopsGrantInheritance();
        if (!targetIsCentral) {
            throw new CpApiException(HttpStatus.CONFLICT, "ORG_UNIT_GUARD_PLACEMENT",
                    "a system-preset guard may only be placed under the central org unit");
        }
    }
    private OrgUnitReadRepository.UnitRow requireUnit(String unitIdValue, OrgUnitAccess.Scope scope) {
        UUID unitId = OrgUnitAccess.parseUuid(unitIdValue, "INVALID_ORG_UNIT_ID");
        if (unitId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ORG_UNIT_ID",
                    "unitId must be a UUID");
        }
        OrgUnitReadRepository.UnitRow unit = units.findUnit(unitId)
                .orElseThrow(OrgUnitAccess::notFound);
        scope.requireWithin(unit.path());
        return unit;
    }
    private static String requireKind(String value) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_MEMBER_KIND",
                    "memberKind is required (human | agent_principal)");
        }
        if (!"human".equals(value) && !"agent_principal".equals(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_MEMBER_KIND",
                    "memberKind must be human or agent_principal");
        }
        return value;
    }
    private static UUID requireMemberId(String value) {
        UUID memberId = OrgUnitAccess.parseUuid(value, "INVALID_MEMBER_ID");
        if (memberId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_MEMBER_ID",
                    "memberId must be a UUID");
        }
        return memberId;
    }
}
