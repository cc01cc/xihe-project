package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PLAN-0610 T1.2: the built-in access-role catalog.
 *
 * <p>V87 seeds these rows for PostgreSQL; this class is the same catalog expressed in code so a
 * schema built from the entities (the H2 test profile, where Flyway is disabled) is seeded too,
 * and so `scope_class` stays in {@link PermissionAtomCatalog} (round-2 P1). The two sides must
 * agree: {@code DynamicGrantPresetMigrationTest} asserts the migrated rows equal
 * {@link #presetSeeds()}, which turns any drift into a failing test instead of a silent split.</p>
 *
 * <p>Ids are fixed constants shared with V87 so the bootstrap is idempotent and cross-checkable.</p>
 */
@Component
public class SystemGrantPresetCatalog {

    private static final Logger logger = LoggerFactory.getLogger(SystemGrantPresetCatalog.class);

    public static final UUID SUPER_ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
    public static final UUID ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000002");
    public static final UUID USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000003");
    public static final UUID WS_OWNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000004");
    public static final UUID WS_EDITOR_ID = UUID.fromString("00000000-0000-4000-8000-000000000005");
    public static final UUID WS_VIEWER_ID = UUID.fromString("00000000-0000-4000-8000-000000000006");
    /** 2026-11-04 ruling (task-25): the non-administrative delegation role for agent principals. */
    public static final UUID AGENT_DELEGATOR_ID = UUID.fromString("00000000-0000-4000-8000-000000000007");
    /**
     * D-174 (user ruling): the default instance role bound to a freshly created agent principal.
     * Originally "human USER minus {@code CREATE_OWN_AGENT}"; BL-312 (user ruling 2026-11-09)
     * removed that atom from the vocabulary entirely, so AGENT_USER is now simply the base set.
     * Human USER stays untouched apart from the same atom removal; migration V127 rebinds the
     * legacy agent seed bindings (stack-1: 40 rows).
     */
    public static final UUID AGENT_USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000008");

    /**
     * DSD-1500 (Q-93) R3 "A": three preset roles so an agent can work without executing. They are
     * ordinary built-in roles with fixed ids (same id space as V87/V127), NOT a new binding tier:
     * the scope of a role lives on the binding (see {@code GrantPreset}), so the same role may be
     * bound at instance scope (reach) and at workspace scope (cap reach) — exec needs both, because
     * {@code GrantIntersectionEvaluator.allows} intersects every level of the principal path.
     */
    public static final UUID AGENT_READER_ID = UUID.fromString("00000000-0000-4000-8000-000000000009");
    public static final UUID AGENT_WORKER_ID = UUID.fromString("00000000-0000-4000-8000-000000000010");
    public static final UUID WS_RUNNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000011");
    /**
     * M2-3 (task-835): the org-unit governance preset. It is an ordinary built-in preset bound
     * <b>inside an org unit</b>; its atom set is exactly the D-1118 whitelist
     * ({@link OrgUnitGovernancePolicy#governanceAtoms()}), so {@code isGovernanceRole} accepts it.
     */
    public static final UUID ORG_LEADER_ID = UUID.fromString("00000000-0000-4000-8000-000000000012");

    public static final String SUPER_ADMIN = "SUPER_ADMIN";
    public static final String ADMIN = "ADMIN";
    public static final String USER = "USER";
    public static final String WS_OWNER = "WS_OWNER";
    public static final String WS_EDITOR = "WS_EDITOR";
    public static final String WS_VIEWER = "WS_VIEWER";
    public static final String AGENT_DELEGATOR = "AGENT_DELEGATOR";
    /** D-174: agent default instance role (the base set; BL-312 removed CREATE_OWN_AGENT). */
    public static final String AGENT_USER = "AGENT_USER";

    /**
     * DSD-1500 (Q-93) R3: read-only agent preset — the agent counterpart of WS_VIEWER. Read plus the
     * workspace runtime channel, nothing that writes.
     */
    public static final String AGENT_READER = "AGENT_READER";
    /**
     * DSD-1500 (Q-93) R3: read/write agent preset without exec — the "works without executing"
     * middle ground the session-permission ladder needs (read-only and full are not enough).
     */
    public static final String AGENT_WORKER = "AGENT_WORKER";
    /**
     * DSD-1500 (Q-93) R2/R3: the workload preset that carries exec. After R2 exec left the agent
     * defaults, so execution is now an explicit, per-principal act: bind WS_RUNNER at instance scope
     * (reach) and let the workspace side grant exec as well (cap or workspace-scope binding).
     */
    public static final String WS_RUNNER = "WS_RUNNER";
    /** M2-3 (V162 comment): the org-unit governance preset. */
    public static final String ORG_LEADER = "ORG_LEADER";

    /** The three instance-level system roles, used to keep one tier binding per user. */
    public static final List<String> INSTANCE_TIER_PRESETS = List.of(SUPER_ADMIN, ADMIN, USER);

    /**
     * task-859: the workspace preset a newly created agent principal is bound to when the caller
     * supplies no explicit preset set. It lives here, next to the seeds, because "what a fresh agent
     * gets by default" is a default-grant fact — {@code AgentPrincipalService} reading a local
     * literal would be a second source of truth that drifts the day the seed changes.
     */
    public static final String DEFAULT_AGENT_WORKSPACE_PRESET = WS_EDITOR;

    public record AtomRef(String actionClass, String resourcePattern) {

        static AtomRef wildcard(String actionClass) {
            String canonical = PermissionAtomCatalog.isCapabilityAtom(actionClass)
                    ? AtomNames.capability(actionClass)
                    : AtomNames.action(actionClass);
            // task-835: the canonical resource comes from the registry (credential:* for the
            // credential family, `$request` for approve — never `*` for approve, or one approval
            // would cover every resource).
            return new AtomRef(canonical, ResourceNamespaces.canonicalResourceFor(actionClass));
        }
    }

    public record PresetSeed(UUID id, String name, String displayName, String description, List<AtomRef> atoms) {
    }

    /** The complete {@code mcp:*} ceiling (all gateway actions), for SUPER_ADMIN and ADMIN. */
    public static List<AtomRef> mcpCeilingAtoms() {
        return PermissionCatalogData.mcpCeilingAtoms();
    }

    private final GrantPresetRepository roleRepository;
    private final GrantPresetAtomRepository permissionRepository;

    public SystemGrantPresetCatalog(GrantPresetRepository roleRepository,
                                   GrantPresetAtomRepository permissionRepository) {
        this.roleRepository = roleRepository;
        this.permissionRepository = permissionRepository;
    }

    /** The built-in catalog: 3 instance roles (SUPER_ADMIN/ADMIN/USER) + 3 workspace roles. */
    public static List<PresetSeed> presetSeeds() {
        return PermissionCatalogData.presetSeeds();
    }

    public Optional<UUID> roleIdByName(String name) {
        return roleRepository.findByName(name).map(GrantPreset::getId);
    }

    /**
     * Idempotent bootstrap of the built-in catalog. Missing roles/atoms are inserted; existing
     * system rows are left untouched (V87 is the canonical writer on PostgreSQL).
     */
    @Transactional
    public void ensureSeeded() {
        int insertedRoles = 0;
        int insertedAtoms = 0;
        for (PresetSeed seed : presetSeeds()) {
            GrantPreset role = roleRepository.findByName(seed.name()).orElse(null);
            if (role == null) {
                role = roleRepository.save(new GrantPreset(seed.id(), seed.name(), seed.displayName(),
                        seed.description(), true));
                insertedRoles++;
            }
            UUID roleId = role.getId();
            java.util.Set<String> existing = new java.util.HashSet<>();
            permissionRepository.findByIdRoleId(roleId).forEach(row ->
                    existing.add(row.actionClass() + "|" + row.resourcePattern()));
            for (AtomRef atom : seed.atoms()) {
                if (existing.add(atom.actionClass() + "|" + atom.resourcePattern())) {
                    permissionRepository.save(new GrantPresetAtom(roleId,
                            atom.actionClass(), atom.resourcePattern()));
                    insertedAtoms++;
                }
            }
        }
        if (insertedRoles > 0 || insertedAtoms > 0) {
            logger.info("[POLICY] event=system_access_role_catalog_seeded roles={} atoms={}",
                    insertedRoles, insertedAtoms);
        }
    }
}
