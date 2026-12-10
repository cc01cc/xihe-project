package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * task-2001: notebook owner reads use the same persisted resource fact and four-tier decision as
 * memory/calendar. The existing self-read endpoints stay untouched and never select another user.
 */
class ScratchpadOwnerReadGateHttpTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentUserDataConsentService consentService;
    @Autowired private JdbcTemplate jdbc;

    private UUID ownerId;
    private UUID targetA;
    private UUID targetB;
    private UUID agentId;
    private UUID workspaceId;
    private String ownerToken;

    @BeforeEach
    void fixture() {
        ownerId = insertUser("notebook-read-owner");
        targetA = insertUser("notebook-read-a");
        targetB = insertUser("notebook-read-b");
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "notebook-read-workspace", ownerId.toString());
        workspaceId = workspace.getId();

        AgentPrincipal agent = TestAgentPrincipals.newUserAgentPrincipal(ownerId);
        agent.setName("notebook-read-agent-" + UUID.randomUUID().toString().substring(0, 8));
        agent.setCreatedByUserId(ownerId.toString());
        agent.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        agent.setContentVisibilityPolicy(
                AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        agentId = principals.saveAndFlush(agent).getId();
        ownerToken = TestDataFactory.createWorkspaceToken(ownerId.toString(),
                "notebook-read@test.local", "USER", workspaceId.toString(), 0);
    }

    @AfterEach
    void clean() {
        if (agentId != null) {
            jdbc.update("DELETE FROM human_notifications WHERE agent_principal_id = CAST(? AS UUID)",
                    agentId.toString());
            jdbc.update("DELETE FROM agent_user_data_consents WHERE agent_principal_id = CAST(? AS UUID)",
                    agentId.toString());
        }
        if (targetA != null) {
            deleteContainer(targetA);
        }
        if (targetB != null) {
            deleteContainer(targetB);
        }
        jdbc.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", ownerId.toString());
        if (agentId != null) {
            principals.deleteById(agentId);
        }
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbc, workspaceId);
        }
        if (targetA != null) {
            users.deleteById(targetA);
        }
        if (targetB != null) {
            users.deleteById(targetB);
        }
        users.deleteById(ownerId);
    }

    @Test
    void consentedNotebookReturnsBodyOnceWithAuditAndNotice() {
        UUID notebookId = notebook(targetA, "A notebook private body");
        consent(targetA, notebookId);

        ResponseEntity<Map> response = get(notebookId);

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("A notebook private body", response.getBody().get("bodyMarkdown"));
        assertEquals(false, response.getBody().get("masked"));
        assertEquals(1, ownerReadAudits());
        assertEquals(1, ownerNotices(targetA, notebookId));
    }

    @Test
    void missingConsentReturnsMaskedMetadataAndNoBodyOrEvidence() {
        UUID notebookId = notebook(targetA, "must not leave the server");

        ResponseEntity<Map> response = get(notebookId);

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("", response.getBody().get("bodyMarkdown"));
        assertEquals(true, response.getBody().get("masked"));
        assertEquals("owner_content_with_consent", response.getBody().get("maskedReason"));
        Map<String, Object> zeroStats = Map.of("lines", 0, "nonEmptyLines", 0, "paragraphs", 0,
                "codePoints", 0, "utf8Bytes", 0);
        assertEquals(zeroStats, response.getBody().get("stats"));
        assertEquals(zeroStats, response.getBody().get("status"));
        assertFalse(response.getBody().toString().contains("must not leave the server"));
        assertEquals(0, ownerReadAudits());
        assertEquals(0, ownerNotices(targetA, notebookId));
    }

    @Test
    void consentForANotebookCannotReadAnotherUsersNotebook() {
        UUID aOne = notebook(targetA, "A one body");
        UUID bOne = notebook(targetB, "B secret body");
        consent(targetA, aOne);

        ResponseEntity<Map> allowed = get(aOne);
        assertEquals(HttpStatus.OK, allowed.getStatusCode());
        assertEquals("A one body", allowed.getBody().get("bodyMarkdown"));

        ResponseEntity<Map> otherUser = get(bOne);
        assertEquals(HttpStatus.OK, otherUser.getStatusCode());
        assertEquals(true, otherUser.getBody().get("masked"));
        assertFalse(otherUser.getBody().toString().contains("B secret body"));
        assertEquals(1, ownerReadAudits());
        assertEquals(1, ownerNotices(targetA, aOne));
        assertEquals(0, ownerNotices(targetB, bOne));
    }

    private UUID insertUser(String label) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(label + "-" + unique + "@test.local",
                "hash", label)).getId();
    }

    private UUID notebook(UUID owner, String body) {
        UUID containerId = container(owner);
        UUID notebookId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO scratchpad_notebooks (
                    id, container_id, title, body_markdown, revision,
                    ttl_days, expires_at
                ) VALUES (?, ?, 'owner read', ?, 0, 7, now() + interval '7 days')
                """, notebookId, containerId, body);
        return notebookId;
    }

    private UUID container(UUID owner) {
        List<UUID> existing = jdbc.query("""
                SELECT id FROM scratchpad_containers
                WHERE owner_principal_type = 'user'
                  AND owner_principal_id = CAST(? AS UUID)
                """, (rs, rowNum) -> rs.getObject("id", UUID.class), owner);
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        UUID containerId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO scratchpad_containers (
                    id, owner_principal_type, owner_principal_id, home_scope
                ) VALUES (?, 'user', ?, 'instance')
                """, containerId, owner);
        return containerId;
    }

    private void deleteContainer(UUID owner) {
        jdbc.update("""
                DELETE FROM scratchpad_notebooks
                WHERE container_id IN (
                    SELECT id FROM scratchpad_containers
                    WHERE owner_principal_type = 'user'
                      AND owner_principal_id = CAST(? AS UUID)
                )
                """, owner);
        jdbc.update("""
                DELETE FROM scratchpad_containers
                WHERE owner_principal_type = 'user'
                  AND owner_principal_id = CAST(? AS UUID)
                """, owner);
    }

    private void consent(UUID target, UUID notebookId) {
        consentService.grant(target, agentId, new AgentUserDataConsentService.ConsentRequest(
                "scratchpad_notebook", notebookId.toString(), Instant.now().plusSeconds(3600)));
    }

    private ResponseEntity<Map> get(UUID notebookId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url("/api/v1/scratchpad/notebooks/"
                        + notebookId + "/read?agentPrincipalId=" + agentId),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private int ownerReadAudits() {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE user_id = CAST(? AS UUID) AND action = 'agent_owner_data_access'
                """, Integer.class, ownerId);
        return count == null ? 0 : count;
    }

    private int ownerNotices(UUID recipient, UUID notebookId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM human_notifications
                WHERE recipient_user_id = CAST(? AS UUID)
                  AND security_resource_type = 'scratchpad_notebook'
                  AND security_resource_id = ?
                """, Integer.class, recipient, notebookId.toString());
        return count == null ? 0 : count;
    }
}
