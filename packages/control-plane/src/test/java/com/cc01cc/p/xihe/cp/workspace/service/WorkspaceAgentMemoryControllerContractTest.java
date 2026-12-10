package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentMemoryService;
import com.cc01cc.p.xihe.cp.principal.service.MemoryWriteService;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * PLAN-0629 M1-5: the memory write API on a real PostgreSQL.
 *
 * <p>What is asserted here is the part a service test cannot see: the {@code MEMORY_WRITE} <b>action
 * atom</b> gate on the wire (403 before any existence lookup), the 404 for a principal the caller
 * cannot see, the body contract ({@code additionalProperties:false}, so an unknown key is a 400), the
 * dedupe/dedupe-conflict 201/409 pair, and the archive ruling of 2026-11-03 expressed as
 * {@code DELETE → status=retired|all}.</p>
 */
class WorkspaceAgentMemoryControllerContractTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private WorkspaceAgentRepository bindingRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
    @Autowired private AgentMemoryService memoryService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID userId;
    private UUID otherUserId;
    private UUID workspaceId;
    private UUID otherWorkspaceId;
    private UUID otherPrincipalId;
    private UUID principalId;
    private UUID adminTargetPrincipalId;
    private String token;
    private TestRestClient patchClient;

    @BeforeEach
    void initPatchClient() {
        // PATCH is not supported by HttpURLConnection (the shared TestRestClient's default factory).
        patchClient = new TestRestClient(new JdkClientHttpRequestFactory());
        // Assert on 400/409 bodies, but keep an unexpected 5xx a loud failure.
        patchClient.setFailOnServerErrorsOnly();
    }

    @AfterEach
    void cleanFixtures() {
        if (principalId != null || otherPrincipalId != null) {
            jdbcTemplate.update("DELETE FROM memories WHERE owner_kind = 'agent' "
                            + "AND principal_id IN (CAST(? AS UUID), CAST(? AS UUID))",
                    String.valueOf(principalId), String.valueOf(otherPrincipalId));
        }
        if (principalId != null && workspaceId != null) {
            bindingRepository.deleteById(new WorkspaceAgentId(principalId, workspaceId));
        }
        if (otherPrincipalId != null && otherWorkspaceId != null) {
            bindingRepository.deleteById(new WorkspaceAgentId(otherPrincipalId, otherWorkspaceId));
        }
        if (adminTargetPrincipalId != null && workspaceId != null) {
            bindingRepository.deleteById(new WorkspaceAgentId(adminTargetPrincipalId, workspaceId));
            principalRepository.deleteById(adminTargetPrincipalId);
        }
        if (workspaceId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
            jdbcTemplate.update("DELETE FROM audit_logs WHERE CAST(workspace_id AS VARCHAR) = ?",
                    workspaceId.toString());
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
        }
        if (otherWorkspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, otherWorkspaceId);
        }
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principalRepository.deleteById(principalId);
        }
        if (otherPrincipalId != null) {
            principalRepository.deleteById(otherPrincipalId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", userId.toString());
            userRepository.deleteById(userId);
        }
        if (otherUserId != null) {
            userRepository.deleteById(otherUserId);
        }
    }

    @Test
    void writeNeedsTheMemoryAtomAndOnlyThenFindsThePrincipal() throws Exception {
        fixture();

        // 1) No atom: 403, and the check happens before the visibility lookup (no existence oracle).
        ResponseEntity<Map> denied = createMemory(randomUuid().toString(), Map.of("content", "x"));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));
        assertEquals("FORBIDDEN", denied.getBody().get("code"));

        addGrant("MEMORY_WRITE", workspaceId.toString());

        // 2) Atom held, principal not visible in this workspace: the read face's 404.
        ResponseEntity<Map> invisible = createMemory(otherPrincipalId.toString(), Map.of("content", "x"));
        assertEquals(HttpStatus.NOT_FOUND, invisible.getStatusCode(), String.valueOf(invisible.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", invisible.getBody().get("code"));

        // 3) Atom held + visible principal: created with the injected provenance.
        ResponseEntity<Map> created = createMemory(principalId.toString(), Map.of("content", "Deploys on Fridays"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        Map<?, ?> view = (Map<?, ?>) created.getBody().get("memory");
        assertNotNull(view, "the create response is {memory:{…}}: " + created.getBody());
        assertEquals("Deploys on Fridays", view.get("content"));
        assertEquals(Boolean.FALSE, view.get("pinned"));
        assertEquals("manual", view.get("origin"), "origin=ui maps to the UI bucket `manual`");
        assertEquals(Boolean.FALSE, view.get("archived"));
        assertNull(view.get("deletedAt"));
        assertNotNull(view.get("createdAt"));
        assertFalse(view.containsKey("type"), "V106 removed the profile/fact classification");
    }

    @Test
    void createDedupesAndRejectsBadBodies() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", workspaceId.toString());

        ResponseEntity<Map> first = createMemory(principalId.toString(), Map.of("content", "  Likes   concise answers "));
        assertEquals(HttpStatus.CREATED, first.getStatusCode(), String.valueOf(first.getBody()));
        ResponseEntity<Map> second = createMemory(principalId.toString(), Map.of("content", "Likes concise answers"));
        assertEquals(HttpStatus.CREATED, second.getStatusCode(), String.valueOf(second.getBody()));
        assertEquals(
                ((Map<?, ?>) first.getBody().get("memory")).get("id"),
                ((Map<?, ?>) second.getBody().get("memory")).get("id"),
                "the same normalized assertion is one row, whatever the whitespace");
        assertEquals(1, memories.count());

        assertInvalid(principalId.toString(), Map.of("content", "x", "type", "fact"),
                "additionalProperties:false: `type` is gone (V106)");
        assertInvalid(principalId.toString(), Map.of("content", "x", "extra", 1), "unknown key");
        assertInvalid(principalId.toString(), Map.of(), "content is required");
        assertInvalid(principalId.toString(), Map.of("content", 42), "content must be a string");
        assertInvalid(principalId.toString(), Map.of("content", "x", "pinned", "yes"), "pinned must be a boolean");
        assertInvalid(principalId.toString(), Map.of("content", "   \u200B  "), "blank content");

        ResponseEntity<Map> tooLong = createMemory(principalId.toString(),
                Map.of("content", "x".repeat(8001)));
        assertEquals(HttpStatus.BAD_REQUEST, tooLong.getStatusCode());
        assertEquals("MEMORY_CONTENT_TOO_LONG", tooLong.getBody().get("code"));
        assertEquals(1, memories.count(), "no rejected write may reach the table");
    }

    @Test
    void patchEditsContentAndPinAndRefusesADedupeCollision() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", workspaceId.toString());
        String idA = createdId(createMemory(principalId.toString(), Map.of("content", "first assertion")));
        String idB = createdId(createMemory(principalId.toString(), Map.of("content", "second assertion")));

        ResponseEntity<Map> pinned = patchMemory(principalId.toString(), idB, Map.of("pinned", true));
        assertEquals(HttpStatus.OK, pinned.getStatusCode(), String.valueOf(pinned.getBody()));
        Map<?, ?> pinnedView = (Map<?, ?>) pinned.getBody().get("memory");
        assertEquals(Boolean.TRUE, pinnedView.get("pinned"));
        assertEquals("second assertion", pinnedView.get("content"), "an omitted field is left alone");

        ResponseEntity<Map> collision = patchMemory(principalId.toString(), idB, Map.of("content", "first assertion"));
        assertEquals(HttpStatus.CONFLICT, collision.getStatusCode(), String.valueOf(collision.getBody()));
        assertEquals("MEMORY_DUPLICATE", collision.getBody().get("code"));

        ResponseEntity<Map> edited = patchMemory(principalId.toString(), idB, Map.of("content", "second, edited"));
        assertEquals(HttpStatus.OK, edited.getStatusCode(), String.valueOf(edited.getBody()));
        assertEquals("second, edited", ((Map<?, ?>) edited.getBody().get("memory")).get("content"));
        assertNotEquals(idA, idB, "two distinct assertions are two rows");
        assertInvalidPatch(principalId.toString(), idB, Map.of(), "an empty PATCH names no change");
        assertInvalidPatch(principalId.toString(), idB, Map.of("type", "fact"), "`type` is gone");
        assertInvalidPatch(principalId.toString(), idB, Map.of("content", 7), "content must be a string");

        ResponseEntity<Map> foreign = patchMemory(principalId.toString(), randomUuid().toString(),
                Map.of("pinned", false));
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode(), String.valueOf(foreign.getBody()));
        assertEquals("MEMORY_NOT_FOUND", foreign.getBody().get("code"));
    }

    @Test
    void deleteArchivesAndTheStatusQueryReadsItBack() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", workspaceId.toString());
        String id = createdId(createMemory(principalId.toString(), Map.of("content", "Archived by ruling")));

        List<Map<String, Object>> active = listMemories("active");
        assertEquals(1, active.size());
        assertEquals(Boolean.FALSE, active.getFirst().get("archived"));

        ResponseEntity<Void> archived = deleteMemory(principalId.toString(), id);
        assertEquals(HttpStatus.NO_CONTENT, archived.getStatusCode());

        assertEquals(0, listMemories("active").size(), "an archived row leaves the default read face");
        List<Map<String, Object>> retired = listMemories("retired");
        assertEquals(1, retired.size(), "the archive view must be readable, or it looks like data loss");
        assertEquals(Boolean.TRUE, retired.getFirst().get("archived"));
        assertNotNull(retired.getFirst().get("deletedAt"));
        assertEquals(1, listMemories("all").size());
        assertEquals(1, countAudit("memory_deleted"));

        ResponseEntity<Map> badStatus = listMemoriesResponse("nonsense");
        assertEquals(HttpStatus.BAD_REQUEST, badStatus.getStatusCode(), String.valueOf(badStatus.getBody()));
        assertEquals("INVALID_REQUEST", badStatus.getBody().get("code"),
                "an unknown status is a 400, never a silent fallback");

        assertEquals(HttpStatus.NOT_FOUND, deleteMemory(principalId.toString(), id).getStatusCode(),
                "archiving twice is a 404, not a second audit row");

        ResponseEntity<Map> rewritten = createMemory(principalId.toString(), Map.of("content", "Archived by ruling"));
        assertEquals(HttpStatus.CREATED, rewritten.getStatusCode());
        String rewrittenId = createdId(rewritten);
        assertFalse(rewrittenId.equals(id), "the archive freed the dedupe key");
    }

    @Test
    void selfAtomWritesOwnPrincipalWithoutAnyMemoryWriteGrant() throws Exception {
        fixture();
        // BL-349: WS_* roles no longer carry SELF (they are agent-bindable). The human USER role
        // carries it; this fixture uses a bare user + workspace role, so grant the human-tier atom
        // explicitly and add NO MEMORY_WRITE (any subject) grant.
        addGrant("MEMORY_WRITE_SELF", "*");
        ResponseEntity<Map> own = createMemory(principalId.toString(),
                Map.of("content", "Own principal memory"));
        assertEquals(HttpStatus.CREATED, own.getStatusCode(), String.valueOf(own.getBody()));

        // A principal created by another user is not "mine": 403 even though SELF is held.
        ResponseEntity<Map> foreign = createMemory(otherPrincipalId.toString(),
                Map.of("content", "Foreign memory"));
        assertEquals(HttpStatus.FORBIDDEN, foreign.getStatusCode(), String.valueOf(foreign.getBody()));
        assertEquals("FORBIDDEN", foreign.getBody().get("code"));

        // The audit trail names the atom and its grant provenance (role → MEMORY_WRITE_SELF).
        Integer hits = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'authorization_atom_hit'"
                        + " AND CAST(workspace_id AS VARCHAR) = ? AND details LIKE '%MEMORY_WRITE_SELF%'",
                Integer.class, workspaceId.toString());
        assertNotNull(hits);
        assertEquals(1, hits.intValue(), "the self write must record atom → grant source");
    }

    @Test
    void workspaceAdminWritesAnySubjectInTheWorkspace() throws Exception {
        fixture();
        // WS_OWNER carries MEMORY_WRITE (ruling B), so any visible subject is writable.
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId.toString(), WorkspaceRole.OWNER);
        adminTargetPrincipalId = newPrincipal("Admin target", otherUserId);
        bindingRepository.saveAndFlush(new WorkspaceAgent(adminTargetPrincipalId.toString(),
                workspaceId.toString(), objectMapper.readTree("[{\"actionClass\":\"read\"}]")));

        ResponseEntity<Map> created = createMemory(adminTargetPrincipalId.toString(),
                Map.of("content", "Admin writes another owner's subject"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
    }

    // ── fixtures / helpers ────────────────────────────────────────────────────────────────

    private void fixture() throws Exception {
        User user = userRepository.saveAndFlush(new User("memory-write-" + UUID.randomUUID() + "@test.com",
                "hash", "Memory Write Test"));
        userId = user.getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory write ws", userId.toString()).getId();
        otherWorkspaceId = workspaceFixture.createOwnedWorkspace("Memory other ws", userId.toString()).getId();
        // EDITOR is the ordinary operator: WS_OWNER materializes atoms by design and would bypass the gate.
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId.toString(), WorkspaceRole.EDITOR);
        workspaceFixture.bindWorkspaceRole(otherWorkspaceId.toString(), userId.toString(), WorkspaceRole.EDITOR);

        otherUserId = userRepository.saveAndFlush(new User(
                "memory-other-" + UUID.randomUUID() + "@test.com", "hash", "Other User")).getId();
        principalId = newPrincipal("MemoryAgent", userId);
        bindingRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                objectMapper.readTree("[{\"actionClass\":\"read\"}]")));
        otherPrincipalId = newPrincipal("OtherWorkspaceAgent", otherUserId);
        bindingRepository.saveAndFlush(new WorkspaceAgent(otherPrincipalId.toString(), otherWorkspaceId.toString(),
                objectMapper.readTree("[{\"actionClass\":\"read\"}]")));
        addGrant("read", "*");
        token = TestDataFactory.createWorkspaceToken(userId.toString(), user.getEmail(), "USER",
                workspaceId.toString(), 0);
    }

    private UUID newPrincipal(String name, UUID creatorId) throws Exception {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(creatorId);
        principal.setName(name);
        principal.setCreatedByUserId(creatorId.toString());
        principal.setTemplateId("template-1");
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }

    private void addGrant(String actionClass, String resource) throws Exception {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(userId);
        grant.setSubjectType("user");
        grant.setSubjectId(userId);
        grant.setSource(GrantSources.ASSIGNED);
        grant.setReadState("read");
        grant.setPermissions(objectMapper.readTree("[{\"actionClass\":\"" + actionClass
                + "\",\"resource\":\"" + resource + "\"}]"));
        grantRepository.saveAndFlush(grant);
    }

    private static UUID randomUuid() {
        return UUID.randomUUID();
    }

    private String createdId(ResponseEntity<Map> response) {
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        return String.valueOf(((Map<?, ?>) response.getBody().get("memory")).get("id"));
    }

    private void assertInvalid(String principalId, Map<String, Object> body, String why) {
        ResponseEntity<Map> response = createMemory(principalId, body);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), why + " — " + response.getBody());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"), why);
    }

    private void assertInvalidPatch(String principalId, String memoryId, Map<String, Object> body, String why) {
        ResponseEntity<Map> response = patchMemory(principalId, memoryId, body);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), why + " — " + response.getBody());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"), why);
    }

    private String basePath(String principalId) {
        // The contract tests exercise the canonical subject-level route; the workspace travels as
        // the authorization context via the query parameter.
        return "/api/v1/agent-principals/" + principalId + "/memories";
    }

    private ResponseEntity<Map> createMemory(String principalId, Map<String, Object> body) {
        return exchange(HttpMethod.POST, basePath(principalId) + "?workspaceId=" + workspaceId, body);
    }

    private ResponseEntity<Map> patchMemory(String principalId, String memoryId, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return patchClient.exchange(url(basePath(principalId) + "/" + memoryId
                        + "?workspaceId=" + workspaceId), HttpMethod.PATCH,
                new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Void> deleteMemory(String principalId, String memoryId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restClient.exchange(url(basePath(principalId) + "/" + memoryId
                        + "?workspaceId=" + workspaceId), HttpMethod.DELETE,
                new HttpEntity<>(headers), Void.class);
    }

    private List<Map<String, Object>> listMemories(String status) {
        ResponseEntity<Map> response = listMemoriesResponse(status);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) response.getBody().get("memories");
        assertNotNull(rows, "the frozen {memories:[…]} envelope: " + response.getBody());
        return rows;
    }

    private ResponseEntity<Map> listMemoriesResponse(String status) {
        return exchange(HttpMethod.GET, basePath(principalId.toString())
                + "?workspaceId=" + workspaceId + "&status=" + status, null);
    }

    private int countAudit(String action) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ? AND resource_type = 'agent_memory' "
                        + "AND CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, action, workspaceId.toString());
    }

    // ── V107: the subject-level route ────────────────────────────────────────────────────

    private String subjectBasePath() {
        return "/api/v1/agent-principals/" + principalId + "/memories";
    }

    private String nestedBasePath() {
        return "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId + "/memories";
    }

    @Test
    void subjectLevelRouteReadsRowsAndCarriesNoWorkspaceField() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", "*");
        String id = createdId(createMemory(principalId.toString(), Map.of("content", "Shared across workspaces")));

        ResponseEntity<Map> newPath = exchange(HttpMethod.GET,
                subjectBasePath() + "?workspaceId=" + workspaceId + "&status=active", null);
        assertEquals(HttpStatus.OK, newPath.getStatusCode(), String.valueOf(newPath.getBody()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) newPath.getBody().get("memories");
        assertEquals(1, rows.size(), String.valueOf(newPath.getBody()));
        assertEquals(id, rows.get(0).get("id"), "the subject route returns the persisted row");
        assertFalse(rows.get(0).containsKey("workspaceId"),
                "V107: a memory row is not owned by a workspace, so the view must not carry one");
    }

    @Test
    void workspaceNestedMemoryAliasesAreGone() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", "*");
        String oldBase = nestedBasePath();

        ResponseEntity<Map> get = exchange(HttpMethod.GET, oldBase + "?status=active", null);
        assertEquals(HttpStatus.NOT_FOUND, get.getStatusCode(), String.valueOf(get.getBody()));

        ResponseEntity<Map> create = exchange(HttpMethod.POST, oldBase,
                Map.of("content", "must not write through the retired alias"));
        assertEquals(HttpStatus.NOT_FOUND, create.getStatusCode(), String.valueOf(create.getBody()));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> update = patchClient.exchange(
                url(oldBase + "/" + UUID.randomUUID()), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("content", "retired"), headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, update.getStatusCode(), String.valueOf(update.getBody()));

        ResponseEntity<Void> delete = restClient.exchange(
                url(oldBase + "/" + UUID.randomUUID()), HttpMethod.DELETE,
                new HttpEntity<>(headers), Void.class);
        assertEquals(HttpStatus.NOT_FOUND, delete.getStatusCode(), String.valueOf(delete.getBody()));
    }

    @Test
    void subjectLevelRouteRejectsAMissingAuthorizationWorkspace() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", "*");

        // The workspace is the authorization context, so omitting it is a malformed request, not an
        // implicit "no workspace needed" read: Spring rejects the required query parameter with the
        // project's standard 400 envelope before any lookup happens.
        ResponseEntity<Map> missing = exchange(HttpMethod.GET, subjectBasePath(), null);
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode(), String.valueOf(missing.getBody()));
        assertEquals("INVALID_REQUEST", missing.getBody().get("code"));

        // With a workspace present the read face uses the visibility gate (the same one the nested
        // alias used), not MEMORY_WRITE: an empty set is the answer, not a 403.
        ResponseEntity<Map> listed = exchange(HttpMethod.GET, subjectBasePath() + "?workspaceId=" + workspaceId, null);
        assertEquals(HttpStatus.OK, listed.getStatusCode(), String.valueOf(listed.getBody()));
        assertEquals(List.of(), listed.getBody().get("memories"));
    }

    // ── task-1917: slotKey / conflict over the HTTP write face ─────────────────────────

    @Test
    void slotKeyOverHttpSupersedesThePriorValueAndLeavesBothRowsStored() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", workspaceId.toString());

        ResponseEntity<Map> first = createMemory(principalId.toString(),
                Map.of("content", "The deploy window is 09:00 UTC.", "slotKey", "deploy-window"));
        assertEquals(HttpStatus.CREATED, first.getStatusCode(), String.valueOf(first.getBody()));
        UUID priorId = UUID.fromString(createdId(first));

        ResponseEntity<Map> next = createMemory(principalId.toString(),
                Map.of("content", "The deploy window is 10:30 UTC.", "slotKey", "deploy-window"));
        assertEquals(HttpStatus.CREATED, next.getStatusCode(), String.valueOf(next.getBody()));
        UUID nextId = UUID.fromString(createdId(next));

        AgentMemory prior = memories.findById(priorId).orElseThrow();
        AgentMemory current = memories.findById(nextId).orElseThrow();
        assertEquals(AgentMemory.STATE_SUPERSEDED, prior.getLifecycleState(),
                "the HTTP write must reach the same slot writer the service tests pin");
        assertNull(prior.getDeletedAt(), "supersede is a state transition, never an archive");
        assertEquals(priorId, current.getSupersedesMemoryId());
        assertEquals("deploy-window", current.getSlotKey());
        assertEquals(2, memories.count(), "both rows stay durable");

        ResponseEntity<Map> repeated = createMemory(principalId.toString(),
                Map.of("content", "The deploy window is 10:30 UTC.", "slotKey", "deploy-window"));
        assertEquals(nextId.toString(), createdId(repeated),
                "a repeated slot write is a dedupe hit, not a third row");
        assertEquals(2, memories.count());

        assertEquals(List.of(nextId.toString()), listMemories("active").stream()
                .map(row -> row.get("id")).toList(),
                "injection/list must see only the new slot value");
    }

    @Test
    void conflictOverHttpKeepsBothRowsActiveInOneGroup() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", workspaceId.toString());

        UUID firstId = UUID.fromString(createdId(createMemory(principalId.toString(),
                Map.of("content", "The deploy window is 09:00 UTC.", "slotKey", "deploy-window"))));
        ResponseEntity<Map> conflicting = createMemory(principalId.toString(),
                Map.of("content", "The deploy window is 10:30 UTC.",
                        "slotKey", "deploy-window", "conflict", true));
        assertEquals(HttpStatus.CREATED, conflicting.getStatusCode(),
                String.valueOf(conflicting.getBody()));
        UUID secondId = UUID.fromString(createdId(conflicting));

        AgentMemory first = memories.findById(firstId).orElseThrow();
        AgentMemory second = memories.findById(secondId).orElseThrow();
        assertEquals(AgentMemory.STATE_ACTIVE, first.getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE, second.getLifecycleState());
        assertNotNull(second.getConflictGroupId());
        assertEquals(second.getConflictGroupId(), first.getConflictGroupId());
        assertEquals(2, listMemories("active").size(),
                "a conflict keeps both facts injectable instead of silently dropping one");
    }

    @Test
    void slotFieldsRejectBadShapesWithoutReachingTheTable() throws Exception {
        fixture();
        addGrant("MEMORY_WRITE", workspaceId.toString());

        assertInvalid(principalId.toString(),
                Map.of("content", "x", "conflict", true), "conflict requires slotKey");
        assertInvalid(principalId.toString(),
                Map.of("content", "x", "slotKey", ""), "blank slotKey");
        assertInvalid(principalId.toString(),
                Map.of("content", "x", "slotKey", 7), "slotKey must be a string");
        assertInvalid(principalId.toString(),
                Map.of("content", "x", "slotKey", "s", "conflict", "yes"),
                "conflict must be a boolean");
        assertInvalid(principalId.toString(),
                Map.of("content", "x", "slotKey", "s", "subjectUserId", userId.toString()),
                "a client cannot choose the owner partition");
        assertEquals(0, memories.count(), "no rejected write may reach the table");
    }

    @Test
    void subjectLevelWriteKeepsTheAtomGateBeforeExistence() throws Exception {
        fixture();

        // No atom yet: 403 even for a principal that is not mine (no existence oracle). The own
        // principal would be allowed by MEMORY_WRITE_SELF since BL-345, so this uses another user's
        // principal to keep proving the "any subject" gate.
        ResponseEntity<Map> denied = exchange(HttpMethod.POST,
                "/api/v1/agent-principals/" + otherPrincipalId + "/memories?workspaceId=" + workspaceId,
                Map.of("content", "x"));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));

        addGrant("MEMORY_WRITE", "*");
        ResponseEntity<Map> created = exchange(HttpMethod.POST,
                subjectBasePath() + "?workspaceId=" + workspaceId, Map.of("content", "Written subject-level"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        Map<?, ?> view = (Map<?, ?>) created.getBody().get("memory");
        assertEquals("Written subject-level", view.get("content"));
        assertEquals("manual", view.get("origin"));
        assertFalse(view.containsKey("workspaceId"), "no workspace semantics on the wire (V107)");
    }

    // ── task-2008: user-owned export/delete (draft wire) ────────────────────────────────

    @Test
    void userExportsOnlyOwnUserAndAgentUserRowsWithoutLocators() throws Exception {
        fixture();
        AgentMemory ownUser = memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.user(userId), "Own user memory", List.of()));
        AgentMemory ownShared = memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.agentUser(principalId, userId), "Own shared memory",
                List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "docs/own.md",
                        workspaceId, null, null, "file:///srv/secret/own.md", null))));
        memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.agent(principalId), "Agent private memory", List.of()));
        AgentMemory otherUser = memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.user(otherUserId), "Other user memory", List.of()));

        ResponseEntity<Map> exported = exportOwnMemories();

        assertEquals(HttpStatus.OK, exported.getStatusCode(), String.valueOf(exported.getBody()));
        assertEquals(userId.toString(), exported.getBody().get("userId"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) exported.getBody().get("memories");
        assertNotNull(rows, "the draft envelope is {format,userId,exportedAt,memories}: "
                + exported.getBody());
        assertEquals(2, rows.size(), String.valueOf(rows));
        assertEquals(ownUser.getId().toString(), rows.get(0).get("id"));
        assertEquals(ownShared.getId().toString(), rows.get(1).get("id"));
        assertFalse(rows.stream().anyMatch(row -> otherUser.getId().toString().equals(row.get("id"))));
        assertFalse(rows.stream().anyMatch(row -> "Agent private memory".equals(row.get("content"))));
        assertFalse(exported.getBody().toString().contains("file:///srv/secret/own.md"),
                "ref locator is internal and must not be exported");
    }

    @Test
    void userExportRejectsABodyThatNamesTheTargetUser() throws Exception {
        fixture();

        ResponseEntity<Map> rejected = exchangeWithBody(HttpMethod.GET,
                "/api/v1/agent-principals/" + principalId + "/memories/export",
                Map.of("userId", otherUserId.toString()));

        assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode(), String.valueOf(rejected.getBody()));
        assertEquals("INVALID_REQUEST", rejected.getBody().get("code"));
    }

    @Test
    void userCannotDeleteAnotherUsersOrAgentPrivateMemoryOverHttp() throws Exception {
        fixture();
        AgentMemory otherUser = memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.user(otherUserId), "Other user memory", List.of()));
        AgentMemory agentPrivate = memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.agent(principalId), "Agent private memory", List.of()));

        ResponseEntity<Map> otherRejected = deleteOwnMemory(otherUser.getId());
        assertEquals(HttpStatus.NOT_FOUND, otherRejected.getStatusCode(), String.valueOf(otherRejected.getBody()));
        assertEquals("MEMORY_NOT_FOUND", otherRejected.getBody().get("code"));
        assertNull(memories.findById(otherUser.getId()).orElseThrow().getDeletedAt());

        ResponseEntity<Map> privateRejected = deleteOwnMemory(agentPrivate.getId());
        assertEquals(HttpStatus.NOT_FOUND, privateRejected.getStatusCode(), String.valueOf(privateRejected.getBody()));
        assertEquals("MEMORY_NOT_FOUND", privateRejected.getBody().get("code"));
        assertNull(memories.findById(agentPrivate.getId()).orElseThrow().getDeletedAt());
    }

    @Test
    void userDeleteSoftDeletesInvalidatesRefsAndAuditsWithoutContent() throws Exception {
        fixture();
        AgentMemory own = memoryService.remember(memoryWrite(
                AgentMemoryService.MemoryOwner.user(userId), "Delete from HTTP",
                List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "docs/delete.md",
                        workspaceId, null, null, "file:///srv/secret/delete.md", null))));

        ResponseEntity<Map> deleted = deleteOwnMemory(own.getId());
        assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode(), String.valueOf(deleted.getBody()));

        AgentMemory row = memories.findById(own.getId()).orElseThrow();
        assertNotNull(row.getDeletedAt());
        assertEquals(0, exportOwnMemories().getBody().get("memories") instanceof List<?> rows ? rows.size() : -1);
        List<MemoryRef> refs = memoryRefs.findByMemoryIdOrderByCreatedAtAsc(own.getId());
        assertEquals(1, refs.size(), "the ref row stays as provenance evidence");
        assertNull(refs.getFirst().getLocator());
        assertNull(refs.getFirst().getExcerptHash());

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "SELECT details FROM audit_logs WHERE action = 'memory_deleted'"
                        + " AND resource_type = 'agent_memory' AND resource_id = ?",
                own.getId().toString());
        String details = String.valueOf(audit.get("details"));
        assertFalse(details.contains("Delete from HTTP"), "the audit must never copy memory content");
        assertFalse(details.contains("file:///srv/secret/delete.md"));

        ResponseEntity<Map> deletedTwice = deleteOwnMemory(own.getId());
        assertEquals(HttpStatus.NOT_FOUND, deletedTwice.getStatusCode(),
                "a second delete must not create a second audit trail");
    }

    private AgentMemoryService.MemoryWrite memoryWrite(AgentMemoryService.MemoryOwner owner,
                                                       String content,
                                                       List<MemoryWriteService.Ref> refs) {
        return new AgentMemoryService.MemoryWrite(owner, workspaceId, content, AgentMemory.ORIGIN_UI,
                userId.toString(), false, userId.toString(), refs);
    }

    private ResponseEntity<Map> exportOwnMemories() {
        return exchange(HttpMethod.GET,
                "/api/v1/agent-principals/" + principalId + "/memories/export", null);
    }

    private ResponseEntity<Map> deleteOwnMemory(UUID memoryId) {
        return exchange(HttpMethod.DELETE,
                "/api/v1/agent-principals/" + principalId + "/memories/own/" + memoryId, null);
    }

    private ResponseEntity<Map> exchangeWithBody(HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return patchClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }

    @SuppressWarnings("unchecked")
    private <T> ResponseEntity<T> exchange(HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), (Class<T>) Map.class);
    }
}
