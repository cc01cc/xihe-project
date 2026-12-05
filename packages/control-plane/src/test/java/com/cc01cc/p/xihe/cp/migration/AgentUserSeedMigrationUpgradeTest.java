package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0651 ⑥ (D-174, V127): AGENT_USER becomes the agent default role.
 * Fresh side: the migrated catalog seeds are exactly right and the sibling seeded agent roles carry
 * no agent-forbidden atom. Upgrade side: the measured 40-row legacy shape (agent seed binding to
 * USER with a materialized CREATE_OWN_AGENT grant) is rebind-in-place by V127 — 40 → 40, seeds
 * preserved, the forbidden atom stripped, seven atoms present (PLAN-0691 T1.3 added
 * PLUGIN_INVOKE to the base set), and human USER grants untouched. BL-312 (V147) removed the atom
 * from the catalog and seeds, so the upgrade fixture re-creates the legacy materialized rows by
 * direct insert — the migration must strip rows the current vocabulary can no longer produce.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentUserSeedMigrationUpgradeTest extends AbstractReusableIntegrationTest {

    private static final int LEGACY_AGENT_SEEDS = 40;

    @Autowired private UserRepository userRepository;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<UUID> principals = new ArrayList<>();
    private final List<UUID> humans = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (UUID principalId : principals) {
            jdbcTemplate.update("DELETE FROM grants WHERE subject_type='agent_principal'"
                    + " AND subject_id=CAST(? AS UUID)", principalId.toString());
            bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectId(
                    "agent_principal", principalId));
            principalRepository.deleteById(principalId);
        }
        principals.clear();
        for (UUID userId : humans) {
            jdbcTemplate.update("DELETE FROM grants WHERE subject_type='user'"
                    + " AND subject_id=CAST(? AS UUID)", userId.toString());
            bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectId("user", userId));
            userRepository.deleteById(userId);
        }
        humans.clear();
    }

    // ---------------------------- fresh side (migrations already applied to this schema) --------

    @Test
    void freshCatalogSeedsAreExactAndSiblingAgentRolesAreClean() {
        // Design change, not drift: PLAN-0691 T1.3 (V137) added PLUGIN_INVOKE to
        // SystemGrantPresetCatalog.BASE_ATOMS (spec/authz-plugin-atoms.md B-4: invoking an
        // already-bound BUILTIN plugin is part of the base set of every non-viewer role), so
        // AGENT_USER — whose seed *is* BASE_ATOMS — went from five atoms to six. The expectation
        // moves with the single source; the atom is seed data, not a role special case.
        // task-188 MVP⑤ (V172, 2026-11-18) added TEAM_TASK_MANAGE to BASE_ATOMS (design §3:
        // a teammate is an agent principal, so claiming/completing board tasks is its base
        // capability), so AGENT_USER went 6 -> 7.
        // DSD-1500 (Q-93) R2 / V179 (2026-11-20) removed exec from the AGENT default stack: the
        // agent seed is now BASE_ATOMS minus exec (SystemGrantPresetCatalog.AGENT_BASE_ATOMS), so
        // AGENT_USER went 7 -> 6 while the human USER default is untouched. This is the assertion
        // that makes "exec is back in the agent default" fail loudly instead of silently.
        // V187 historically added clone to all agent presets. The current catalog keeps clone only
        // on AGENT_DELEGATOR, so AGENT_USER is exactly AGENT_BASE_ATOMS: read/write/delete/network,
        // spawn, plugin invoke, team task, decision propose, calendar write, automation self-manage
        // and scratchpad self-manage. V261 only revokes materialized legacy rows; it does not add
        // or remove a fresh catalog atom.
        assertEquals(catalogAtomCount(SystemGrantPresetCatalog.AGENT_USER_ID),
                permissionRepository.findByIdRoleId(SystemGrantPresetCatalog.AGENT_USER_ID).size(),
                "AGENT_USER seeds exactly AGENT_BASE_ATOMS (no exec, no self-clone)");
        assertEquals(0, permissionRepository.findByIdRoleId(SystemGrantPresetCatalog.AGENT_USER_ID).stream()
                        .filter(row -> ToolFaceRegistry.ACTION_EXEC.equals(row.getId().getActionClass()))
                        .count(),
                "DSD-1500 R2: the agent default INSTANCE role must not carry exec");
        assertEquals(0, permissionRepository.findByIdRoleId(SystemGrantPresetCatalog.AGENT_USER_ID).stream()
                        .filter(row -> com.cc01cc.p.xihe.cp.policy.AtomNames.action("CREATE_OWN_AGENT")
                                .equals(row.getId().getActionClass())).count(),
                "the agent-forbidden atom is never part of AGENT_USER");
        // V129/V130 (BL-345/BL-349, 2026-11-06) added MEMORY_WRITE_SELF to the human USER default:
        // base + SELF. The base set is six atoms since PLAN-0691 T1.3 added PLUGIN_INVOKE (V137);
        // BL-312 (V147, 2026-11-09) removed the former CREATE_OWN_AGENT seed row (7 at that point);
        // PLAN-0750 M1 (G1, 2026-11-10) restored it with user-level semantics (8 at that point);
        // V156 (task-221 / D-1019, 2026-11-12) then seeded MANAGE_PERSONAL_SKILLS onto USER
        // (V156:83-85) because every account owns a personal skill library, so the human USER seed
        // is 7 base + SELF + CREATE_OWN_AGENT + MANAGE_PERSONAL_SKILLS = 10. AGENT_USER keeps its
        // own eleven-atom AGENT_BASE_ATOMS; the three human extras are agent-principal-forbidden
        // (PermissionAtomCatalog.java:96-139), which is exactly why the two roles differ.
        assertEquals(catalogAtomCount(SystemGrantPresetCatalog.USER_ID),
                permissionRepository.findByIdRoleId(SystemGrantPresetCatalog.USER_ID).size(),
                "human USER seeds exactly its registration set (base + SELF + CREATE_OWN_AGENT"
                        + " + MANAGE_PERSONAL_SKILLS); the exact DB-vs-catalog parity is pinned by"
                        + " DefaultSetMigrationParityTest");
        assertTrue(permissionRepository.findByIdRoleId(SystemGrantPresetCatalog.USER_ID).stream()
                        .anyMatch(row -> com.cc01cc.p.xihe.cp.policy.AtomNames.action("CREATE_OWN_AGENT")
                                .equals(row.getId().getActionClass())),
                "PLAN-0750 M1: creating one's own user-level principal is a registration capability"
                        + " again (new semantics: owner = actor, no Workspace binding)");

        // Sibling seeded agent roles: neither may carry an agent-principal-forbidden atom.
        for (String roleName : new String[] {"AGENT_SPAWNER", "AGENT_DELEGATOR"}) {
            GrantPreset role = accessRoleRepository.findByName(roleName).orElse(null);
            if (role == null) {
                continue;
            }
            List<String> atoms = permissionRepository.findByIdRoleId(role.getId()).stream()
                    .map(row -> row.getId().getActionClass()).toList();
            assertNull(PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(atoms),
                    roleName + " must not carry a forbidden atom: " + atoms);
        }
    }

    // ---------------------------- upgrade side (V127 executed against a legacy-shaped fixture) --

    @Test
    void v127RebindsFortyLegacyAgentSeedsInPlaceAndStripsTheForbiddenAtom() throws Exception {
        User granter = newHuman("v127-granter");
        int humanGrantsBefore = grantCountForUser(granter.getId());

        UUID userRoleId = SystemGrantPresetCatalog.USER_ID;
        List<UUID> agentIds = new ArrayList<>();
        for (int i = 0; i < LEGACY_AGENT_SEEDS; i++) {
            AgentPrincipal agent = TestAgentPrincipals.newUserAgentPrincipal(granter.getId());
            agent.setName("v127-agent-" + i + "-" + UUID.randomUUID().toString().substring(0, 8));
            agent.setTemplateSnapshot(new tools.jackson.databind.ObjectMapper().createObjectNode());
            agent.setCreatedByUserId(granter.getId().toString());
            // V247: an Agent Owner is a mandatory ACTIVE-human relation; provenance is not enough.
            agent.setAgentOwnerUserId(granter.getId());
            UUID agentId = principalRepository.saveAndFlush(agent).getId();
            principals.add(agentId);
            agentIds.add(agentId);
            GrantPresetBinding legacySeed = new GrantPresetBinding(userRoleId, "agent_principal",
                    agentId, AccessScope.INSTANCE, null, granter.getId());
            legacySeed.setSeed(true);
            bindingRepository.save(legacySeed);
            materializer.materializeSubject("agent_principal", agentId, granter.getId(), null);
            // The migration under test must strip exactly these rows. Since PLAN-0750 M1 restored
            // the atom, the materializer emits it for a USER-bound agent by itself; the helper only
            // fills the row in when the catalog does not (it is idempotent either way).
            insertLegacyForbiddenGrant(agentId, granter.getId());
        }

        // The legacy shape is in place: seeds point at USER and the forbidden atom is materialized.
        assertEquals(LEGACY_AGENT_SEEDS, seedBindingCount(SystemGrantPresetCatalog.USER_ID),
                "legacy fixture: 40 agent USER seed bindings");
        assertEquals(LEGACY_AGENT_SEEDS, forbiddenGrantCount(agentIds),
                "legacy fixture: CREATE_OWN_AGENT materialized for every USER-bound agent"
                        + " (PLAN-0750 M1 restored it to the human USER seed)");

        runMigration("V127__plan0651_agent_user_default_role.sql");
        // Upgrade path continues past V127: BL-367's forward migration strips the instance-scope SELF
        // row that V129's backfill materialized on legacy agent bindings.
        runMigration("V131__bl367_remove_agent_memory_write_self.sql");
        // V156 (task-221 / D-1019) seeded MANAGE_PERSONAL_SKILLS onto the human USER role, and an
        // agent principal materialized from that legacy USER binding carries it. V159 is the
        // forward strip for exactly that atom — one atom per migration, the same shape as V131
        // (V156 is already applied elsewhere, so it is not edited).
        runMigration("V159__agent_principals_drop_personal_skills_atom.sql");
        // The upgrade path continues past V159: DSD-1500 (Q-93) R2 / V179 strips exec from the
        // agent default stack. V127's own seed row still carries exec (it *created* the AGENT_USER
        // seed in 2026-11), so replaying V179 here is what a real legacy database goes through on
        // its way to HEAD — without it this fixture would assert an atom set HEAD no longer seeds.
        runMigration("V179__dsd1500_agent_exec_retirement_and_presets.sql");
        assertEquals(0, permissionRepository.findByIdRoleId(SystemGrantPresetCatalog.AGENT_USER_ID).stream()
                        .filter(row -> ToolFaceRegistry.ACTION_EXEC.equals(row.getId().getActionClass()))
                        .count(),
                "the replay of V179 leaves AGENT_USER without exec");


        assertEquals(LEGACY_AGENT_SEEDS, seedBindingCount(SystemGrantPresetCatalog.AGENT_USER_ID),
                "40 → 40: every legacy seed is rebound to AGENT_USER");
        assertEquals(0, seedBindingCount(SystemGrantPresetCatalog.USER_ID),
                "no agent seed keeps pointing at the human USER role");
        assertEquals(0, forbiddenGrantCount(agentIds),
                "the agent-forbidden grant is stripped");
        for (UUID agentId : agentIds) {
            // The current AGENT_USER preset has eleven atoms: AGENT_BASE_ATOMS minus nothing
            // else. Clone is not part of the ordinary-agent catalog, so a fresh materialization
            // can never add it; V261 is the forward revoke for legacy materialized rows only.
            assertEquals(catalogAtomCount(SystemGrantPresetCatalog.AGENT_USER_ID),
                    jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                            + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                            + " AND source='assigned' AND scope_type='instance'", Integer.class,
                    agentId.toString()), "newly materialized agents receive exactly AGENT_USER's"
                    + " seed atoms; ordinary-agent clone is not in the catalog");
        }
        // BL-367 处置③: no upgraded agent may hold any AGENT_FORBIDDEN_ATOMS atom. This is the
        // structural guard against a future migration re-materializing SELF (or another forbidden atom).
        for (UUID agentId : agentIds) {
            List<String> atoms = jdbcTemplate.queryForList(
                    "SELECT DISTINCT permissions -> 0 ->> 'actionClass' FROM grants"
                            + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)",
                    String.class, agentId.toString());
            assertNull(PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(atoms),
                    "upgraded agent holds an agent-forbidden atom: " + atoms);
        }

        // Seed/granted_by/scope survive the in-place UPDATE (spot check one row).
        GrantPresetBinding sample = bindingRepository.findBySubjectTypeAndSubjectId(
                "agent_principal", agentIds.get(0)).get(0);
        assertEquals("instance", sample.getScopeType());
        assertTrue(sample.isSeed(), "the seed flag survives the rebind");
        assertEquals(granter.getId(), sample.getGrantedBy());

        // human USER: zero change (bindings and grants both).
        assertEquals(humanGrantsBefore, grantCountForUser(granter.getId()),
                "human USER grants are untouched by V127");
    }

    /**
     * task-1855: V261's forward revoke. A database that materialized the historical all-agent
     * clone projection has ordinary agents holding a single-atom {@code action:clone} grant with
     * no origin. Deleting the preset atom cannot remove it; the migration must revoke exactly
     * those rows while keeping the delegator's legitimate clone.
     */
    @Test
    void v261RevokesMaterializedOrdinaryAgentCloneButKeepsTheDelegatorClone() throws Exception {
        User granter = newHuman("v261-granter");
        UUID ordinaryAgent = saveAgentBoundToPreset(granter, SystemGrantPresetCatalog.AGENT_USER_ID);
        UUID delegator = saveAgentBoundToPreset(granter, SystemGrantPresetCatalog.AGENT_DELEGATOR_ID);
        insertCloneGrant(ordinaryAgent, granter.getId());
        insertCloneGrant(delegator, granter.getId());

        assertEquals(1, cloneGrantCount(ordinaryAgent), "fixture: historical ordinary-agent clone");
        assertEquals(1, cloneGrantCount(delegator), "fixture: legitimate delegator clone");

        runMigration("V261__agent_owner_and_clone_preset_parity.sql");

        assertEquals(0, cloneGrantCount(ordinaryAgent),
                "V261 must revoke the materialized ordinary-agent clone grant");
        assertEquals(1, cloneGrantCount(delegator),
                "the AGENT_DELEGATOR clone grant must survive the revoke");
    }

    private UUID saveAgentBoundToPreset(User owner, UUID presetId) {
        AgentPrincipal agent = TestAgentPrincipals.newUserAgentPrincipal(owner.getId());
        agent.setName("v261-agent-" + UUID.randomUUID().toString().substring(0, 8));
        agent.setTemplateSnapshot(new tools.jackson.databind.ObjectMapper().createObjectNode());
        agent.setCreatedByUserId(owner.getId().toString());
        agent.setAgentOwnerUserId(owner.getId());
        UUID agentId = principalRepository.saveAndFlush(agent).getId();
        principals.add(agentId);
        bindingRepository.save(new GrantPresetBinding(presetId, "agent_principal",
                agentId, AccessScope.INSTANCE, null, owner.getId()));
        return agentId;
    }

    private void insertCloneGrant(UUID agentId, UUID granterId) {
        jdbcTemplate.update("INSERT INTO grants (id, granter_type, granter_id, subject_type,"
                        + " subject_id, permissions, source, scope_type, scope_id, read_state)"
                        + " VALUES (gen_random_uuid(), 'user', CAST(? AS UUID), 'agent_principal',"
                        + " CAST(? AS UUID), '[{\"actionClass\": \"action:clone\","
                        + " \"resource\": \"*\"}]'::jsonb, 'assigned', 'instance', NULL, 'read')",
                granterId.toString(), agentId.toString());
    }

    private int cloneGrantCount(UUID agentId) {
        Integer count = jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                        + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                        + " AND source='assigned' AND jsonb_array_length(permissions) = 1"
                        + " AND permissions->0->>'actionClass' = 'action:clone'",
                Integer.class, agentId.toString());
        return count == null ? 0 : count;
    }

    private int catalogAtomCount(UUID presetId) {
        return SystemGrantPresetCatalog.presetSeeds().stream()
                .filter(seed -> seed.id().equals(presetId))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("unknown preset " + presetId))
                .atoms().size();
    }

    private void runMigration(String resource) throws Exception {
        String sql = new String(AgentUserSeedMigrationUpgradeTest.class
                .getClassLoader()
                .getResourceAsStream("db/migration/" + resource)
                .readAllBytes(), StandardCharsets.UTF_8);
        // The surrounding schema is at HEAD (V182 renamed the tables), while the replayed file is a
        // historical migration that must not be edited. Translate its legacy vocabulary here so the
        // upgrade fixture still exercises the same statements against the renamed schema.
        // task-933/V186 converted the materialized source value from 'preset' to 'assigned' and the
        // narrowed CHECK rejects the old spelling (23514), so the historical replay must use the
        // post-V186 value on a head-migrated schema.
        sql = sql.replaceAll("(?i)\\b(from|join|into|update|table)\\s+roles\\b", "$1 grant_presets")
                .replace("role_bindings", "grant_preset_bindings")
                .replace("role_permissions", "grant_preset_atoms")
                .replace("'role'", "'assigned'");
        StringBuilder statement = new StringBuilder();
        for (String line : sql.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--")) {
                continue;
            }
            statement.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                jdbcTemplate.execute(statement.toString().replace(";", ""));
                statement.setLength(0);
            }
        }
    }

    private int seedBindingCount(UUID roleId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM grant_preset_bindings"
                + " WHERE subject_type='agent_principal' AND is_seed AND scope_type='instance'"
                + " AND role_id=CAST(? AS UUID)", Integer.class, roleId.toString());
    }

    private int forbiddenGrantCount(List<UUID> agentIds) {
        int total = 0;
        for (UUID agentId : agentIds) {
            total += jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                    + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                    + " AND source='assigned' AND permissions @> "
                    + "'[{\"actionClass\": \"action:CREATE_OWN_AGENT\"}]'::jsonb", Integer.class,
                    agentId.toString());
        }
        return total;
    }

    /**
     * The V91-era materialized row shape. Idempotent since PLAN-0750 M1 (G1) restored the atom:
     * the fixture's agents are bound to the human USER role, whose seed now carries
     * CREATE_OWN_AGENT, so {@code materializeSubject} already produces this exact row and an
     * unconditional INSERT would violate uq_grants_role_atom.
     */
    private void insertLegacyForbiddenGrant(UUID agentId, UUID granterId) {
        Integer existing = jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                        + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                        + " AND source='assigned' AND permissions @> "
                        + "'[{\"actionClass\": \"action:CREATE_OWN_AGENT\"}]'::jsonb",
                Integer.class, agentId.toString());
        if (existing != null && existing > 0) {
            return;
        }
        jdbcTemplate.update("INSERT INTO grants (id, granter_type, granter_id, subject_type,"
                        + " subject_id, permissions, source, scope_type, scope_id, read_state)"
                        + " VALUES (gen_random_uuid(), 'user', CAST(? AS UUID), 'agent_principal',"
                        + " CAST(? AS UUID), '[{\"actionClass\": \"action:CREATE_OWN_AGENT\"}]'::jsonb,"
                        + " 'assigned', 'instance', NULL, 'read')",
                granterId.toString(), agentId.toString());
    }

    private int grantCountForUser(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM grants WHERE subject_type='user'"
                + " AND subject_id=CAST(? AS UUID)", Integer.class, userId.toString());
    }

    private User newHuman(String label) {
        User user = userRepository.saveAndFlush(new User(
                label + "-" + UUID.randomUUID() + "@test.local", "hash", label));
        humans.add(user.getId());
        return user;
    }
}
