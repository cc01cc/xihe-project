package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.OrgUnitNameKeys;
import com.cc01cc.p.xihe.cp.instance.OrgUnitWireView;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class OrgUnitReadService {
    public static final String READ_ATOM = ToolFaceRegistry.ACTION_READ_ORG_UNIT_MEMBERS;
    private final OrgUnitReadRepository units;
    private final OrgUnitAccess access;
    public OrgUnitReadService(OrgUnitReadRepository units, OrgUnitAccess access) {
        this.units = units;
        this.access = access;
    }
    @Transactional(readOnly = true)
    public OrgUnitWireView.NodeList list(String parentIdValue, String q) {
        return list(parentIdValue, q, null);
    }
    @Transactional(readOnly = true)
    public OrgUnitWireView.NodeList list(String parentIdValue, String q, String locale) {
        OrgUnitAccess.Scope scope = access.resolve(READ_ATOM);
        if (q != null && !q.isBlank()) {
            List<OrgUnitReadRepository.UnitRow> hits = units.searchByName(q.trim(), scope.path());
            return new OrgUnitWireView.NodeList(nodes(hits, scope, locale));
        }
        UUID parentId = OrgUnitAccess.parseUuid(parentIdValue, "INVALID_ORG_UNIT_ID");
        if (parentId == null) {
            List<OrgUnitReadRepository.UnitRow> top = scope.path() == null
                    ? units.findChildren(null)
                    : List.of(units.findUnit(scope.unitId()).orElseThrow(OrgUnitAccess::notFound));
            return new OrgUnitWireView.NodeList(nodes(top, scope, locale));
        }
        OrgUnitReadRepository.UnitRow parent = units.findUnit(parentId)
                .orElseThrow(OrgUnitAccess::notFound);
        scope.requireWithin(parent.path());
        return new OrgUnitWireView.NodeList(nodes(units.findChildren(parentId), scope, locale));
    }
    @Transactional(readOnly = true)
    public OrgUnitWireView.MemberList members(String unitIdValue, boolean includeDescendants) {
        OrgUnitAccess.Scope scope = access.resolve(READ_ATOM);
        UUID unitId = OrgUnitAccess.parseUuid(unitIdValue, "INVALID_ORG_UNIT_ID");
        if (unitId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ORG_UNIT_ID",
                    "unitId must be a UUID");
        }
        OrgUnitReadRepository.UnitRow unit = units.findUnit(unitId)
                .orElseThrow(OrgUnitAccess::notFound);
        scope.requireWithin(unit.path());
        List<OrgUnitWireView.Member> members = units.findMembers(unit.id(), unit.path(), includeDescendants)
                .stream()
                .map(m -> new OrgUnitWireView.Member(
                        m.memberKind(), m.memberId(), m.orgUnitId(), m.displayName(), m.origin()))
                .toList();
        return new OrgUnitWireView.MemberList(members);
    }
    private List<OrgUnitWireView.Node> nodes(List<OrgUnitReadRepository.UnitRow> rows,
                                            OrgUnitAccess.Scope scope, String locale) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<UUID> parents = units.parentsOf(rows.stream().map(OrgUnitReadRepository.UnitRow::id).toList());
        return rows.stream()
                .filter(row -> scope.path() == null || OrgUnitAccess.within(row.path(), scope.path()))
                .map(row -> new OrgUnitWireView.Node(
                        row.id(), OrgUnitNameKeys.label(row.nameKey(), row.name(), locale),
                        row.parentId(), row.depth(), parents.contains(row.id()), row.kind()))
                .toList();
    }
}
