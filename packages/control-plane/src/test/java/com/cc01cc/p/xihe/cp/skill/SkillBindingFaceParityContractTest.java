package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillBindingFaceParityContractTest extends AbstractReusableIntegrationTest {
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;
    @Test
    void bothBindFacesAnswerAPersonalDefinitionWithTheSameBody() throws Exception {
        AuthResponse alice = register("v222-parity@test.com");
        String workspaceId = workspaceFixture.ensureOwnedWorkspace(
                UUID.fromString(alice.getUser().getId())).getId().toString();
        String personalId = importSkill(alice, Map.of("type", "user"));
        String workspaceDefinitionId = importSkill(alice, Map.of(
                "type", "workspace", "workspaceId", workspaceId));
        String principalId = createPrincipal(alice, "parity001");
        Map<String, Object> principalFace = problem(
                principalBind(alice, principalId, personalId, workspaceId));
        Map<String, Object> userFace = problem(userBind(alice, personalId));
        assertEquals(HttpStatus.NOT_FOUND.value(), principalFace.get("status"), String.valueOf(principalFace));
        assertEquals(HttpStatus.NOT_FOUND.value(), userFace.get("status"), String.valueOf(userFace));
        assertEquals("SKILL_NOT_FOUND", principalFace.get("code"));
        assertEquals("SKILL_NOT_FOUND", userFace.get("code"));
        assertSameProblemBodies(principalFace, userFace,
                "a personal definition must be the same answer on both bind faces");
        assertSameProblemBodies(principalFace,
                problem(principalBind(alice, principalId, UUID.randomUUID().toString(), workspaceId)),
                "a missing id must be indistinguishable from a personal definition (principal face)");
        assertSameProblemBodies(userFace,
                problem(userBind(alice, UUID.randomUUID().toString())),
                "a missing id must be indistinguishable from a personal definition (user face)");
        ResponseEntity<String> bound = principalBind(alice, principalId, workspaceDefinitionId,
                workspaceId);
        assertEquals(HttpStatus.CREATED, bound.getStatusCode(), bound.getBody());
    }
    private Map<String, Object> problem(ResponseEntity<String> response) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        java.util.Iterator<Map.Entry<String, JsonNode>> iterator =
                parse(response.getBody()).properties().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, JsonNode> entry = iterator.next();
            fields.put(entry.getKey(), objectMapper.convertValue(entry.getValue(), Object.class));
        }
        return fields;
    }
    private static void assertSameProblemBodies(Map<String, Object> first, Map<String, Object> second,
                                                String message) {
        for (String field : List.of("type", "title", "status", "code", "detail")) {
            assertEquals(first.get(field), second.get(field),
                    message + " — field " + field);
        }
        assertEquals(first.size(), second.size(), "the two bodies must carry the same fields");
    }
    private String importSkill(AuthResponse owner, Map<String, Object> scope) throws Exception {
        Map<String, Object> skill = new LinkedHashMap<>();
        String name = "parity-" + UUID.randomUUID().toString().substring(0, 8);
        skill.put("name", name);
        skill.put("description", "parity fixture");
        skill.put("body", "body");
        skill.put("sourcePath", ".agents/skills/" + name + "/SKILL.md");
        skill.put("attachments", List.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionScope", scope);
        body.put("skills", List.of(skill));
        ResponseEntity<String> imported = post(owner.getAccessToken(), "/api/v1/skills/import", body,
                null);
        assertEquals(HttpStatus.OK, imported.getStatusCode(), imported.getBody());
        return parse(imported.getBody()).path("results").get(0).path("skillId").asText();
    }
    private String createPrincipal(AuthResponse owner, String name) throws Exception {
        ResponseEntity<String> created = post(owner.getAccessToken(), "/api/v1/agent-principals",
                Map.of("name", name), null);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
        return parse(created.getBody()).path("principalId").asText();
    }
    private ResponseEntity<String> principalBind(AuthResponse actor, String principalId, String skillId,
                                                 String workspaceId) {
        return post(actor.getAccessToken(),
                "/api/v1/agent-principals/" + principalId + "/skills?workspaceId=" + workspaceId,
                Map.of("skillId", skillId), null);
    }
    private ResponseEntity<String> userBind(AuthResponse actor, String skillId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("skillId", skillId);
        body.put("subjectType", "user");
        body.put("subjectId", actor.getUser().getId());
        body.put("scopeType", "instance");
        return post(actor.getAccessToken(), "/api/v1/skill-bindings", body, null);
    }
    private AuthResponse register(String email) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "v222"),
                AuthResponse.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(), String.valueOf(response.getBody()));
        return response.getBody();
    }
    private JsonNode parse(String body) throws Exception {
        return objectMapper.readTree(body);
    }
    private ResponseEntity<String> post(String token, String path, Map<String, Object> body,
                                        Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        if (extraHeaders != null) {
            extraHeaders.forEach(headers::set);
        }
        return restClient.exchange(baseUrl + path, HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }
}
