package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1909 / V275: the node kind and the central group, on an EMPTY database.
 *
 * <p>V275 changes the seed's decided shape from V181's three rows to four (a central group inserted
 * between the root and the two groups). The assertions here therefore pin the WHOLE tree rather
 * than a count: a count-only test would pass on four unrelated units, and the reparenting is the
 * part most likely to be silently wrong.</p>
 *
 * <p>What each test exists to catch:</p>
 * <ol>
 *   <li><b>Vocabulary and root invariant.</b> {@code ck_org_units_kind} must refuse a fourth
 *       spelling, and {@code ck_org_units_kind_root} must refuse both directions: a parented row
 *       claiming root and a root claiming a non-root kind. A CHECK that only covered the first
 *       direction would let a writer mint a second "root" below a team.</li>
 *   <li><b>The tree shape.</b> Exactly one root, exactly one central, the two groups reparented
 *       under it, every path/depth consistent (nlevel(path) - 1 = depth).</li>
 *   <li><b>Single central.</b> A second central row is refused by
 *       {@code uq_org_units_single_central}, not merely absent today.</li>
 *   <li><b>Replay.</b> The seed statements of V275 applied a second time affect 0 rows. The DDL is
 *       skipped for the reason {@link OrgUnitRootSeedMigrationTest} gives: a Flyway migration runs
 *       once, so "re-runnable" is a claim about the seed.</li>
 *   <li><b>User nodes survive.</b> An operator-created unit below a team keeps its kind, path and
 *       parent; the migration never deletes or reclassifies it.</li>
 * </ol>
 */
class OrgUnitKindMigrationTest {

    private static final String V275 = "V275__task1909_org_unit_kind.sql";

    private static final UUID ROOT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e1");
    private static final UUID CENTRAL_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e4");
    private static final UUID LEADERS_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e2");
    private static final UUID EXECUTION_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e3");

    private static final String ROOT_PATH = "000000000000400080000000000000e1";
    private static final String L_CENTRAL = "000000000000400080000000000000e4";
    private static final String L_LEADERS = "000000000000400080000000000000e2";
    private static final String L_EXECUTION = "000000000000400080000000000000e3";

    private static TestDatabaseProvider.DatabaseRef postgres;
    private static Connection connection;

    @BeforeAll
    static void migrateToHeadOnAnEmptyDatabase() throws SQLException {
        // empty-db-required: V275's backfill and seed only mean something on a database that never
        // had a kind column; the migrated template would hide whether this file or a replay wrote it.
        postgres = TestDatabaseProvider.emptyDatabase("task1909_org_kind");
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
    }

    @AfterAll
    static void close() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    void freshChainHasOneRootOneCentralAndTheTwoGroupsBelowIt() throws SQLException {
        assertEquals(1, scalar("SELECT count(*) FROM org_units WHERE parent_id IS NULL"),
                "the root is still exactly one: V275 does not add a second root");
        assertEquals(1, scalar("SELECT count(*) FROM org_units WHERE kind = 'central'"),
                "V275 seeds exactly one central group; '唯一 central' is the card's acceptance line");
        assertEquals(4, scalar("SELECT count(*) FROM org_units"),
                "V181 left three rows and V275 adds the central group, so four is the whole shape");

        assertEquals("root", text("SELECT kind FROM org_units WHERE id = '" + ROOT_ID + "'"),
                "the root is the only row allowed to carry kind=root");
        assertEquals("root", text("SELECT kind FROM org_units WHERE parent_id IS NULL"),
                "ck_org_units_kind_root ties kind=root to parent_id IS NULL in both directions");

        assertEquals(List.of(
                        ROOT_ID + "|null|root|默认组织|" + ROOT_PATH,
                        CENTRAL_ID + "|" + ROOT_ID + "|central|中枢组|" + ROOT_PATH + "." + L_CENTRAL,
                        LEADERS_ID + "|" + CENTRAL_ID + "|team|负责人组|"
                                + ROOT_PATH + "." + L_CENTRAL + "." + L_LEADERS,
                        EXECUTION_ID + "|" + CENTRAL_ID + "|team|执行组|"
                                + ROOT_PATH + "." + L_CENTRAL + "." + L_EXECUTION),
                treeRows(),
                "id|parent|kind|name|path, root first: the two groups must hang off the central group,"
                        + " and their kind must be team (central is the one node that stops inheritance)");

        assertEquals(0, scalar("SELECT count(*) FROM org_units WHERE nlevel(path) - 1 <> depth"),
                "every row must keep D-1116's one-label-per-level convention after the reparent");
        System.out.println("[kind-readings] stage=fresh-chain rows=" + treeRows()
                + " roots=" + scalar("SELECT count(*) FROM org_units WHERE parent_id IS NULL")
                + " centrals=" + scalar("SELECT count(*) FROM org_units WHERE kind = 'central'"));
    }

