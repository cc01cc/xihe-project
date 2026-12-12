package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthorizationExplainContractTest extends AbstractReusableIntegrationTest {
    private static final String EXPLAIN = "/api/v1/authorization/explain";
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private SessionRepository sessionRepository;
    @Test
    void anAnonymousCallerIsRefused() {
        ResponseEntity<String> response = restClient.exchange(baseUrl + EXPLAIN, HttpMethod.POST,
                new HttpEntity<>(Map.of("actionClass", "read"), jsonHeaders(null, null)), String.class);
        assertTrue(response.getStatusCode() == HttpStatus.UNAUTHORIZED
                        || response.getStatusCode() == HttpStatus.FORBIDDEN,
                "explain must not be anonymous-accessible, got " + response.getStatusCode());
    }
    @Test
    void theHolderOfAnAtomIsAllowedAndSeesTheRowThatAuthorizedIt() {
        AuthResponse caller = registerAuth("t125-holder@test.com");
        UUID userId = UUID.fromString(caller.getUser().getId());
        UUID grantId = grantInstanceAtom(userId, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK);
        ResponseEntity<String> response = post(caller.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        JsonNode body = parse(response.getBody());
        assertTrue(body.path("allowed").asBoolean(), response.getBody());
        assertEquals(-1, body.path("deepestMissingLevel").asInt(),
                "an allowed decision has no missing level: " + response.getBody());
        assertTrue(body.path("missingAtom").isNull(), response.getBody());
        assertEquals(0, body.path("missingLevels").size(), response.getBody());
        assertEquals(1, body.path("evaluatedLevels").size(), response.getBody());
        assertEquals("user-grants", body.path("evaluatedLevels").get(0).path("label").asText(),
                response.getBody());
        assertTrue(body.path("evaluatedLevels").get(0).path("matched").asBoolean(),
                response.getBody());
        JsonNode matched = body.path("matchedGrantRefs");
        assertEquals(1, matched.size(), response.getBody());
        assertEquals(grantId.toString(), matched.get(0).path("grantId").asText(),
                "the referenced row must be the caller's own grant: " + response.getBody());
        assertEquals(GrantSources.ASSIGNED, matched.get(0).path("grantSource").asText(),
                response.getBody());
        assertTrue(matched.get(0).path("originPresetId").isNull(),
                "an import with no attributed template cites no template: " + response.getBody());
        assertEquals(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK),
                matched.get(0).path("actionClass").asText(), response.getBody());
    }
    @Test
    void anImportedRowCitesItsTemplateAsProvenanceAndNotAsAuthority() {
        AuthResponse caller = registerAuth("t933-import@test.com");
        UUID userId = UUID.fromString(caller.getUser().getId());
        UUID templateId = UUID.randomUUID();
        grantInstanceAtom(userId, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK, templateId);
        ResponseEntity<String> response = post(caller.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        JsonNode body = parse(response.getBody());
        assertTrue(body.path("allowed").asBoolean(),
                "an orphan template id must not change the decision (no FK, no filter): "
                        + response.getBody());
        JsonNode matched = body.path("matchedGrantRefs");
        assertEquals(1, matched.size(), response.getBody());
        assertEquals(GrantSources.ASSIGNED, matched.get(0).path("grantSource").asText(),
                "the authority is the row, never its template: " + response.getBody());
        assertEquals(templateId.toString(), matched.get(0).path("originPresetId").asText(),
                "an assigned row cites the template its atom was imported from: "
                        + response.getBody());
    }
    @Test
    void aMissingAtomIsReportedWithItsLevelAndReason() {
        AuthResponse caller = registerAuth("t125-denied@test.com");
        ResponseEntity<String> response = post(caller.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_MANAGE_ROLES), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(),
                "a refusal is a successful explanation, not an HTTP error: " + response.getBody());
        JsonNode body = parse(response.getBody());
        assertFalse(body.path("allowed").asBoolean(), response.getBody());
        assertEquals(0, body.path("deepestMissingLevel").asInt(), response.getBody());
        JsonNode miss = body.path("missingAtom");
        assertFalse(miss.isNull(), response.getBody());
        assertEquals(0, miss.path("level").asInt(), response.getBody());
        assertEquals("user-grants", miss.path("levelLabel").asText(), response.getBody());
        assertEquals(com.cc01cc.p.xihe.cp.policy.AtomNames.action(ToolFaceRegistry.ACTION_MANAGE_ROLES),
                miss.path("actionClass").asText(),
                response.getBody());
        assertEquals("no-matching-atom", miss.path("reason").asText(),
                "the level has rows, none of them matches: " + response.getBody());
        assertEquals(0, body.path("matchedGrantRefs").size(), response.getBody());
        assertFalse(body.path("evaluatedLevels").get(0).path("matched").asBoolean(),
                response.getBody());
    }
    @Test
    void anotherSubjectsGrantNeverAppearsInTheBody() {
        AuthResponse alice = registerAuth("t125-alice@test.com");
        AuthResponse bob = registerAuth("t125-bob@test.com");
        UUID aliceId = UUID.fromString(alice.getUser().getId());
        UUID bobId = UUID.fromString(bob.getUser().getId());
        UUID aliceGrant = grantInstanceAtom(aliceId, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK);
        UUID bobGrant = grantInstanceAtom(bobId, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK);
        assertNotEquals(aliceGrant, bobGrant);
        ResponseEntity<String> response = post(alice.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        assertTrue(parse(response.getBody()).path("allowed").asBoolean(), response.getBody());
        assertTrue(response.getBody().contains(aliceGrant.toString()),
                "the caller's own row must be cited: " + response.getBody());
        assertFalse(response.getBody().contains(bobGrant.toString()),
                "another subject's grant must never be echoed: " + response.getBody());
        assertFalse(response.getBody().contains(bobId.toString()),
                "another subject's id must never be echoed: " + response.getBody());
    }
    @Test
    void aSessionIdResolvesThroughTheSessionReadFace() {
        AuthResponse owner = registerAuth("t125-session@test.com");
        String ownerId = owner.getUser().getId();
        UUID workspaceId = workspaceFixture.createOwnedWorkspace("t125 explain ws", ownerId).getId();
        Session session = new Session(workspaceId.toString(), ownerId, "t125 explain session");
        session.setId(UUID.randomUUID());
        session = sessionRepository.save(session);
        ResponseEntity<String> unknown = post(owner.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_READ,
                        "sessionId", UUID.randomUUID().toString()), workspaceId.toString());
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode(), unknown.getBody());
        assertEquals("SESSION_NOT_FOUND", problemCode(unknown.getBody()));
        ResponseEntity<String> readable = post(owner.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_READ,
                        "sessionId", session.getId().toString()), workspaceId.toString());
        assertEquals(HttpStatus.OK, readable.getStatusCode(), readable.getBody());
        JsonNode body = parse(readable.getBody());
        assertEquals(1, body.path("evaluatedLevels").size(), readable.getBody());
        ResponseEntity<String> malformed = post(owner.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_READ, "sessionId", "not-a-uuid"),
                workspaceId.toString());
        assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode(), malformed.getBody());
        assertEquals("INVALID_REQUEST", problemCode(malformed.getBody()));
    }
    @Test
    void aCallerWithoutARoleInTheAddressedWorkspaceIsRefusedByTheTenantGuard() {
        AuthResponse owner = registerAuth("t125-owner@test.com");
        AuthResponse stranger = registerAuth("t125-stranger@test.com");
        UUID workspaceId = workspaceFixture
                .createOwnedWorkspace("t125 stranger ws", owner.getUser().getId()).getId();
        ResponseEntity<String> response = post(stranger.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_READ), workspaceId.toString());
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), response.getBody());
        assertEquals("WORKSPACE_FORBIDDEN", problemCode(response.getBody()));
    }
    @Test
    void requestShapeErrorsStayInvalidRequest() {
        AuthResponse caller = registerAuth("t125-shape@test.com");
        ResponseEntity<String> missing = post(caller.getAccessToken(), EXPLAIN,
                Map.of("resource", "a.md"), null);
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode(), missing.getBody());
        assertEquals("INVALID_REQUEST", problemCode(missing.getBody()));
        assertTrue(missing.getBody().contains("actionClass is required"), missing.getBody());
        Map<String, Object> nonString = new LinkedHashMap<>();
        nonString.put("actionClass", ToolFaceRegistry.ACTION_READ);
        nonString.put("resource", 5);
        ResponseEntity<String> badResource = post(caller.getAccessToken(), EXPLAIN, nonString, null);
        assertEquals(HttpStatus.BAD_REQUEST, badResource.getStatusCode(), badResource.getBody());
        assertEquals("INVALID_REQUEST", problemCode(badResource.getBody()));
        ResponseEntity<String> blank = post(caller.getAccessToken(), EXPLAIN,
                Map.of("actionClass", ToolFaceRegistry.ACTION_READ, "resource", "   "), null);
        assertEquals(HttpStatus.OK, blank.getStatusCode(), blank.getBody());
        JsonNode miss = parse(blank.getBody()).path("missingAtom");
        assertTrue(miss.isNull() || !"blank-resource".equals(miss.path("reason").asText()),
                "a blank resource is normalised to * before the kernel: " + blank.getBody());
    }
    private UUID grantInstanceAtom(UUID subjectId, String actionClass) {
        return grantInstanceAtom(subjectId, actionClass, null);
    }
    private UUID grantInstanceAtom(UUID subjectId, String actionClass, UUID originPresetId) {
        ArrayNode permissions = objectMapper.createArrayNode();
        ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", com.cc01cc.p.xihe.cp.policy.AtomNames.action(actionClass));
        permissions.add(atom);
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(GrantPrincipalPathResolver.USER);
        grant.setSubjectId(subjectId);
        grant.setSource(GrantSources.ASSIGNED);
        grant.setOriginPresetId(originPresetId);
        grant.setPermissions(permissions);
        return grantRepository.save(grant).getId();
    }
    private AuthResponse registerAuth(String email) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "t125"), AuthResponse.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody());
        return response.getBody();
    }
    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception unparseable) {
            throw new AssertionError("unparseable body: " + body, unparseable);
        }
    }
    private ResponseEntity<String> post(String token, String path, Map<String, Object> body,
                                        String workspaceId) {
        return restClient.exchange(baseUrl + path, HttpMethod.POST,
                new HttpEntity<>(body, jsonHeaders(token, workspaceId)), String.class);
    }
    private static HttpHeaders jsonHeaders(String token, String workspaceId) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (workspaceId != null) {
            headers.set("X-Workspace-Id", workspaceId);
        }
        return headers;
    }
    private static String problemCode(String body) {
        if (body == null) {
            return null;
        }
        try {
            JsonNode node = new ObjectMapper().readTree(body);
            return node.path("code").asText(null);
        } catch (Exception unparseable) {
            throw new AssertionError("unparseable problem body: " + body, unparseable);
        }
    }
}
