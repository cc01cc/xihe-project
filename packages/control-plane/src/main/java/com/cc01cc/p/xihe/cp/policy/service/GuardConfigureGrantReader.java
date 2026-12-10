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

/**
 * task-1912: answers whether a guard holds an explicit {@code configure} grant scoped to
 * {@code org_unit:<中枢组>}, and whether the central group exists on its org path.
 *
 * <p><b>Where the grant is read from, and why not from the org-unit expander.</b> The card says
 * "只有显式 grant 到 {@code org_unit:<中枢组>} 的 {@code configure} 类 atom 才允许 apply".
 * {@code OrgUnitGovernancePolicy} (task-1909) deliberately restricts org-unit role bindings to
 * three governance atoms, and task-1909's card forbids making the central group a "超级部门"
 * (no automatic management authority). So a configure atom cannot arrive through an org-unit
 * role binding; it must be an <b>explicit grant row</b> whose subject is the guard principal and
 * whose permission resource names the central unit. This reader therefore reads the same grant
 * rows the authorization path evaluates ({@link GrantSources#EVALUATION_SOURCES}) and applies the
 * two conditions itself:</p>
 *
 * <ol>
 *   <li>the guard principal is an active member of the central group (or a unit below it on the
 *       same chain), i.e. the scope predicate the card's {@code org_unit:<中枢组>} names;</li>
 *   <li>a granted permission is a configure-family atom whose resource pattern covers
 *       {@code org_unit:<centralGroupId>}.</li>
 * </ol>
 *
 * <p>A configure grant at workspace or instance scope (wildcard {@code *}) is deliberately
 * <b>not</b> accepted: the card requires the grant to be scoped to the central group, and treating
 * a broader grant as satisfying it would silently widen the apply surface.</p>
 */
@Service
public class GuardConfigureGrantReader {

    /** The atoms whose holding the card treats as a "configure 类 atom". */
    public static final Set<String> CONFIGURE_ATOMS = Set.of(
            ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
            ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY);

    /** The resource namespace the card uses for the central group ({@code org_unit:<id>}). */
    public static final String ORG_UNIT_RESOURCE_PREFIX = "org_unit:";

    static final String MEMBER_AGENT_PRINCIPAL = "agent_principal";
    private static final int MAX_REFS = 8;

    /** One guard's central-group facts. Empty sets mean "no grant", never "unknown, assume". */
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

    /** Reads the guard's central-group membership and its explicit configure grant. Never caches. */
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
            // Fail closed: an unreadable grant store is "no grant", never "granted".
            return NONE;
        }
        return new Snapshot(true, centralId, Set.copyOf(atoms),
                refs.stream().distinct().limit(MAX_REFS).toList());
    }

    /**
     * The central unit on the guard's own org path. A guard is a member of one unit
     * ({@code org_unit_members} primary key), so this is the stored {@code kind} of that unit or of
     * an ancestor — {@code central} only, exactly the classification task-1909 introduced.
     */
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
                // A stored value outside the closed set cannot make the guard central.
            }
        }
        return null;
    }

    /**
     * The guard's own grant rows under the evaluation source set. These are the rows an
     * authorization decision already reads; this reader adds no second grant store.
     */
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

    /**
     * Does a stored resource pattern cover the central-group resource?
     *
     * <p>STRICT on purpose: only the exact {@code org_unit:<centralId>} spelling counts. The
     * wildcard {@code *} covers it in the evaluator, but the card requires the grant to be scoped
     * to the central group; accepting {@code *} here would let an instance-wide configure grant
     * satisfy a central-group rule.</p>
     */
    static boolean resourceCovers(String grantedResource, String required) {
        return grantedResource != null && required != null
                && grantedResource.strip().equals(required);
    }

    /**
     * {@code grants.permissions} is a JSON <b>array</b> ({@code [{actionClass, resource?}]}), not
     * an object. Parsing it with the object-only helper failed closed into "no grant" the first
     * time this reader ran; the array parser here is the shape the column actually stores.
     */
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
