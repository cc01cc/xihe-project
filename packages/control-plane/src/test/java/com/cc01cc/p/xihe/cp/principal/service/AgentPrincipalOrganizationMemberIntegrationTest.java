package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-1658 organization-member contract over real HTTP.
 *
 * <p>The old instance door is gone; ordinary creation through
 * {@code POST /api/v1/agent-principals} is the single create face. {@code origin} distinguishes the
 * builtin system preset from an ordinary member, and {@code created_by_user_id} is provenance (not
 * a second ownership axis).</p>
 */
class AgentPrincipalOrganizationMemberIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ObjectMapper objectMapper;

    private final List<UUID> principalIds = new ArrayList<>();
    private final List<UUID> userIds = new ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (UUID principalId : principalIds) {
                workspaceAgentRepository.deleteAll(
                        workspaceAgentRepository.findByIdPrincipalId(principalId));
                bindingRepository.deleteBySubject(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId);
                grantRepository.deleteBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId);
                principalRepository.findById(principalId).ifPresent(principalRepository::delete);
            }
            for (UUID userId : userIds) {
                grantRepository.deleteBySubjectTypeAndSubjectId("user", userId);
                bindingRepository.deleteBySubject("user", userId);
                auditLogRepository.deleteAll(
                        auditLogRepository.findByUserIdOrderByCreatedAtDesc(userId.toString()));
                userRepository.deleteById(userId);
            }
        });
        principalIds.clear();
        userIds.clear();
    }

    @Test
    void ordinaryCreateIsAnOrganizationMemberAndTheOldInstanceRouteIsGone() throws Exception {
        Actor actor = register("org-member");

        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/agent-principals",
                actor.token(), Map.of("name", "OrgMemberAgent"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        UUID principalId = UUID.fromString((String) created.getBody().get("principalId"));
        principalIds.add(principalId);
        assertEquals("USER", created.getBody().get("origin"));
        assertFalse(created.getBody().containsKey("ownerUserId"));
        assertFalse(created.getBody().containsKey("ownership"));

        AgentPrincipal stored = principalRepository.findById(principalId).orElseThrow();
        assertEquals(actor.userId().toString(), stored.getCreatedByUserId());
        assertEquals(AgentPrincipal.ORIGIN_USER, stored.getOrigin());

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/agent-principals/" + principalId, actor.token(), null);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals("USER", read.getBody().get("origin"));

        ResponseEntity<Map> oldRoute = exchange(HttpMethod.GET,
                "/api/v1/instance/agent-principals", actor.token(), null);
        assertEquals(HttpStatus.NOT_FOUND, oldRoute.getStatusCode(),
                "the retired instance route must not answer: " + oldRoute.getBody());
    }

    @Test
    void aSystemPresetRemainsIdentifiedByOriginNotByAnOwnershipAxis() throws Exception {
        Actor actor = register("org-preset");
        AgentPrincipal preset = TestAgentPrincipals.newPresetGuardPrincipal(actor.userId(),
                "00000000-0000-4000-8000-0000000000a2");
        preset.setName("SystemPresetAgent");
        preset.setCreatedByUserId(actor.userId().toString());
        preset.setTemplateSnapshot(objectMapper.createObjectNode());
        UUID principalId = principalRepository.saveAndFlush(preset).getId();
        principalIds.add(principalId);

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/agent-principals/" + principalId, actor.token(), null);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals("SYSTEM_PRESET", read.getBody().get("origin"));
        assertFalse(read.getBody().containsKey("ownership"));
    }

    @Test
    void aFormerInstanceDoorRowIsOrdinaryAndItsCreatorCanManageIt() throws Exception {
        Actor actor = register("org-former-instance");
        AgentPrincipal ordinary = TestAgentPrincipals.newAgentPrincipal(actor.userId());
        ordinary.setName("FormerInstanceDoorAgent");
        ordinary.setCreatedByUserId(actor.userId().toString());
        ordinary.setTemplateSnapshot(objectMapper.createObjectNode());
        UUID principalId = principalRepository.saveAndFlush(ordinary).getId();
        principalIds.add(principalId);

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/agent-principals/" + principalId, actor.token(), null);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals("USER", read.getBody().get("origin"));

        ResponseEntity<Map> disabled = exchange(HttpMethod.POST,
                "/api/v1/agent-principals/" + principalId + "/disable", actor.token(), null);
        assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(),
                String.valueOf(disabled.getBody()));
        assertNotNull(principalRepository.findById(principalId).orElseThrow().getDisabledAt());
    }

    private Actor register(String label) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String email = label + "-" + suffix + "@test.local";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("password", TestDataFactory.PASSWORD);
        body.put("name", label);
        body.put("username", label.replace("-", "") + suffix);
        ResponseEntity<Map> response = exchange(HttpMethod.POST, "/api/v1/auth/register", null, body);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        User user = userRepository.findByEmail(email).orElseThrow();
        userIds.add(user.getId());
        return new Actor(user.getId(), (String) response.getBody().get("accessToken"));
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }

    private record Actor(UUID userId, String token) {
    }
}
