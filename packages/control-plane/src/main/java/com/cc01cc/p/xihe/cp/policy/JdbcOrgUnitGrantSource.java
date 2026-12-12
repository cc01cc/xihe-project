package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitGrantRowsRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class JdbcOrgUnitGrantSource implements OrgUnitGrantSource {
    private static final Logger logger = LoggerFactory.getLogger(JdbcOrgUnitGrantSource.class);
    private static final OrgUnitGrantExpander.Rows EMPTY =
            new OrgUnitGrantExpander.Rows(List.of(), List.of(), List.of());
    private final OrgUnitGrantRowsRepository rows;
    private final ObjectMapper objectMapper;
    public JdbcOrgUnitGrantSource(OrgUnitGrantRowsRepository rows, ObjectMapper objectMapper) {
        this.rows = rows;
        this.objectMapper = objectMapper;
        logger.debug("[POLICY] event=org_unit_grant_source_wired table=org_unit_preset_bindings");
    }
    @Override
    public OrgUnitGrantExpander.Rows rowsFor(OrgUnitGrantExpander.MemberRef member) {
        if (member == null || member.memberKind() == null || member.memberId() == null) {
            return EMPTY;
        }
        List<OrgUnitGrantRowsRepository.UnitRow> chain =
                rows.memberUnitChain(member.memberKind(), member.memberId());
        if (chain.isEmpty()) {
            return EMPTY;
        }
        List<OrgUnitGrantExpander.UnitRow> units = new ArrayList<>(chain.size());
        for (OrgUnitGrantRowsRepository.UnitRow unit : chain) {
            units.add(new OrgUnitGrantExpander.UnitRow(unit.id(), unit.path(), unit.kind()));
        }
        List<OrgUnitGrantExpander.MembershipRow> memberships = List.of(
                new OrgUnitGrantExpander.MembershipRow(member.memberKind(), member.memberId(),
                        ownUnitId(chain)));
        return new OrgUnitGrantExpander.Rows(units, memberships, bindings(member));
    }
    private static UUID ownUnitId(List<OrgUnitGrantRowsRepository.UnitRow> chain) {
        return chain.get(chain.size() - 1).id();
    }
    private List<OrgUnitGrantExpander.RoleBindingRow> bindings(OrgUnitGrantExpander.MemberRef member) {
        List<OrgUnitGrantRowsRepository.BindingRow> joined =
                rows.bindingsOnMemberChain(member.memberKind(), member.memberId());
        Map<String, List<OrgUnitGrantRowsRepository.BindingRow>> byBinding = new LinkedHashMap<>();
        for (OrgUnitGrantRowsRepository.BindingRow row : joined) {
            byBinding.computeIfAbsent(row.orgUnitId() + "|" + row.roleId(), key -> new ArrayList<>())
                    .add(row);
        }
        List<OrgUnitGrantExpander.RoleBindingRow> bindings = new ArrayList<>(byBinding.size());
        for (List<OrgUnitGrantRowsRepository.BindingRow> sameBinding : byBinding.values()) {
            bindings.add(toBinding(sameBinding));
        }
        return bindings;
    }
    private OrgUnitGrantExpander.RoleBindingRow toBinding(
            List<OrgUnitGrantRowsRepository.BindingRow> sameBinding) {
        OrgUnitGrantRowsRepository.BindingRow first = sameBinding.get(0);
        LinkedHashSet<String> atoms = new LinkedHashSet<>();
        ArrayNode permissions = objectMapper.createArrayNode();
        for (OrgUnitGrantRowsRepository.BindingRow row : sameBinding) {
            if (row.actionClass() == null) {
                continue;
            }
            if (AtomNames.isCapabilityFamily(row.actionClass())) {
                continue;
            }
            atoms.add(row.actionClass());
            String resource = materializedResource(row.actionClass(), row.resourcePattern());
            ObjectNode atom = objectMapper.createObjectNode();
            atom.put("actionClass", row.actionClass());
            if (resource != null) {
                atom.put("resource", resource);
            }
            permissions.add(atom);
        }
        return new OrgUnitGrantExpander.RoleBindingRow(first.orgUnitId(), first.roleId(),
                first.roleName(), List.copyOf(atoms), permissions);
    }
    private static String materializedResource(String actionClass, String resourcePattern) {
        if (!PermissionAtomCatalog.isActionAtom(actionClass)) {
            throw new IllegalStateException("Unknown permission atom in grant_preset_atoms: " + actionClass);
        }
        PermissionAtomCatalog.requireScopeCompatible(actionClass, OrgUnitGrantExpander.SCOPE_INSTANCE);
        return resourcePattern == null || PermissionAtomCatalog.WILDCARD.equals(resourcePattern)
                ? null : resourcePattern;
    }
}
