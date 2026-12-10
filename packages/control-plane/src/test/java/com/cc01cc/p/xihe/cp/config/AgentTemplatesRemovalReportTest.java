package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1923: the retired Agent-template document keys are gone, not silently accepted.
 *
 * <p>The old task-207 removal receipt is deliberately retired with the write face: a caller that
 * still sends {@code presets} or {@code templates} must get an explicit 410 and must not have any
 * other key in the same body written. Import drops the retired keys with a warning, and export
 * never re-emits them.</p>
 */
class AgentTemplatesRemovalReportTest extends AbstractReusableIntegrationTest {

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private GrantDefaultService grantDefaultService;
    @Autowired
    private ObjectMapper objectMapper;

    private UUID userId;

    @AfterEach
    void cleanFixtures() {
        if (userId == null) {
            return;
        }
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
        userRepository.deleteById(userId);
        userId = null;
    }

    @Test
    void templateKeysOnTheGenericWriteFaceAreRetiredWith410() {
        String token = writerToken();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        ResponseEntity<Map> templatesOnly = restClient.exchange(
                url("/api/v1/config/user/agent-config"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("templates", "[]"), headers), Map.class);
        assertEquals(HttpStatus.GONE, templatesOnly.getStatusCode(), String.valueOf(templatesOnly.getBody()));
        assertEquals("AGENT_TEMPLATE_CONFIG_RETIRED", templatesOnly.getBody().get("code"));
        assertTrue(String.valueOf(templatesOnly.getBody()).contains("/api/v1/agent-templates"));

        ResponseEntity<Map> presetsOnly = restClient.exchange(
                url("/api/v1/config/user/agent-config"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("presets", "[]"), headers), Map.class);
        assertEquals(HttpStatus.GONE, presetsOnly.getStatusCode(), String.valueOf(presetsOnly.getBody()));
        assertEquals("AGENT_TEMPLATE_CONFIG_RETIRED", presetsOnly.getBody().get("code"));

        ResponseEntity<Map> mixed = restClient.exchange(
                url("/api/v1/config/user/agent-config"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("runMaxTurns", "25", "presets", "[]"), headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, mixed.getStatusCode(), String.valueOf(mixed.getBody()));
        assertEquals("UNKNOWN_CONFIG_KEY", mixed.getBody().get("code"),
                "a mixed body must fail before any key is stored: " + mixed.getBody());
    }

    @Test
    void nonTemplateAgentConfigKeysStillWriteAndReadBack() {
        String token = writerToken();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        ResponseEntity<Map> put = restClient.exchange(
                url("/api/v1/config/user/agent-config"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("runMaxTurns", "25"), headers), Map.class);
        assertEquals(HttpStatus.OK, put.getStatusCode(), String.valueOf(put.getBody()));
        assertEquals("ok", put.getBody().get("status"));
        assertEquals(1, put.getBody().get("keys"));
        assertFalse(put.getBody().containsKey("removedCount"));
        assertFalse(put.getBody().containsKey("removedIds"));

        ResponseEntity<Map> read = restClient.exchange(
                url("/api/v1/config/agent-config?layer=user"), HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals("25", read.getBody().get("runMaxTurns"));
        assertFalse(read.getBody().containsKey("presets"));
        assertFalse(read.getBody().containsKey("templates"));
    }

    @Test
    void importDropsRetiredTemplateKeysAndKeepsNonTemplateKeys() {
        String token = writerToken();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);

        String jsonc = "{\"agent-config\":{\"runMaxTurns\":\"30\",\"presets\":\"[]\",\"templates\":\"[]\"}}";
        ResponseEntity<Map> imported = restClient.exchange(
                url("/api/v1/config/import"), HttpMethod.POST,
                new HttpEntity<>(jsonc, headers), Map.class);
        assertEquals(HttpStatus.OK, imported.getStatusCode(), String.valueOf(imported.getBody()));
        assertEquals(1, imported.getBody().get("imported"));
        assertEquals(2, imported.getBody().get("skipped"));
        assertTrue(String.valueOf(imported.getBody().get("warnings"))
                .contains("retired Agent-template key"));

        ResponseEntity<Map> read = restClient.exchange(
                url("/api/v1/config/agent-config?layer=instance"), HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals("30", read.getBody().get("runMaxTurns"));
        assertFalse(read.getBody().containsKey("presets"));
        assertFalse(read.getBody().containsKey("templates"));
    }

    private String writerToken() {
        User user = userRepository.saveAndFlush(new User(
                "task207-" + UUID.randomUUID() + "@test.com", "hash", "Template removal writer"));
        userId = user.getId();
        grantDefaultService.ensureUserDefault(user);
        addGrant(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT);
        addGrant(ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT);
        addGrant(ToolFaceRegistry.ACTION_CREATE_TEMPLATE);
        return TestDataFactory.createGlobalToken(userId.toString(),
                "task207-" + userId + "@test.com", "USER", 0);
    }

    private void addGrant(String actionClass) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setGranterType(GrantPrincipalPathResolver.USER);
        grant.setGranterId(userId);
        grant.setSubjectType(GrantPrincipalPathResolver.USER);
        grant.setSubjectId(userId);
        grant.setSource("assigned");
        grant.setReadState("read");
        ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", actionClass);
        atom.put("resource", "*");
        ArrayNode permissions = objectMapper.createArrayNode();
        permissions.add(atom);
        grant.setPermissions(permissions);
        grantRepository.saveAndFlush(grant);
    }

}