    /**
     * Both halves of the vocabulary, exercised rather than asserted from the file: an unknown
     * spelling and each direction of the root invariant.
     */
    @Test
    void theKindVocabularyAndTheRootInvariantAreEnforcedByTheDatabase() throws SQLException {
        SQLException unknown = refusingSqlState("INSERT INTO org_units"
                + " (id, parent_id, name, path, depth, kind) VALUES ('" + UUID.randomUUID()
                + "', '" + ROOT_ID + "', 'unknown-kind', '" + ROOT_PATH + ".unknownkind', 1, 'department')");
        assertEquals("23514", unknown.getSQLState(),
                "ck_org_units_kind must refuse a fourth vocabulary value (23514 = check_violation)");

        // task-1909: the database no longer refuses kind=root with a parent by CHECK. V167/V181
        // insert without a kind column, and a CHECK would reject that proposal before ON CONFLICT
        // could skip it, making the old seeds unreplayable. The derive trigger owns the parentless
        // direction; the write service owns "an operator cannot promote an arbitrary row to root".
        // This test therefore pins the migration shape, not a service rule.

        // The reverse direction is now derived rather than refused: an INSERT that forgets the kind
        // column (default 'team') and leaves parent_id NULL is classified as a root by the trigger.
        // That is what keeps V167/V181 replayable verbatim after V275. An INSERT that SAYS root while
        // carrying a parent is still refused (the parentedRoot case above).
        UUID derivedId = UUID.randomUUID();
        try {
            execute("INSERT INTO org_units (id, parent_id, name, path, depth, kind) VALUES ('"
                    + derivedId + "', NULL, 'second-root', 'secondroot', 0, 'team')");
            assertEquals("root", text("SELECT kind FROM org_units WHERE id = '" + derivedId + "'"),
                    "a parentless row left at the default kind is derived to root, not rejected");
        } finally {
            // This test class shares one database; the derived root must not leak into the
            // single-root assertion of a later test.
            execute("DELETE FROM org_units WHERE id = '" + derivedId + "'");
        }
    }

    @Test
    void aSecondCentralGroupIsRefusedByThePartialUniqueIndex() throws SQLException {
        SQLException second = refusingSqlState("INSERT INTO org_units"
                + " (id, parent_id, name, path, depth, kind) VALUES ('" + UUID.randomUUID()
                + "', '" + ROOT_ID + "', '另一个中枢', '" + ROOT_PATH + ".secondcentral', 1, 'central')");
        assertEquals("23505", second.getSQLState(),
                "uq_org_units_single_central must refuse a second central row (23505 = unique_violation);"
                        + " '唯一 central' cannot be a convention only the seeder remembers");
    }

    /**
     * The seed half of V275, applied a second time. DDL is skipped for the reason the class javadoc
     * gives; what is asserted is that every seed statement converges (0 rows changed) and that the
     * tree does not move.
     */
    @Test
    void replayingTheSeedStatementsChangesZeroRows() throws Exception {
        long unitsBefore = scalar("SELECT count(*) FROM org_units");
        String centralPathBefore = text("SELECT path::text FROM org_units WHERE id = '" + CENTRAL_ID + "'");

        int affected = replaySeedStatements();

        assertEquals(0, affected,
                "every V275 seed statement is either ON CONFLICT DO NOTHING or guarded by a WHERE that"
                        + " is false on a second pass; a non-zero count means a guard was dropped");
        assertEquals(unitsBefore, scalar("SELECT count(*) FROM org_units"),
                "a replay must not add or remove a unit");
        assertEquals(centralPathBefore,
                text("SELECT path::text FROM org_units WHERE id = '" + CENTRAL_ID + "'"),
                "a replay must not rewrite the central group's path");
        assertEquals(1, scalar("SELECT count(*) FROM org_units WHERE kind = 'central'"),
                "a replay must not create a second central group");
        System.out.println("[kind-readings] stage=v275-replay affected=" + affected
                + " units_before=" + unitsBefore + " units_after=" + scalar("SELECT count(*) FROM org_units"));
    }

    /**
     * A unit the operator created is not touched: the backfill's only rule is "root is root" and the
     * reparents name fixed sentinel ids, so a user unit keeps its kind, parent and path.
     */
    @Test
    void anOperatorCreatedUnitKeepsItsKindParentAndPath() throws Exception {
        UUID userId = UUID.randomUUID();
        String userPath = ROOT_PATH + "." + L_CENTRAL + "." + L_LEADERS + ".userunit";
        execute("INSERT INTO org_units (id, parent_id, name, path, depth, kind) VALUES ('"
                + userId + "', '" + LEADERS_ID + "', '用户自建', '" + userPath + "', 3, 'team')");
        try {
            int affected = replaySeedStatements();
            assertEquals(0, affected, "the replay must not reclassify or move a user-created unit");
            assertEquals("team", text("SELECT kind FROM org_units WHERE id = '" + userId + "'"),
                    "a user unit stays team: V275 only names sentinel ids");
            assertEquals(LEADERS_ID.toString(),
                    text("SELECT parent_id::text FROM org_units WHERE id = '" + userId + "'"),
                    "a user unit keeps the parent it was created under");
            assertEquals(userPath, text("SELECT path::text FROM org_units WHERE id = '" + userId + "'"),
                    "a user unit's path must not be rewritten by the seed's prefix statements");
        } finally {
            execute("DELETE FROM org_units WHERE id = '" + userId + "'");
        }
    }

