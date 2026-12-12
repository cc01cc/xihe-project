package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.support.TestContainerLabels;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@Testcontainers
class V156PersonalSkillScopeTest {
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("xihe_cp_v156")
            .withUsername("test")
            .withPassword("test")
            .withLabels(TestContainerLabels.runId());
    private static final UUID USER_A = UUID.randomUUID();
    private static final UUID USER_B = UUID.randomUUID();
    private static final UUID WORKSPACE_1 = UUID.randomUUID();
    private static final UUID WORKSPACE_2 = UUID.randomUUID();
    private static final String HASH = "d".repeat(64);
    private static Connection connection;
    @BeforeAll
    static void migrateAndSeedFixtures() throws SQLException {
        String url = postgres.getJdbcUrl();
        Flyway.configure().dataSource(url, postgres.getUsername(), postgres.getPassword()).load().migrate();
        connection = DriverManager.getConnection(url, postgres.getUsername(), postgres.getPassword());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + USER_A
                + "', 'v156-a@test.local', 'x', 'v156a')");
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + USER_B
                + "', 'v156-b@test.local', 'x', 'v156b')");
        execute("INSERT INTO workspaces (id, name) VALUES ('" + WORKSPACE_1 + "', 'v156-ws1')");
        execute("INSERT INTO workspaces (id, name) VALUES ('" + WORKSPACE_2 + "', 'v156-ws2')");
    }
    @BeforeEach
    void clearSkills() throws SQLException {
        execute("DELETE FROM skill_bindings");
        execute("DELETE FROM skills");
    }
    @Test
    void twoUsersMayHoldTheSameName() throws SQLException {
        insertPersonal(USER_A, "writing");
        insertPersonal(USER_B, "writing");
        assertEquals(2, count("SELECT count(*) FROM skills WHERE name = 'writing'"),
                "two owners' same-named personal definitions must coexist");
    }
    @Test
    void oneUserMayNotHoldTheSameNameTwice() throws SQLException {
        insertPersonal(USER_A, "writing");
        SQLException duplicate = assertSqlState("23505", () -> insertPersonal(USER_A, "writing"));
        assertTrue(duplicate.getMessage().contains("uq_skills_qualified_name"),
                "the duplicate must be refused by the qualified-name key: " + duplicate.getMessage());
    }
    @Test
    void instanceWorkspaceAndPersonalRowsCoexist() throws SQLException {
        insertInstance("writing");
        insertWorkspace(WORKSPACE_1, "writing");
        insertPersonal(USER_A, "writing");
        assertEquals(3, count("SELECT count(*) FROM skills WHERE name = 'writing'"),
                "instance + workspace + personal must be three distinct qualified rows");
    }
    @Test
    void twoWorkspacesStillCollideOnlyInsideTheirOwnWorkspace() throws SQLException {
        insertWorkspace(WORKSPACE_1, "daily");
        insertWorkspace(WORKSPACE_2, "daily");
        assertEquals(2, count("SELECT count(*) FROM skills WHERE name = 'daily'"));
    }
    @Test
    void personalRowMustNotCarryAWorkspaceId() throws SQLException {
        assertSqlState("23514", () -> insert("user", WORKSPACE_1.toString(), USER_A.toString()));
    }
    @Test
    void personalRowMustCarryAnOwner() throws SQLException {
        assertSqlState("23514", () -> insert("user", null, null));
    }
    @Test
    void workspaceRowMustNotCarryAnOwner() throws SQLException {
        assertSqlState("23514", () -> insert("workspace", WORKSPACE_1.toString(), USER_A.toString()));
    }
    @Test
    void instanceRowMustNotCarryAnOwner() throws SQLException {
        assertSqlState("23514", () -> insert("instance", null, USER_A.toString()));
    }
    @Test
    void theWorkspaceForeignKeyIsStillEnforced() throws SQLException {
        SQLException violation = assertSqlState("23503",
                () -> insert("workspace", UUID.randomUUID().toString(), null));
        assertTrue(violation.getMessage().contains("definition_scope_id"),
                "the refusal must come from the definition_scope_id foreign key: " + violation.getMessage());
    }
    @Test
    void exactlyOneForeignKeyPointsAtEachParentTable() throws SQLException {
        assertEquals(1, count("SELECT count(*) FROM pg_constraint "
                + "WHERE conrelid = 'skills'::regclass AND contype = 'f' "
                + "AND confrelid = 'workspaces'::regclass"), "skills → workspaces must stay exactly one");
        assertEquals(2, count("SELECT count(*) FROM pg_constraint "
                + "WHERE conrelid = 'skills'::regclass AND contype = 'f' "
                + "AND confrelid = 'users'::regclass"),
                "skills → users: the V101:58 creator FK plus V156's owner column (and nothing else)");
    }
    @Test
    void thePersonalSkillAtomIsSeededForTheThreeInstanceRoles() throws SQLException {
        assertEquals(3, count("SELECT count(*) FROM grant_preset_atoms "
                + "WHERE action_class = 'action:MANAGE_PERSONAL_SKILLS'"),
                "SUPER_ADMIN + ADMIN + USER must each carry the atom (D-1019)");
        assertEquals(1, count("SELECT count(*) FROM grant_preset_atoms WHERE action_class = "
                + "'action:MANAGE_PERSONAL_SKILLS' AND role_id = '00000000-0000-4000-8000-000000000003'"),
                "the USER role (…0003) is what makes the atom a registration default");
    }
    @Test
    void noWorkspaceRoleCarriesThePersonalSkillAtom() throws SQLException {
        assertEquals(0, count("SELECT count(*) FROM grant_preset_atoms rp JOIN grant_presets r "
                + "ON r.id = rp.role_id WHERE rp.action_class = 'action:MANAGE_PERSONAL_SKILLS' "
                + "AND r.is_system = true AND r.name LIKE 'WS_%'"),
                "the atom is instance-bindable only (decision #27): no workspace role may hold it");
    }
    private static void insertPersonal(UUID owner, String name) throws SQLException {
        insert("user", null, owner.toString(), name);
    }
    private static void insertInstance(String name) throws SQLException {
        insert("instance", null, null, name);
    }
    private static void insertWorkspace(UUID workspaceId, String name) throws SQLException {
        insert("workspace", workspaceId.toString(), null, name);
    }
    private static void insert(String type, String workspaceScopeId, String userScopeId)
            throws SQLException {
        insert(type, workspaceScopeId, userScopeId, "writing");
    }
    private static void insert(String type, String workspaceScopeId, String userScopeId, String name)
            throws SQLException {
        String scopeId = workspaceScopeId == null ? "NULL" : "'" + workspaceScopeId + "'";
        String userId = userScopeId == null ? "NULL" : "'" + userScopeId + "'";
        execute("INSERT INTO skills (id, name, definition_scope_type, definition_scope_id, "
                + "definition_scope_user_id, description, body, body_tokens_est, oversize, attachments, "
                + "trusted, source_path, content_hash, version, created_by_user_id) VALUES ("
                + "'" + UUID.randomUUID() + "', '" + name + "', '" + type + "', " + scopeId + ", "
                + userId + ", 'd', 'b', 1, false, '[]'::jsonb, false, "
                + "'.agents/skills/" + name + "/SKILL.md', '" + HASH + "', 1, '" + USER_A + "')");
    }
    private static SQLException assertSqlState(String expected, ThrowingSql action) {
        try {
            action.run();
        } catch (SQLException failure) {
            assertEquals(expected, failure.getSQLState(),
                    "expected SQLSTATE " + expected + " but got " + failure.getSQLState()
                            + ": " + failure.getMessage());
            return failure;
        }
        return fail("the statement was accepted, expected SQLSTATE " + expected);
    }
    @FunctionalInterface
    private interface ThrowingSql {
        void run() throws SQLException;
    }
    private static int count(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            assertNotNull(result, "count query returned nothing: " + sql);
            assertTrue(result.next(), "count query returned no row: " + sql);
            return result.getInt(1);
        }
    }
    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
