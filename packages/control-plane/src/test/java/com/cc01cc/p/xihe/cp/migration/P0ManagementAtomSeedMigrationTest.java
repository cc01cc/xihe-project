package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0651 M1 (T1.1, D51-26/D51-27): V111 seeds the two P0 management atoms and backfills the
 * already-materialized instance-scope subjects, so "who is an instance administrator" stops being a
 * code branch ({@code isInstanceAdmin()}) and becomes a grant.
 *
 * <p>Shape under test: migrate to <b>V110</b> (the last version before this plan), insert a subject
 * that already holds <b>two</b> instance-tier bindings (ADMIN + USER — the exact shape that made
 * V91's first backfill violate {@code uq_grants_role_atom}), then migrate to head and assert:</p>
 *
 * <ol>
 *   <li>the role definitions carry the new atoms for SUPER_ADMIN/ADMIN and {@code workspace:admin}
 *       for ADMIN;</li>
 *   <li>the legacy subject got exactly one materialized row per atom (the {@code DISTINCT ON}
 *       guarantee), and {@code workspace:admin} is <b>not</b> materialized (capability atom,
 *       PLAN-0610 decision #23);</li>
 *   <li>the zero-gap validation query from the migration header returns <b>0</b> rows (this is the
 *       assertion the plan requires instead of a comment in a document);</li>
 *   <li>the default sets stay inside the ruling: WS_OWNER gets neither atom, USER gets neither,
 *       ADMIN does <b>not</b> get {@code MANAGE_WORKSPACE_AGENTS} (14-1: that would widen
 *       {@code requireWorkspaceBindingAuthority} from 403 to allowed), and both new atoms are
 *       forbidden to agent principals (D51-27).</li>
 * </ol>
 */
class P0ManagementAtomSeedMigrationTest {

    private static final UUID LEGACY_USER_ID = UUID.randomUUID();
    private static final UUID SUPER_ADMIN_ID =
            UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final UUID USER_ROLE_ID = UUID.fromString("00000000-0000-4000-8000-000000000003");
    private static final UUID WS_OWNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000004");
    private static final UUID AGENT_USER_ID =
            UUID.fromString("00000000-0000-4000-8000-000000000008");

    private static TestDatabaseProvider.DatabaseRef postgres;
    private static Connection connection;

    @BeforeAll
    static void migrateAcrossThePlanBoundary() throws SQLException {
        postgres = TestDatabaseProvider.emptyDatabase("plan0651_p0");
        String url = postgres.jdbcUrl();
        flyway(url).target(MigrationVersion.fromVersion("110")).load().migrate();
        connection = DriverManager.getConnection(url, postgres.username(), postgres.password());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + LEGACY_USER_ID
                + "', 'p0-" + LEGACY_USER_ID + "@test.local', 'x', 'p0"
                + LEGACY_USER_ID.toString().substring(0, 8) + "')");
        bind(ADMIN_ID, "instance", null);
        bind(USER_ROLE_ID, "instance", null);
        // A second subject that only holds the workspace tier: it must gain nothing from V111.
        MigrateResult head = flyway(url).load().migrate();
        assertTrue(head.migrationsExecuted >= 1, "V111 (and anything newer) must actually run");
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway(String url) {
        return Flyway.configure()
                .dataSource(url, postgres.username(), postgres.password())
                .locations("classpath:db/migration");
    }

    private static void bind(UUID roleId, String scopeType, UUID scopeId) throws SQLException {
        execute("INSERT INTO role_bindings (id, role_id, subject_type, subject_id, scope_type,"
                + " scope_id, granted_by) VALUES ('" + UUID.randomUUID() + "', '" + roleId
                + "', 'user', '" + LEGACY_USER_ID + "', '" + scopeType + "', "
                + (scopeId == null ? "NULL" : "'" + scopeId + "'") + ", '" + LEGACY_USER_ID + "')");
    }

    @Test
    void roleDefinitionsCarryTheNewAtoms() throws SQLException {
        assertEquals(1, atomCount(ADMIN_ID, ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS));
        assertEquals(1, atomCount(ADMIN_ID, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS));
        assertEquals(1, atomCount(ADMIN_ID, PermissionAtomCatalog.CAP_WORKSPACE_ADMIN),
                "workspace:admin joins ADMIN so A9 can stop reading isInstanceAdmin()");
        assertEquals(1, atomCount(SUPER_ADMIN_ID, ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS));
        assertEquals(1, atomCount(SUPER_ADMIN_ID, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS));
        assertEquals(0, atomCount(WS_OWNER_ID, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS),
                "D51-26: WS_OWNER must not be seeded with member management");
        assertEquals(0, atomCount(USER_ROLE_ID, ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS));
    }

    @Test
    void adminDoesNotGainManageWorkspaceAgents() throws SQLException {
        assertEquals(0, atomCount(ADMIN_ID, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS),
                "14-1: seeding it would turn requireWorkspaceBindingAuthority from 403 to allowed");
    }

    @Test
    void legacySubjectGetsOneMaterializedRowPerAtom() throws SQLException {
        assertEquals(1, grantCount("MANAGE_AGENT_PRINCIPALS"),
                "two tier bindings must still yield exactly one row (DISTINCT ON)");
        assertEquals(1, grantCount("MANAGE_WORKSPACE_MEMBERS"));
        assertEquals(0, grantCount(PermissionAtomCatalog.CAP_WORKSPACE_ADMIN),
                "capability atoms are never materialized (PLAN-0610 decision #23)");
    }

    @Test
    void zeroGapValidationQueryReturnsNoRows() throws SQLException {
        String sql = "SELECT count(*) FROM grant_preset_bindings b "
                + "JOIN grant_preset_atoms rp ON rp.role_id = b.role_id "
                + "WHERE rp.action_class IN ('action:MANAGE_AGENT_PRINCIPALS',"
                + "'action:MANAGE_WORKSPACE_MEMBERS') "
                // task-835: grant_preset_atoms carries the canonical spelling, so the reviewed
                // management atoms are named canonically here; the comparison to the grant row stays
                // one expression on both sides.
                // task-967: V186 (task-933 / R39) converted the materialized source value from
                // "preset" to "assigned"; the check keeps the same intent (every bound preset atom
                // has a corresponding grant row), it just names the post-V186 spelling.
                + "  AND NOT EXISTS (SELECT 1 FROM grants g "
                + "                  WHERE g.subject_type='user' AND g.subject_id=b.subject_id "
                + "                    AND g.source='assigned' AND g.scope_type=b.scope_type "
                + "                    AND coalesce(g.scope_id,"
                + "'00000000-0000-0000-0000-000000000000'::uuid)"
                + "                      = coalesce(b.scope_id,"
                + "'00000000-0000-0000-0000-000000000000'::uuid) "
                + "                    AND g.permissions->0->>'actionClass' = rp.action_class)";
        assertEquals(0, scalar(sql), "every bound atom must be materialized, otherwise 403 on deploy");
    }

    @Test
    void noDefaultPolicyRuleTargetsTheManagementAtoms() throws SQLException {
        // D51-30 / T1.1 review: the management atoms become configurable policy domains
        // (builtinActionClasses feeds PolicyRuleService.domains). A seeded rule would make the
        // default verdict non-allow and could lock an administrator out; rule adjudication is
        // retired (PolicyVerdict javadoc), so "no row" is the mechanical form of "default allow".
        assertEquals(0, scalar("SELECT count(*) FROM policy_rules WHERE action_class IN "
                        + "('MANAGE_AGENT_PRINCIPALS','MANAGE_WORKSPACE_MEMBERS')"),
                "no default policy rule may be seeded for the new atoms (default = allow)");
    }

    @Test
    void noCustomRoleReliedOnInstanceAdminImplyingWorkspaceAdmin() throws SQLException {
        // D51-30 zero-gap check: A9 no longer treats instance:admin as workspace administration.
        // Report-only: the migration must never rewrite custom roles, so this asserts the current
        // data is unaffected (XH not released => expected 0 on a fresh database).
        assertEquals(0, scalar("SELECT count(*) FROM grant_preset_bindings b "
                        + "JOIN grant_presets r ON r.id = b.role_id AND r.is_system = FALSE "
                        + "WHERE EXISTS (SELECT 1 FROM grant_preset_atoms rp "
                        + "              WHERE rp.role_id = r.id AND rp.action_class = 'cap:instance:admin') "
                        + "  AND NOT EXISTS (SELECT 1 FROM grant_preset_atoms rp2 "
                        + "                  WHERE rp2.role_id = r.id "
                        + "                    AND rp2.action_class = 'cap:workspace:admin')"),
                "a custom role carrying instance:admin alone would lose workspace administration "
                        + "after T1.2 — if this ever fires, stop and report the count to the Lead");
        assertEquals(1, scalar("SELECT count(*) FROM grant_preset_atoms WHERE role_id = '"
                        + ADMIN_ID + "'::uuid AND action_class = 'cap:workspace:admin'"),
                "the built-in ADMIN role is unaffected: V111 seeds workspace:admin for it");
    }

    @Test
    void bothAtomsAreForbiddenToAgentPrincipals() {
        var forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        // task-835: the forbidden set is canonical (action:…); compare canonical, not the bare
        // tool-face constant — otherwise this gate silently asserts nothing.
        assertTrue(forbidden.contains(canonicalAtom(ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS)));
        assertTrue(forbidden.contains(canonicalAtom(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS)));
        assertFalse(PermissionAtomCatalog.canBindToAgentPrincipal(
                java.util.List.of(canonicalAtom(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS))));
    }

    @Test
    void atomCountsStayConsistentWithTheCatalog() {
        // V129/V130 added MEMORY_WRITE_SELF (27 → 28); PLAN-0691 T1.3 added the four plugin atoms
        // (29 → 33); BL-312 (2026-11-09) removed the former D8 CREATE_OWN_AGENT atom (33 → 32);
        // PLAN-0750 M1 (G1, 2026-11-10) restored it with user-level semantics (32 → 33).
        // PLAN-0766 (task-158 / V153, 2026-11-11) added MANAGE_WORKSPACE_DEFAULT_CONFIG (33 → 34).
        // V156 (task-221, D-1019, 2026-11-12) added MANAGE_PERSONAL_SKILLS (34 → 35).
        // task-229 / PLAN-0773 (V157, 2026-11-12) added WRITE_WORKSPACE_CONTENT and
        // MANAGE_WORKSPACE_MCP (35 → 37) — the two workspace write faces that used to answer to
        // isAuthenticated() alone.
        // PLAN-0773 M2-2 (task-158 / V162, 2026-11-13) added the three org-unit governance atoms
        // (37 → 40); they are the whitelist OrgUnitGovernancePolicy judges a role against.
        // Update together with SkillReadFaceTest.BUILTIN_ACTION_CLASS_COUNT.
        // The arithmetic chain ends at 40 through V162; V172 (task-188 MVP⑤) added TEAM_TASK_MANAGE
        // (40 -> 41). The number is a tripwire for "someone added an atom without updating the
        // chain", so the chain documents the new step too. V178 (task-108 / D-1908 rev3) added
        // SESSION_PERMISSION_CONFIGURE (41 -> 42), the widening-only session tier atom.
        // task-835 (V183) added ACTION_APPROVE (42 -> 43), the approval-gate atom.
        // task-935 (V187) added ACTION_CLONE (43 -> 44), the agent self-derivation atom.
        // task-1695 added the five collaboration faces (44 -> 50): ANNOUNCEMENT_PUBLISH,
        // DECISION_PROPOSE, DECISION_EFFECTIVE, WORKSPACE_TASK_MANAGE and CALENDAR_WRITE.
        // task-1708 (V227) added AUTOMATION_SELF_MANAGE and AUTOMATION_MANAGE (50 -> 52).
        // task-1783 (V237) added SCRATCHPAD_SELF_MANAGE and SCRATCHPAD_ADMIN_READ (52 -> 54).
        // D-2002 added the eight Agent Owner atoms (54 -> 62).
        // task-1840 (V285) added HARNESS_HISTORY_SEARCH and HARNESS_HISTORY_READ (62 -> 64).
        assertEquals(64, PermissionAtomCatalog.actionAtoms().size(),
                "17 original + N1/N10 (M1) + N2-N9 (M2 T2.1) + GRANT_ANY_ATOM (PLAN-0673 M2, D-166)"
                        + " = 29, plus the four PLAN-0691 plugin atoms (V137) = 33, minus the BL-312"
                        + " removal = 32, plus the PLAN-0750 M1 restore = 33, plus PLAN-0766"
                        + " MANAGE_WORKSPACE_DEFAULT_CONFIG = 34, plus V156 MANAGE_PERSONAL_SKILLS = 35,"
                        + " plus V157 WRITE_WORKSPACE_CONTENT + MANAGE_WORKSPACE_MCP = 37, plus V162"
                        + " MANAGE_ORG_UNITS + MANAGE_ORG_UNIT_MEMBERS + READ_ORG_UNIT_MEMBERS = 40;"
                        + " plus V172 TEAM_TASK_MANAGE = 41; plus V178"
                        + " SESSION_PERMISSION_CONFIGURE = 42; plus V183 ACTION_APPROVE = 43;"
                        + " plus V187 ACTION_CLONE = 44; plus task-1695 collaboration faces = 50;"
                        + " plus task-1708 automation and task-1783 Scratchpad faces = 54;"
                        + " plus D-2002 Agent Owner atoms = 62;"
                        + " plus task-1840 harness-history search/read = 64;"
                        + " the same arithmetic is frozen in"
                        + " SkillReadFaceTest.BUILTIN_ACTION_CLASS_COUNT");
        assertEquals(3, PermissionAtomCatalog.capabilityAtoms().size());
        assertEquals(PermissionAtomCatalog.actionAtoms().size(),
                ToolFaceRegistry.builtinActionClasses().size(),
                "the catalog and the built-in action vocabulary must agree (MemoryWriteAtomTest)");
        assertTrue(ToolFaceRegistry.builtinActionClasses()
                        .containsAll(java.util.List.of(ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS)),
                "the new atoms are part of the action vocabulary");
    }

    @Test
    void automationAtomsFollowTheV227RulingAndBackfillLegacyBindings() throws SQLException {
        String self = ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE;
        String manage = ToolFaceRegistry.ACTION_AUTOMATION_MANAGE;

        assertEquals(1, atomCount(SUPER_ADMIN_ID, self));
        assertEquals(1, atomCount(SUPER_ADMIN_ID, manage));
        assertEquals(1, atomCount(ADMIN_ID, self));
        assertEquals(1, atomCount(ADMIN_ID, manage));
        assertEquals(1, atomCount(USER_ROLE_ID, self));
        assertEquals(0, atomCount(USER_ROLE_ID, manage));
        assertEquals(1, atomCount(WS_OWNER_ID, self));
        assertEquals(1, atomCount(WS_OWNER_ID, manage));
        assertEquals(1, atomCount(AGENT_USER_ID, self));
        assertEquals(0, atomCount(AGENT_USER_ID, manage));

        assertEquals(1, grantCount("AUTOMATION_SELF_MANAGE"),
                "the legacy USER+ADMIN subject receives exactly one SELF row");
        assertEquals(1, grantCount("AUTOMATION_MANAGE"),
                "the legacy subject receives MANAGE from the ADMIN binding");

        var forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        assertTrue(forbidden.contains(canonicalAtom(manage)),
                "an agent principal must never hold AUTOMATION_MANAGE");
        assertFalse(forbidden.contains(canonicalAtom(self)),
                "AUTOMATION_SELF_MANAGE is intentionally bindable to an agent principal");
    }

    @Test
    void harnessHistoryAtomsFollowTheV285RulingAndBackfillLegacyBindings() throws SQLException {
        String search = ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH;
        String read = ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ;

        for (UUID role : java.util.List.of(
                SUPER_ADMIN_ID, ADMIN_ID, USER_ROLE_ID, AGENT_USER_ID)) {
            assertEquals(1, atomCount(role, search), "role " + role + " must hold search");
            assertEquals(1, atomCount(role, read), "role " + role + " must hold read");
        }
        assertEquals(0, atomCount(WS_OWNER_ID, search),
                "V285 leaves workspace roles alone; the USER grant already reaches the workspace");
        assertEquals(0, atomCount(WS_OWNER_ID, read),
                "V285 leaves workspace roles alone; the USER grant already reaches the workspace");

        assertEquals(1, grantCount(search),
                "the legacy USER+ADMIN subject receives exactly one search row");
        assertEquals(1, grantCount(read),
                "the legacy USER+ADMIN subject receives exactly one read row");
        assertEquals(1, scalar("SELECT count(*) FROM flyway_schema_history"
                        + " WHERE version = '285' AND success"),
                "V285 must be applied exactly once");

        assertTrue(ToolFaceRegistry.builtinActionClasses().containsAll(
                        java.util.List.of(search, read)),
                "both new atoms must be in the evaluator vocabulary");
        assertFalse(PermissionAtomCatalog.agentPrincipalForbiddenAtoms().contains(
                        canonicalAtom(search)),
                "the default agent must be allowed to search imported history");
        assertFalse(PermissionAtomCatalog.agentPrincipalForbiddenAtoms().contains(
                        canonicalAtom(read)),
                "the default agent must be allowed to read imported history explicitly");
    }

    private static int atomCount(UUID roleId, String actionClass) throws SQLException {
        return scalar("SELECT count(*) FROM grant_preset_atoms WHERE role_id = '" + roleId
                + "'::uuid AND action_class = '" + canonicalAtom(actionClass) + "'");
    }

    private static int grantCount(String actionClass) throws SQLException {
        return scalar("SELECT count(*) FROM grants WHERE subject_type = 'user' AND subject_id = '"
                // task-967: V186 converts materialized rows to source='assigned' (R39/D-1936).
                + LEGACY_USER_ID + "'::uuid AND source = 'assigned' AND scope_type = 'instance'"
                + " AND permissions->0->>'actionClass' = '" + canonicalAtom(actionClass) + "'");
    }

    /**
     * task-835: the reviewed atoms are written with the face/catalog body here; the persisted row
     * carries the canonical {@code action:} / {@code cap:} spelling. Resolving through the catalog
     * keeps one truth on both sides instead of a second hand-written prefix list.
     */
    private static String canonicalAtom(String atom) {
        return com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog.atom(atom).name();
    }

    private static int scalar(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