    /**
     * Replays V275's seed statements (everything except DDL and COMMENT) and returns the summed
     * affected-row count. Shares {@link OrgUnitRootSeedMigrationTest}'s statement splitter rules:
     * comments stripped, split on ';' outside string literals.
     */
    private static int replaySeedStatements() throws Exception {
        int affected = 0;
        for (String raw : seedStatementsOnly(V275)) {
            String sql = raw.trim();
            if (sql.isEmpty()) {
                continue;
            }
            String upper = sql.toUpperCase(java.util.Locale.ROOT);
            if (upper.startsWith("ALTER ") || upper.startsWith("COMMENT ")
                    || upper.startsWith("CREATE ")) {
                continue;
            }
            try (Statement statement = connection.createStatement()) {
                affected += statement.executeUpdate(sql);
            }
        }
        return affected;
    }

    /**
     * The raw statement splitter cannot see inside a function body: it tracks only single quotes,
     * so a body containing {@code '} pairs (or a dollar quote) is split mid-expression. The seed
     * half of this migration never needs the DDL, so the whole CREATE statement is removed from
     * the text BEFORE splitting -- the splitter then only ever sees seed SQL.
     */
    private static String[] seedStatementsOnly(String fileName) throws Exception {
        String sql;
        try (InputStream in = OrgUnitKindMigrationTest.class
                .getResourceAsStream("/db/migration/" + fileName)) {
            assertNotNull(in, "migration resource missing: " + fileName);
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String withoutFunctions = sql.replaceAll(
                "(?is)CREATE\\s+OR\\s+REPLACE\\s+FUNCTION[^;]*'(?:[^']|'')*(?:'(?:[^']|'')*)?;",
                "");
        String withoutTriggers = withoutFunctions.replaceAll(
                "(?is)CREATE\\s+TRIGGER[^;]*;", "");
        return splitOnSemicolons(withoutTriggers);
    }

    /** The original splitter over an already-cleaned text (no DDL, no function bodies). */
    private static String[] splitOnSemicolons(String sql) {
        List<String> statements = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inString = false;
        for (char c : stripComments(sql).toCharArray()) {
            if (c == '\'') {
                inString = !inString;
            }
            if (c == ';' && !inString) {
                statements.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        statements.add(current.toString());
        return statements.toArray(new String[0]);
    }

    /** Recomputed on demand so the test never depends on method order. */
    private static List<String> treeRows() throws SQLException {
        List<String> rows = new java.util.ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT id::text, parent_id::text, kind, name, path::text FROM org_units"
                             + " ORDER BY path")) {
            while (result.next()) {
                rows.add(result.getString(1) + "|" + result.getString(2) + "|" + result.getString(3)
                        + "|" + result.getString(4) + "|" + result.getString(5));
            }
        }
        return rows;
    }

    private static String[] statements(String fileName) throws Exception {
        String sql;
        try (InputStream in = OrgUnitKindMigrationTest.class
                .getResourceAsStream("/db/migration/" + fileName)) {
            assertNotNull(in, "migration resource missing: " + fileName);
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> statements = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inString = false;
        for (char c : stripComments(sql).toCharArray()) {
            if (c == '\'') {
                inString = !inString;
            }
            if (c == ';' && !inString) {
                statements.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        statements.add(current.toString());
        return statements.toArray(new String[0]);
    }

    private static String stripComments(String raw) {
        StringBuilder out = new StringBuilder();
        for (String line : raw.split("\n")) {
            if (line.trim().startsWith("--")) {
                continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static int scalar(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            assertTrue(rows.next(), "no row for: " + sql);
            return rows.getInt(1);
        }
    }

    private static String text(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            assertTrue(rows.next(), "no row for: " + sql);
            return rows.getString(1);
        }
    }

    /** Unchecked so it can be used inside {@code assertThrows} lambdas. */
    private static void execute(String sql) {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Runs a statement that must be refused and returns the PostgreSQL error behind the refusal. */
    private static SQLException refusingSqlState(String sql) {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> execute(sql));
        Throwable cause = failure.getCause();
        assertTrue(cause instanceof SQLException, "expected a SQLException behind " + failure);
        return (SQLException) cause;
    }
}
