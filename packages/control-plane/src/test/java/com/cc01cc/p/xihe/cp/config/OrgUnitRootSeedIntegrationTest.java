package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0773 M1-6 (task-260): both halves of the org-unit seed, on a real PostgreSQL database.
 *
 * <p>The card was opened because the real {@code /members} page said 「无法查看组织单元」. The root
 * cause was two missing rows, and each is asserted separately here because fixing either one alone
 * leaves the page empty:</p>
 *
 * <ol>
 *   <li><b>V167's root unit</b> — asserted through startup, not through Flyway: this class extends
 *       {@link AbstractIntegrationTest}, whose database is a clone of the migrated template, so
 *       "the migration ran" is not what is being claimed. What is claimed is that a database
 *       that went through the whole chain <i>and then booted the application</i> has a root.</li>
 *   <li><b>DataSeeder's membership row</b> — the migration cannot write it (no {@code users} row
 *       exists at migration time) and the page needs it, so "the admin sits in the root" is a
 *       separate fact with a separate failure mode.</li>
 * </ol>
 *
 * <p>The two halves are pinned to each other: the unit id asserted here is
 * {@link DataSeeder#ROOT_ORG_UNIT_ID}, the constant the seeder queries by, and the unit it finds
 * must be the one V167 wrote. A test that asserted only "some root exists" would pass while the
 * seeder placed the admin somewhere the migration never created.</p>
 *
 * <p><b>Re-runnability is part of the assertion, not a bonus</b>: {@code run()} is what a restart
 * executes again, so it is called a second time here and the row counts must not move. Without
 * that, a restart would either duplicate the membership or move a subject an operator had moved —
 * and both would be invisible until someone read the table.</p>
 */
class OrgUnitRootSeedIntegrationTest extends AbstractIntegrationTest {

    private static final String ROOT_NAME = "默认组织";
    private static final String ORG_UNITS = "/api/v1/org-units";
    /** V167's ltree path for the root; the user-created unit below hangs off it (D-1116). */
    private static final String ROOT_PATH = "000000000000400080000000000000e1";
    /** task-1909/V275 inserted the central group between the root and the two V181 groups. */
    private static final String CENTRAL_ORG_UNIT_ID = "00000000-0000-4000-8000-0000000000e4";
    private static final String CENTRAL_LABEL = "000000000000400080000000000000e4";

    @Autowired
    private DataSeeder dataSeeder;

    @Autowired
    private UserRepository users;

    @Autowired
    private OrgUnitReadRepository orgUnits;

    @Autowired
    private OrgUnitMemberRepository orgUnitMembers;

    @Autowired
    private JdbcTemplate jdbc;

    private HttpHeaders adminHeaders() {
        ResponseEntity<Map> login = restClient.postForEntity(
                url("/api/v1/auth/login"),
                Map.of("identifier", "admin@xihe.local", "password", DataSeeder.seededAdminPassword()),
                Map.class);
        assertEquals(HttpStatus.OK, login.getStatusCode());
        String token = (String) login.getBody().get("accessToken");
        assertNotNull(token);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    private HttpHeaders nonMemberHeaders() {
        ResponseEntity<Map> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                Map.of("email", "no-unit-" + UUID.randomUUID() + "@test.com",
                        "password", "non-member-password", "name", "Non member"),
                Map.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode());
        String token = (String) registered.getBody().get("accessToken");
        assertNotNull(token);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    @Test
    void aBootedDatabaseHasTheRootUnitAndTheAdminIsPlacedInIt() {
        User admin = users.findByEmail("admin@xihe.local").orElseThrow();

        assertTrue(orgUnits.findUnit(DataSeeder.ROOT_ORG_UNIT_ID).isPresent(),
                "V167 must have created the root unit: without it the seeder cannot place anyone,"
                        + " because it refuses to guess a unit id");
        assertFalse(orgUnits.findUnit(DataSeeder.ROOT_ORG_UNIT_ID).orElseThrow().parentId() != null,
                "the seeded unit must be a root (parent_id NULL), otherwise the tree hangs off"
                        + " nothing and the member-facing list has no entry point");

        assertEquals(java.util.Optional.of(DataSeeder.ROOT_ORG_UNIT_ID),
                orgUnitMembers.findUnitOf("human", admin.getId()),
                "DataSeeder must place admin@xihe.local in the root unit -- this row is exactly"
                        + " what the org members page was missing (task-260)");
    }

    /**
     * DSD-1513 changed this case's answer. The old assertion —「exactly one node, hasChildren=false」—
     * was the correct fact while V167 was the whole org seed; V181 now hangs two groups under the
     * root, so the same request returns the root <em>with</em> children. Keeping the old numbers
     * would have made the tree look unseeded again, which is exactly the bug this class was opened
     * for (task-260), so the assertion moves to the decided shape instead of being deleted.
     */
    @Test
    void theAdminSeesTheRootOverHttpInsteadOfAnEmptyTree() {
        ResponseEntity<Map> list = restClient.exchange(
                url(ORG_UNITS), HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, list.getStatusCode());

        Object rawNodes = list.getBody().get("nodes");
        assertNotNull(rawNodes, "the list response always carries a nodes array, even when empty");
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) rawNodes;
        assertEquals(1, nodes.size(),
                "a root member sees exactly its own unit here: the list is scoped to the member's"
                        + " subtree and parentId=null was not given, so children are one lazy request"
                        + " away rather than inlined");
        assertEquals(DataSeeder.ROOT_ORG_UNIT_ID.toString(), nodes.get(0).get("id"),
                "the one visible node must be the seeded root");
        assertEquals(ROOT_NAME, nodes.get(0).get("name"));
        assertEquals(0, nodes.get(0).get("depth"));
        assertEquals(true, nodes.get(0).get("hasChildren"),
                "V181 adds 负责人组 under the root: hasChildren=true is what lets the UI expand, and"
                        + " false here would mean the two seeded groups are missing");
    }

    /**
     * The lazy second level, i.e. what {@code hasChildren=true} promises. After task-1909/V275 the
     * chain is root -> 中枢组 (depth 1) -> 负责人组 / 执行组 (depth 2, siblings). Each level is asked
     * separately and each answer is asserted by name.
     *
     * <p>Assertions are looked up <b>by name</b>, not by position: {@code findChildren} orders by
     * {@code name, id} under the database collation, and asserting a zh name order would pin a
     * collation-dependent fact that nothing in the product promises.</p>
     */
    @Test
    void theRootHasTheLeadersGroupAndThatGroupHasTheExecutionGroup() {
        ResponseEntity<Map> children = restClient.exchange(
                url(ORG_UNITS + "?parentId=" + DataSeeder.ROOT_ORG_UNIT_ID),
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, children.getStatusCode());
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) children.getBody().get("nodes");

        assertEquals(1, nodes.size(), "V275 hangs exactly the central group under the root: " + nodes);
        Map<String, Object> central = nodes.get(0);
        assertEquals("中枢组", central.get("name"),
                "the seeded name is the STORED zh literal (the i18n key is a separate column,"
                        + " translated only at the read face for a locale that has a label)");
        assertEquals(DataSeeder.ROOT_ORG_UNIT_ID.toString(), central.get("parentId"));
        assertEquals(1, central.get("depth"));
        assertEquals(true, central.get("hasChildren"),
                "the central group owns the two V181 groups, so this node must advertise children");

        ResponseEntity<Map> grandChildren = restClient.exchange(
                url(ORG_UNITS + "?parentId=00000000-0000-4000-8000-0000000000e4"),
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, grandChildren.getStatusCode());
        List<Map<String, Object>> leaves =
                (List<Map<String, Object>>) grandChildren.getBody().get("nodes");
        assertEquals(2, leaves.size(), "负责人组 and 执行组 hang under the central group: " + leaves);
        assertTrue(leaves.stream().anyMatch(n -> "负责人组".equals(n.get("name"))),
                "the leader group survives under the central group: " + leaves);
        assertTrue(leaves.stream().anyMatch(n -> "执行组".equals(n.get("name"))),
                "the execution group survives under the central group: " + leaves);
        for (Map<String, Object> leaf : leaves) {
            assertEquals(2, leaf.get("depth"));
            assertEquals(false, leaf.get("hasChildren"),
                    "V275 seeds nothing below these two groups, so both are leaves");
        }
    }

    /**
     * DSD-1520 D3(c): the seeded names are translatable at the READ FACE, and the wire response stays
     * one string. This is the pg-lane proof that the locale plumbing is actually wired to the org tree
     * rather than merely compiled: the en label comes from {@code config/OrgUnitNameKeys}, the stored
     * zh literal stays untouched in the row, and a user-created unit (no key) is never translated.
     */
    @Test
    void aLocaleTranslatesTheSeededNamesWithoutTouchingTheStoredOnes() {
        ResponseEntity<Map> en = restClient.exchange(
                url(ORG_UNITS + "?parentId=" + DataSeeder.ROOT_ORG_UNIT_ID + "&locale=en-US"),
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, en.getStatusCode());
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) en.getBody().get("nodes");
        // task-1909/V275 inserted 中枢组 between the root and the two V181 groups, so the first
        // child is now the central group, and it is translated by the same name_key mechanism.
        assertEquals(List.of("Central group"), nodes.stream()
                .map(node -> (String) node.get("name")).toList(),
                "en-US must translate the seeded central group through its name_key");

        ResponseEntity<Map> enExecution = restClient.exchange(
                url(ORG_UNITS + "?parentId=00000000-0000-4000-8000-0000000000e4&locale=en-US"),
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, enExecution.getStatusCode());
        List<Map<String, Object>> execution = (List<Map<String, Object>>) enExecution.getBody().get("nodes");
        assertEquals(2, execution.size(), "the central group owns both V181 groups: " + execution);
        assertTrue(execution.stream().anyMatch(node -> "Leads".equals(node.get("name"))),
                "负责人组 is translated at its own level: " + execution);
        assertTrue(execution.stream().anyMatch(node -> "Execution".equals(node.get("name"))),
                "执行组 is translated at its own level: " + execution);

        assertEquals("负责人组", jdbc.queryForObject(
                "SELECT name FROM org_units WHERE id = '00000000-0000-4000-8000-0000000000e2'",
                String.class),
                "translation happens on the way out only: the stored name is still the zh literal");

        // A unit a user created has no row-level key by construction (V181 writes keys only for the
        // three sentinels), so an en-US request must still answer with the stored name. Inserted
        // straight into the table on purpose: the claim is about the READ face's fallback, not about
        // the write face's authorization, and routing through POST would drag MANAGE_ORG_UNITS into
        // an otherwise unrelated assertion.
        UUID userUnitId = UUID.randomUUID();
        String userPath = ROOT_PATH + "." + CENTRAL_LABEL + "."
                + userUnitId.toString().replace("-", "");
        try {
            jdbc.update("INSERT INTO org_units (id, parent_id, name, path, depth, kind)"
                            + " VALUES (?, ?, ?, ?::ltree, 2, 'team')",
                    userUnitId, UUID.fromString(CENTRAL_ORG_UNIT_ID), "用户自建组", userPath);
            ResponseEntity<Map> enAfterInsert = restClient.exchange(
            url(ORG_UNITS + "?parentId=" + CENTRAL_ORG_UNIT_ID + "&locale=en-US"),
                    HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
            List<Map<String, Object>> all =
                    (List<Map<String, Object>>) enAfterInsert.getBody().get("nodes");
            assertTrue(all.stream().anyMatch(node -> "用户自建组".equals(node.get("name"))),
                    "a unit with name_key = NULL must fall back to its stored name even under en-US:"
                            + " translating a name a user typed would be inventing data");
        } finally {
            // The class shares one database across its methods; this row would otherwise turn the
            // "exactly two children" assertion above into an order-dependent one.
            jdbc.update("DELETE FROM org_units WHERE id = ?", userUnitId);
        }
    }

    /**
     * The negative that makes the positive mean something: the same endpoint, the same database,
     * a caller without a membership. If this returned nodes too, the page's emptiness would not
     * have been a seeding problem at all.
     */
    @Test
    void aCallerWithoutTheReadAtomNeverSeesTheSameTree() {
        ResponseEntity<Map> list = restClient.exchange(
                url(ORG_UNITS), HttpMethod.GET, new HttpEntity<>(nonMemberHeaders()), Map.class);
        // V275 auto-places accounts in the default tree, so the caller is a member but does not
        // hold READ_ORG_UNIT_MEMBERS; the negative now closes with 403 instead of "no membership".
        assertEquals(HttpStatus.FORBIDDEN, list.getStatusCode());
        assertEquals("FORBIDDEN", list.getBody().get("code"));
    }

    @Test
    void runningTheSeederAgainMovesNoRow() {
        User admin = users.findByEmail("admin@xihe.local").orElseThrow();
        int unitsBefore = count("SELECT count(*) FROM org_units");
        int membersBefore = count("SELECT count(*) FROM org_unit_members");

        // The seed is @Transactional, so a direct call takes the same path a restart takes.
        dataSeeder.run();

        assertEquals(unitsBefore, count("SELECT count(*) FROM org_units"),
                "a restart must not create a second root or a child: the seed is a seed, not a migration");
        assertEquals(membersBefore, count("SELECT count(*) FROM org_unit_members"),
                "OrgUnitMemberRepository.place is an upsert on (member_kind, member_id) precisely so a"
                        + " restart rewrites the same row instead of inserting a second one");
        assertEquals(java.util.Optional.of(DataSeeder.ROOT_ORG_UNIT_ID),
                orgUnitMembers.findUnitOf("human", admin.getId()),
                "the re-run must leave the subject where it was, not move it again");
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }
}
