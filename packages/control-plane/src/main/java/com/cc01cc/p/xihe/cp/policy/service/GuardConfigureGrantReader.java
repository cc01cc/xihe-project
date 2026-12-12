package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.policy.AtomNames;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitGrantRowsRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitKind;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class GuardConfigureGrantReader {
    public static final Set<String> CONFIGURE_ATOMS = Set.of(
            ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
            ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY);
    public static final String ORG_UNIT_RESOURCE_PREFIX = "org_unit:";
    static final String MEMBER_AGENT_PRINCIPAL = "agent_principal";
    private static final int MAX_REFS = 8;
    public record Snapshot(
            boolean centralMember,
            UUID centralGroupId,
            Set<String> centralConfigureAtoms,
            List<String> grantRefs) {
        public boolean configureGranted() {
            return centralMember && !centralConfigureAtoms.isEmpty();
        }
    }
    static final Snapshot NONE = new Snapshot(false, null, Set.of(), List.of());
    private final JdbcTemplate jdbc;
    private final OrgUnitGrantRowsRepository rows;
    public GuardConfigureGrantReader(JdbcTemplate jdbc, OrgUnitGrantRowsRepository rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }
    public Snapshot snapshot(UUID guardPrincipalId) {
        if (guardPrincipalId == null) {
            return NONE;
        }
        UUID centralId = centralGroupOnChain(guardPrincipalId);
        if (centralId == null) {
            return NONE;
        }
        String resource = ORG_UNIT_RESOURCE_PREFIX + centralId;
        Set<String> atoms = new LinkedHashSet<>();
        List<String> refs = new ArrayList<>();
        try {
            for (com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant grant :
                    grantsOf(guardPrincipalId)) {
                if (grant.getPermissions() == null || !grant.getPermissions().isArray()) {
                    continue;
                }
                for (JsonNode permission : grant.getPermissions()) {
                    String action = permission.path("actionClass").asText("");
                    String grantedResource = permission.path("resource").asText("*");
                    if (!CONFIGURE_ATOMS.contains(AtomNames.bare(action))) {
                        continue;
                    }
                    if (!resourceCovers(grantedResource, resource)) {
                        continue;
                    }
                    atoms.add(action);
                    refs.add("grant:" + grant.getId() + "@" + grantedResource);
                }
            }
        } catch (RuntimeException unreadable) {
            return NONE;
        }
        return new Snapshot(true, centralId, Set.copyOf(atoms),
                refs.stream().distinct().limit(MAX_REFS).toList());
    }
    private UUID centralGroupOnChain(UUID guardPrincipalId) {
        List<OrgUnitGrantRowsRepository.UnitRow> chain =
                rows.memberUnitChain(MEMBER_AGENT_PRINCIPAL, guardPrincipalId);
        for (OrgUnitGrantRowsRepository.UnitRow unit : chain) {
            if (unit.kind() == null) {
                continue;
            }
            try {
                if (OrgUnitKind.parse(unit.kind()) == OrgUnitKind.CENTRAL) {
                    return unit.id();
                }
            } catch (RuntimeException unknownKind) {
            }
        }
        return null;
    }
    private List<com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant> grantsOf(UUID principalId) {
        return jdbc.query("""
                SELECT id, granter_type, granter_id, subject_type, subject_id, permissions::text
                       AS permissions_json, source, role_name, origin_preset_id, template_name,
                       scope_type, scope_id
                FROM grants
                WHERE subject_type = 'agent_principal'
                  AND subject_id = ?
                  AND source = ANY (string_to_array(?, E','))
                """, (rs, rowNum) -> {
            com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant grant =
                    new com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant();
            grant.setId(rs.getObject("id", UUID.class));
            grant.setGranterType(rs.getString("granter_type"));
            grant.setGranterId(rs.getObject("granter_id", UUID.class));
            grant.setSubjectType(rs.getString("subject_type"));
            grant.setSubjectId(rs.getObject("subject_id", UUID.class));
            grant.setPermissions(permissions(rs.getString("permissions_json")));
            grant.setSource(rs.getString("source"));
            grant.setRoleName(rs.getString("role_name"));
            grant.setOriginPresetId(rs.getObject("origin_preset_id", UUID.class));
            grant.setTemplateName(rs.getString("template_name"));
            grant.setScopeType(rs.getString("scope_type"));
            grant.setScopeId(rs.getObject("scope_id", UUID.class));
            return grant;
        }, principalId, String.join(",", GrantSources.EVALUATION_SOURCES));
    }
    static boolean resourceCovers(String grantedResource, String required) {
        return grantedResource != null && required != null
                && grantedResource.strip().equals(required);
    }
    private static JsonNode permissions(String json) {
        try {
            if (json == null || json.isBlank()) {
                return tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            }
            JsonNode node = PERMISSION_MAPPER.readTree(json);
            if (!node.isArray()) {
                throw new IllegalArgumentException("grants.permissions must be an array");
            }
            return node;
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new IllegalArgumentException("grants.permissions is invalid", invalid);
        }
    }
    private static final tools.jackson.databind.ObjectMapper PERMISSION_MAPPER =
            new tools.jackson.databind.ObjectMapper();
}
