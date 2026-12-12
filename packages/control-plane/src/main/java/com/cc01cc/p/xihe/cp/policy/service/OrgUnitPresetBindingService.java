package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.instance.OrgUnitWireView;
import com.cc01cc.p.xihe.cp.policy.OrgUnitGovernancePolicy;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitPresetBindingRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class OrgUnitPresetBindingService {
    public static final String AUDIT_EVENT = "org_preset_bindings_changed";
    private final OrgUnitReadRepository units;
    private final OrgUnitPresetBindingRepository bindings;
    private final OrgUnitMemberRepository members;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final OrgUnitAccess access;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    public OrgUnitPresetBindingService(OrgUnitReadRepository units,
                                     OrgUnitPresetBindingRepository bindings,
                                     OrgUnitMemberRepository members,
                                     OrgUnitAccess access, AuditLogger audit,
                                     ObjectMapper objectMapper,
                                     org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.units = units;
        this.bindings = bindings;
        this.members = members;
        this.access = access;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }
    @Transactional
    public OrgUnitWireView.PresetBindings replace(String unitIdValue, List<String> roleIdValues) {
        OrgUnitAccess.Scope scope = access.resolve(OrgUnitWriteService.MANAGE_ATOM);
        UUID unitId = OrgUnitAccess.parseUuid(unitIdValue, "INVALID_ORG_UNIT_ID");
        if (unitId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ORG_UNIT_ID",
                    "unitId must be a UUID");
        }
        OrgUnitReadRepository.UnitRow unit = units.findUnit(unitId)
                .orElseThrow(OrgUnitAccess::notFound);
        scope.requireWithin(unit.path());
        if (roleIdValues == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE_IDS",
                    "presetIds is required (an empty array clears the set)");
        }
        Set<UUID> requested = new LinkedHashSet<>();
        for (String value : roleIdValues) {
            UUID roleId = OrgUnitAccess.parseUuid(value, "INVALID_ROLE_ID");
            if (roleId == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE_ID",
                        "presetIds entries must be UUIDs");
            }
            requested.add(roleId);
        }
        for (UUID roleId : requested) {
            List<String> roleNames = jdbc.queryForList("SELECT name FROM grant_presets WHERE id = ?",
                    String.class, roleId);
            if (roleNames.isEmpty()) {
                throw new CpApiException(HttpStatus.CONFLICT,
                        OrgUnitGovernancePolicy.CODE_FORBIDDEN,
                        "unknown role " + roleId + ": not empty, so not clearable-by-emptiness");
            }
            OrgUnitGovernancePolicy.requireGovernanceRole(roleNames.get(0),
                    jdbc.queryForList("SELECT action_class FROM grant_preset_atoms WHERE role_id = ?",
                            String.class, roleId));
        }
        UUID caller = access.currentSubjectId();
        bindings.replace(unit.id(), List.copyOf(requested), caller);
        Set<UUID> affected = new TreeSet<>();
        for (OrgUnitReadRepository.MemberRow member : units.findMembers(unit.id(), unit.path(), true)) {
            affected.addAll(members.ownedWorkspaceIds(member.memberKind(), member.memberId()));
        }
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("unitId", unit.id().toString());
        detail.put("principalId", unit.id().toString());
        var rolesNode = detail.putArray("roleIds");
        List.copyOf(requested).stream().map(UUID::toString).forEach(rolesNode::add);
        var affectedNode = detail.putArray("affectedWorkspaceIds");
        affected.stream().map(UUID::toString).forEach(affectedNode::add);
        audit.recordInstanceDurableChange(access.currentActorId(), AUDIT_EVENT, "org_unit_role_binding",
                unit.id().toString(), detail.toString());
        return new OrgUnitWireView.PresetBindings(bindings.findRoleIds(unit.id()));
    }
}
