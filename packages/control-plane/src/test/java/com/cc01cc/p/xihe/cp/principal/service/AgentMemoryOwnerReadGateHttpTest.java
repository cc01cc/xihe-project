package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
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
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2001: the memory single-resource owner read on a real PostgreSQL/HTTP stack.
 *
 * <p>The only target identity in the request is the persisted memory row. The test proves the
 * four-tier path for allow (consent), metadata-only refusal, and cross-user isolation, and reads
 * the one audit + one notice back from SQL.</p>
 */
class AgentMemoryOwnerReadGateHttpTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private WorkspaceAgentRepository bindings;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentMemoryService memoryService;
    @Autowired private AgentUserDataConsentService consentService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private UUID ownerId;
    private UUID targetA;
    private UUID targetB;
    private UUID agentId;
    private UUID workspaceId;
    private String ownerToken;

    @BeforeEach
    void fixture() throws Exception {
        ownerId = insertUser("owner-read-owner");
        targetA = insertUser("owner-read-a");
        targetB = insertUser("owner-read-b");
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "owner-read-workspace", ownerId.toString());
        workspaceId = workspace.getId();

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(ownerId);
        principal.setName("owner-read-agent-" + UUID.randomUUID().toString().substring(0, 8));
        principal.setCreatedByUserId(ownerId.toString());
        principal.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        principal.setContentVisibilityPolicy(
                AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        agentId = principals.saveAndFlush(principal).getId();
        bindings.saveAndFlush(new WorkspaceAgent(agentId.toString(), workspaceId.toString(),
                objectMapper.readTree("[{\"actionClass\":\"read\"}]")));
        ownerToken = TestDataFactory.createWorkspaceToken(ownerId.toString(),
                "owner-read@test.local", "USER", workspaceId.toString(), 0);
    }

    @AfterEach
    void clean() {
        if (agentId != null) {
            jdbc.update("DELETE FROM human_notifications WHERE agent_principal_id = CAST(? AS UUID)",
                    agentId.toString());
            jdbc.update("DELETE FROM agent_user_data_consents "
                    + "WHERE agent_principal_id = CAST(? AS UUID)", agentId.toString());
            jdbc.update("DELETE FROM memories WHERE principal_id = CAST(? AS UUID)",
                    agentId.toString());
            if (workspaceId != null) {
                bindings.deleteById(new WorkspaceAgentId(agentId.toString(), workspaceId.toString()));
            }
            jdbc.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    ownerId.toString());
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
        if (ownerId != null) {
            users.deleteById(ownerId);
        }
    }

    @Test
    void consentedTargetBodyReturnsOnceWithOneAuditAndOneNotice() {
        AgentMemory targetMemory = memory(targetA, "target A private memory");
        consent(targetA, targetMemory.getId());

        ResponseEntity<Map> response = get(memoryPath(targetMemory.getId()));

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        Map<?, ?> view = (Map<?, ?>) response.getBody().get("memory");
        assertEquals("target A private memory", view.get("content"));
        assertEquals(Boolean.FALSE, view.get("masked"));
        assertEquals(1, ownerReadAudits());
        assertEquals(1, ownerNotices(targetA, targetMemory.getId()));
        assertEquals(0, ownerNotices(targetB, targetMemory.getId()));
    }

    @Test
    void missingConsentReturnsMetadataWithoutBodyAuditOrNotice() {
        AgentMemory targetMemory = memory(targetA, "must stay masked");

        ResponseEntity<Map> response = get(memoryPath(targetMemory.getId()));

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        Map<?, ?> view = (Map<?, ?>) response.getBody().get("memory");
        assertEquals("", view.get("content"));
        assertEquals(Boolean.TRUE, view.get("masked"));
        assertEquals("owner_content_with_consent", view.get("maskedReason"));
        assertFalse(response.getBody().toString().contains("must stay masked"));
        assertEquals(0, ownerReadAudits());
        assertEquals(0, ownerNotices(targetA, targetMemory.getId()));
    }

    @Test
    void consentForOneTargetCannotReadAnotherTargetOrAnotherMemory() {
        AgentMemory targetAOne = memory(targetA, "A one");
        AgentMemory targetATwo = memory(targetA, "A two");
        AgentMemory targetBOne = memory(targetB, "B secret");
        consent(targetA, targetAOne.getId());

        ResponseEntity<Map> allowed = get(memoryPath(targetAOne.getId()));
        assertEquals(HttpStatus.OK, allowed.getStatusCode());
        assertEquals("A one", ((Map<?, ?>) allowed.getBody().get("memory")).get("content"));

        ResponseEntity<Map> otherResource = get(memoryPath(targetATwo.getId()));
        assertEquals(HttpStatus.OK, otherResource.getStatusCode());
        assertEquals(Boolean.TRUE,
                ((Map<?, ?>) otherResource.getBody().get("memory")).get("masked"));

        ResponseEntity<Map> otherUser = get(memoryPath(targetBOne.getId()));
        assertEquals(HttpStatus.OK, otherUser.getStatusCode());
        assertEquals(Boolean.TRUE,
                ((Map<?, ?>) otherUser.getBody().get("memory")).get("masked"));
        assertFalse(otherUser.getBody().toString().contains("B secret"));
        assertEquals(1, ownerReadAudits());
        assertEquals(1, ownerNotices(targetA, targetAOne.getId()));
        assertEquals(0, ownerNotices(targetB, targetBOne.getId()));
    }

    @Test
    void listNeverReturnsAnotherUsersMemoryBody() {
        memory(targetA, "agent_user body");
        memoryService.remember(new AgentMemoryService.MemoryWrite(
                AgentMemoryService.MemoryOwner.agent(agentId), workspaceId,
                "agent private body", AgentMemory.ORIGIN_UI, ownerId.toString(), false,
                ownerId.toString(), List.of(), null, false));

        ResponseEntity<Map> response = get("/api/v1/agent-principals/" + agentId
                + "/memories?workspaceId=" + workspaceId);

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<?> rows = (List<?>) response.getBody().get("memories");
        assertEquals(1, rows.size(), String.valueOf(response.getBody()));
        assertTrue(rows.toString().contains("agent private body"));
        assertFalse(rows.toString().contains("agent_user body"));
        assertEquals(0, ownerReadAudits());
    }

    private UUID insertUser(String label) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(label + "-" + unique + "@test.local",
                "hash", label)).getId();
    }

    private AgentMemory memory(UUID subject, String content) {
        return memoryService.remember(new AgentMemoryService.MemoryWrite(
                AgentMemoryService.MemoryOwner.agentUser(agentId, subject), workspaceId, content,
                AgentMemory.ORIGIN_UI, targetA.toString(), false, ownerId.toString(), List.of(),
                null, false));
    }

    private void consent(UUID subject, UUID memoryId) {
        consentService.grant(subject, agentId, new AgentUserDataConsentService.ConsentRequest(
                "memory", memoryId.toString(), Instant.now().plusSeconds(3600)));
    }

    private String memoryPath(UUID memoryId) {
        return "/api/v1/agent-principals/" + agentId + "/memories/" + memoryId;
    }

    private ResponseEntity<Map> get(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private int ownerReadAudits() {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE user_id = CAST(? AS UUID) AND action = 'agent_owner_data_access'
                """, Integer.class, ownerId);
        return count == null ? 0 : count;
    }

    private int ownerNotices(UUID recipient, UUID memoryId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM human_notifications
                WHERE recipient_user_id = CAST(? AS UUID)
                  AND security_resource_type = 'memory'
                  AND security_resource_id = ?
                """, Integer.class, recipient, memoryId.toString());
        return count == null ? 0 : count;
    }
}
