package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentDelegatorGrantIntegrationTest extends AbstractReusableIntegrationTest {
    private static final String SPAWN_AGENT = ToolFaceRegistry.ACTION_SPAWN_AGENT;
    private static final String SPAWN_ATOM_JSON = """
            [{"actionClass":"SPAWN_AGENT","resource":"*"}]""";
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private PresetGrantMaterializer roleGrantMaterializer;
    @Autowired private GrantPresetBindingRepository roleBindings;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository sessionParticipantRepository;
    @Autowired private ProviderConnectionRepository providerConnections;
    private String ownerToken;
    private String ownerId;
    private String workspaceId;
    private ProviderConnection connection;
    @BeforeEach
    void fixture() {
        AuthResponse owner = register("p25-delegator");
        ownerToken = owner.getAccessToken();
        ownerId = owner.getUser().getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("P25 delegator ws", ownerId).getId().toString();
        connection = ChatBindingTestSupport.ensureChatConnection(providerConnections, "USER", ownerId,
                "p25-" + UUID.randomUUID().toString().substring(0, 8));
        roleBindings.save(new GrantPresetBinding(SystemGrantPresetCatalog.SUPER_ADMIN_ID,
                GrantPrincipalPathResolver.USER, UUID.fromString(ownerId), AccessScope.INSTANCE, null,
                UUID.fromString(ownerId)));
        roleGrantMaterializer.materializeSubject(GrantPrincipalPathResolver.USER,
                UUID.fromString(ownerId), UUID.fromString(ownerId), null);
    }
    @Test
    void bindingTheDelegatorRoleLetsAnAgentSessionCarrySpawnAgent() {
        String principalId = createAgent("DelegatorAgent",
                List.of(SystemGrantPresetCatalog.AGENT_DELEGATOR_ID));
        bindAgentToWorkspace(principalId, SPAWN_ATOM_JSON);
        String sessionId = createSession(principalId);
        String snapshot = sessionSnapshot(sessionId);
        assertTrue(snapshot.contains(SPAWN_AGENT),
                "会话快照必须含 SPAWN_AGENT，否则 spawn 的授权交集恒 deny: " + snapshot);
        assertTrue(agentPrincipalService.resolveCapFor(principalId, workspaceId).toString()
                        .contains(SPAWN_AGENT),
                "live cap 也必须含该原子（角色绑定 → 物化 grants → 求值）");
    }
    @Test
    void grantIsEffectiveImmediatelyIncludingExistingSessions() {
        String principalId = createAgent("LateDelegator", List.of());
        bindAgentToWorkspace(principalId, "[]");
        String existingSessionId = createSession(principalId);
        assertFalse(sessionSnapshot(existingSessionId).contains(SPAWN_AGENT),
                "基线：未授予委派角色时不应含 SPAWN_AGENT");
        grantDelegatorRole(principalId);
        bindAgentToWorkspace(principalId, SPAWN_ATOM_JSON);
        assertTrue(agentPrincipalService.resolveCapFor(principalId, workspaceId).toString()
                .contains(SPAWN_AGENT), "授予 + cap 之后的 live cap 应立即可见");
        assertTrue(sessionSnapshot(existingSessionId).contains(SPAWN_AGENT),
                "已存在会话的授权面跟随 live cap（V193 删除快照列后的新语义）");
        assertTrue(sessionSnapshot(createSession(principalId)).contains(SPAWN_AGENT),
                "授予之后创建的会话必须带上 SPAWN_AGENT");
    }
    @Test
    void superAdminRoleStillCannotBeBoundToAnAgentPrincipal() {
        ResponseEntity<Map> response = exchange(HttpMethod.POST, "/api/v1/agent-principals",
                """
                {"name":"AdminIshAgent","presetIds":["%s"]}"""
                        .formatted(SystemGrantPresetCatalog.SUPER_ADMIN_ID));
        assertEquals(HttpStatus.FORBIDDEN.value(), response.getStatusCode().value(),
                "实例管理角色对 agent 主体仍然禁绑（2026-11-04 裁定）: " + response.getBody());
        assertNotNull(response.getBody());
        assertEquals("ROLE_NOT_GRANTABLE", String.valueOf(response.getBody().get("code")));
    }
    private AuthResponse register(String label) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(label + "-" + UUID.randomUUID() + "@test.com",
                        TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(HttpStatus.CREATED.value(), response.getStatusCode().value());
        assertNotNull(response.getBody());
        return response.getBody();
    }
    private String createAgent(String name, List<UUID> roleIds) {
        String ids = roleIds.stream().map(id -> "\"" + id + "\"")
                .reduce((left, right) -> left + "," + right).orElse("");
        ResponseEntity<Map> response = exchange(HttpMethod.POST, "/api/v1/agent-principals",
                """
                {"name":"%s","presetIds":[%s]}""".formatted(name, ids));
        assertEquals(HttpStatus.CREATED.value(), response.getStatusCode().value(),
                "agent principal 创建失败: " + response.getBody());
        return String.valueOf(response.getBody().get("principalId"));
    }
    private void grantDelegatorRole(String principalId) {
        roleBindings.save(new GrantPresetBinding(SystemGrantPresetCatalog.AGENT_DELEGATOR_ID,
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, UUID.fromString(principalId),
                AccessScope.WORKSPACE, UUID.fromString(workspaceId), UUID.fromString(ownerId)));
        roleGrantMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                UUID.fromString(principalId), UUID.fromString(ownerId), workspaceId);
    }
    private void bindAgentToWorkspace(String principalId, String capJson) {
        ResponseEntity<Map> response = exchange(HttpMethod.PUT,
                "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId,
                """
                {"permissions":%s}""".formatted(capJson));
        assertEquals(HttpStatus.OK.value(), response.getStatusCode().value(),
                "绑定 agent 到工作区失败: " + response.getBody());
    }
    private String createSession(String principalId) {
        ResponseEntity<Map> response = exchange(HttpMethod.POST, "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s","modelProvider":"%s","modelName":"gpt-test",
                 "providerConnectionId":"%s"}"""
                        .formatted(principalId, connection.getProviderId(), connection.getId()));
        assertEquals(HttpStatus.CREATED.value(), response.getStatusCode().value(),
                "建会话失败: " + response.getBody());
        return String.valueOf(response.getBody().get("id"));
    }
    private String sessionSnapshot(String sessionId) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        UUID principal = sessionParticipantRepository.defaultToPrincipalId(session.getId()).orElse(null);
        if (principal == null) {
            return "[]";
        }
        return String.valueOf(agentPrincipalService.resolveCapFor(principal,
                UUID.fromString(session.getWorkspaceId())));
    }
    private ResponseEntity<Map> exchange(HttpMethod method, String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId);
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
}
