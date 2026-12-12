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

class OrgUnitRootSeedIntegrationTest extends AbstractIntegrationTest {
    private static final String ROOT_NAME = "默认组织";
    private static final String ORG_UNITS = "/api/v1/org-units";
    private static final String ROOT_PATH = "000000000000400080000000000000e1";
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
    @Test
    void aLocaleTranslatesTheSeededNamesWithoutTouchingTheStoredOnes() {
        ResponseEntity<Map> en = restClient.exchange(
                url(ORG_UNITS + "?parentId=" + DataSeeder.ROOT_ORG_UNIT_ID + "&locale=en-US"),
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, en.getStatusCode());
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) en.getBody().get("nodes");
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
            jdbc.update("DELETE FROM org_units WHERE id = ?", userUnitId);
        }
    }
    @Test
    void aCallerWithoutTheReadAtomNeverSeesTheSameTree() {
        ResponseEntity<Map> list = restClient.exchange(
                url(ORG_UNITS), HttpMethod.GET, new HttpEntity<>(nonMemberHeaders()), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, list.getStatusCode());
        assertEquals("FORBIDDEN", list.getBody().get("code"));
    }
    @Test
    void runningTheSeederAgainMovesNoRow() {
        User admin = users.findByEmail("admin@xihe.local").orElseThrow();
        int unitsBefore = count("SELECT count(*) FROM org_units");
        int membersBefore = count("SELECT count(*) FROM org_unit_members");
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
