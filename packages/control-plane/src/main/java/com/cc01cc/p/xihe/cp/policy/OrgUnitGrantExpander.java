package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitKind;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
public final class OrgUnitGrantExpander {
    public static final String SOURCE = "org_unit";
    public static final String GRANTER_ORG_UNIT = "org_unit";
    public static final String SCOPE_INSTANCE = "instance";
    public static final String MEMBER_HUMAN = "human";
    public static final String MEMBER_AGENT_PRINCIPAL = "agent_principal";
    private static final JsonNode NO_PERMISSIONS = JsonNodeFactory.instance.arrayNode();
    public enum NonGovernanceRolePolicy {
        FILTER,
        STRICT
    }
    public record UnitRow(UUID id, String path, String kind) {
        public UnitRow(UUID id, String path) {
            this(id, path, null);
        }
    }
    public record MembershipRow(String memberKind, UUID memberId, UUID orgUnitId) {
    }
    public record RoleBindingRow(UUID orgUnitId, UUID roleId, String roleName, List<String> atoms,
                                 JsonNode permissions) {
    }
    public record Rows(List<UnitRow> units, List<MembershipRow> members, List<RoleBindingRow> bindings) {
    }
    public record MemberRef(String memberKind, UUID memberId) {
    }
    public List<AuthorizationGrant> expand(MemberRef member, Rows rows) {
        return expand(member, rows, NonGovernanceRolePolicy.FILTER);
    }
    public List<AuthorizationGrant> expand(MemberRef member, Rows rows, NonGovernanceRolePolicy policy) {
        Objects.requireNonNull(member, "member");
        Objects.requireNonNull(member.memberKind(), "member.memberKind");
        Objects.requireNonNull(member.memberId(), "member.memberId");
        NonGovernanceRolePolicy effective = policy == null ? NonGovernanceRolePolicy.FILTER : policy;
        Rows input = rows == null ? new Rows(List.of(), List.of(), List.of()) : rows;
        Map<UUID, UnitRow> unitsById = new LinkedHashMap<>();
        Map<String, UnitRow> unitsByPath = new LinkedHashMap<>();
        for (UnitRow unit : nullSafe(input.units())) {
            if (unit == null) {
                continue;
            }
            unitsById.put(unit.id(), unit);
            unitsByPath.put(unit.path(), unit);
        }
        LinkedHashSet<UUID> ownUnitIds = new LinkedHashSet<>();
        for (MembershipRow membership : nullSafe(input.members())) {
            if (membership != null
                    && member.memberKind().equals(membership.memberKind())
                    && member.memberId().equals(membership.memberId())) {
                ownUnitIds.add(membership.orgUnitId());
            }
        }
        if (ownUnitIds.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<UUID> chainUnitIds = new LinkedHashSet<>();
        for (UUID ownUnitId : ownUnitIds) {
            UnitRow own = unitsById.get(ownUnitId);
            if (own == null) {
                throw new IllegalStateException(
                        "org_unit_members points at a unit with no org_units row: " + ownUnitId);
            }
            String centralBoundary = centralBoundary(own, unitsByPath);
            for (String ancestorPath : ancestorPaths(own.path())) {
                if (centralBoundary != null && !isAtOrBelow(ancestorPath, centralBoundary)) {
                    continue;
                }
                UnitRow ancestor = unitsByPath.get(ancestorPath);
                if (ancestor == null) {
                    throw new IllegalStateException("org_units.path is not fully materialised: missing row '"
                            + ancestorPath + "' while expanding '" + own.path() + "'");
                }
                if (stopsInheritance(ancestor)) {
                    chainUnitIds.clear();
                }
                chainUnitIds.add(ancestor.id());
            }
        }
        Map<String, RoleBindingRow> chainBindings = new LinkedHashMap<>();
        for (RoleBindingRow binding : nullSafe(input.bindings())) {
            if (binding == null || !chainUnitIds.contains(binding.orgUnitId())) {
                continue;
            }
            chainBindings.putIfAbsent(binding.orgUnitId() + "|" + binding.roleId(), binding);
        }
        if (chainBindings.isEmpty()) {
            return List.of();
        }
        List<RoleBindingRow> accepted = effective == NonGovernanceRolePolicy.STRICT
                ? requireGovernanceBindings(chainBindings.values())
                : OrgUnitGovernancePolicy.filterGovernanceRoles(chainBindings.values(), RoleBindingRow::atoms);
        return accepted.stream().map(binding -> toGrant(binding, member)).toList();
    }
    private static String centralBoundary(UnitRow own, Map<String, UnitRow> unitsByPath) {
        String boundary = null;
        for (String path : ancestorPaths(own.path())) {
            UnitRow row = unitsByPath.get(path);
            if (row != null && stopsInheritance(row)) {
                boundary = path;
            }
        }
        return boundary;
    }
    private static boolean isAtOrBelow(String path, String boundary) {
        return path.equals(boundary) || path.startsWith(boundary + ".");
    }
    public static List<String> ancestorPaths(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("org unit path must not be blank");
        }
        String[] labels = path.split("\\.");
        List<String> chain = new ArrayList<>(labels.length);
        StringBuilder prefix = new StringBuilder();
        for (String label : labels) {
            if (label.isBlank()) {
                throw new IllegalArgumentException("org unit path has an empty ltree label: " + path);
            }
            if (prefix.length() > 0) {
                prefix.append('.');
            }
            prefix.append(label);
            chain.add(prefix.toString());
        }
        return chain;
    }
    private static boolean stopsInheritance(UnitRow unit) {
        return unit.kind() != null && OrgUnitKind.parse(unit.kind()).stopsGrantInheritance();
    }
    private static List<RoleBindingRow> requireGovernanceBindings(Iterable<RoleBindingRow> bindings) {
        List<RoleBindingRow> accepted = new ArrayList<>();
        for (RoleBindingRow binding : bindings) {
            if (binding.atoms() == null) {
                throw new IllegalStateException("role atoms could not be resolved for role '"
                        + binding.roleName() + "' bound to org unit " + binding.orgUnitId()
                        + "; refusing to expand instead of guessing");
            }
            OrgUnitGovernancePolicy.requireGovernanceRole(binding.roleName(), binding.atoms());
            accepted.add(binding);
        }
        return accepted;
    }
    private static AuthorizationGrant toGrant(RoleBindingRow binding, MemberRef member) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setSubjectType(subjectTypeOf(member.memberKind()));
        grant.setSubjectId(member.memberId());
        grant.setGranterType(GRANTER_ORG_UNIT);
        grant.setGranterId(binding.orgUnitId());
        grant.setSource(SOURCE);
        grant.setRoleName(binding.roleName());
        grant.setPermissions(binding.permissions() == null ? NO_PERMISSIONS : binding.permissions());
        grant.setScopeType(SCOPE_INSTANCE);
        grant.setScopeId(null);
        return grant;
    }
    private static String subjectTypeOf(String memberKind) {
        return switch (memberKind) {
            case MEMBER_HUMAN -> GrantPrincipalPathResolver.USER;
            case MEMBER_AGENT_PRINCIPAL -> GrantPrincipalPathResolver.AGENT_PRINCIPAL;
            default -> throw new IllegalArgumentException("unknown org_unit_members.member_kind: '"
                    + memberKind + "' (V164 CHECK allows only '" + MEMBER_HUMAN + "', '"
                    + MEMBER_AGENT_PRINCIPAL + "')");
        };
    }
    private static <T> List<T> nullSafe(List<T> rows) {
        return rows == null ? List.of() : rows;
    }
}
