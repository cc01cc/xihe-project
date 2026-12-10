package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * task-1412：{@code POST /api/v1/sessions/{id}/bind-defaults} 在「没有 PRIMARY 参与者」的会话上
 * 必须答 400，不得答 500。
 *
 * <p>背景（卡面 F1–F3）：{@code SessionProviderDefaults.resolve} 过去只判 {@code workspaceId == null}，
 * 于是「有 workspace、无 agent 主体」的组合把 null 送进 {@code defaultModel} → {@code requireActivePrincipal}
 * → JPA {@code findById(null)}；Spring Data 的断言异常不是 {@code CpApiException}，控制器接不住，
 * 最终由兜底 handler 变成 500 {@code INTERNAL_ERROR}。而该端点是裸会话唯一的自救路径，UI 的
 * {@code ensureProviderBinding} 也把未知码一律当 {@code onBlocked}/{@code BIND_FAILED}，所以 500
 * 等于「发不出去、也看不到真正原因」。</p>
 *
 * <p>本类钉两件事：① 402/无 PRIMARY 形态的响应码落在
 * {@code 200 / 400 PROVIDER_REQUIRED / 400 PROVIDER_CONNECTION_AMBIGUOUS / 409 LLM_PROFILE_CONFLICT}
 * 四者之内，且**明确不是 5xx**（反证锚点：把 resolve 的 principal 守卫删回旧三元，本类首例立刻变红）；
 * ② 修好之后链确实继续向下走 —— 有唯一可用连接时补绑成功 200，profile 不可解析时答 409，
 * 而不是被提前压成 400。</p>
 *
 * <p>为何在 PostgreSQL 真库跑：500 的来源是 Spring Data 仓储代理的 id 断言，只有真实 JPA 链路
 * （{@code AbstractIntegrationTest} 的 PG 容器 + 迁移模板库）才能原样复现；Mock 掉仓储会把 500
 * 一起 mock 掉，反证就红不了。与同目录 {@code SessionPrimaryParticipantTest} 同一基座。</p>
 */
class SessionBindDefaultsTest extends AbstractIntegrationTest {

    private static final String FIXTURE_PROVIDER = "custom-openai-compatible";

    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private SessionService sessionService;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ProviderConnectionRepository providerConnections;
    @Autowired private ConfigService configService;
    @Autowired private ObjectMapper json;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * 要求 1/3 的机器可复跑反证：principal 缺失时 {@code resolve} 一行都不能碰 agent 默认模型，
     * 并且必须直接进 profile 链。把上面 {@code resolve} 的 principal 守卫删回旧三元，本用例立刻红
     * （{@code defaultModel} 被调用 ⇒ {@code verifyNoInteractions} 失败）。空白字符串同罪。
     */
    @Test
    void resolveNeverAsksForAnAgentDefaultWithoutAPrincipal() {
        AgentPrincipalService principalService = mock(AgentPrincipalService.class);
        ConfigService configs = mock(ConfigService.class);
        when(configs.resolveLlmProfile(any(), any())).thenReturn(null);
        SessionProviderDefaults defaults = new SessionProviderDefaults(principalService, configs);

        CpApiException missing = assertThrows(CpApiException.class,
                () -> defaults.resolve(fixtureUserId(), fixtureWorkspaceId(), null));
        assertEquals("PROVIDER_REQUIRED", missing.getCode(),
                "an absent principal means no agent default; the profile chain is the remaining source");
        assertEquals(400, missing.getStatus().value());

        CpApiException blank = assertThrows(CpApiException.class,
                () -> defaults.resolve(fixtureUserId(), fixtureWorkspaceId(), "   "));
        assertEquals("PROVIDER_REQUIRED", blank.getCode());

        verifyNoInteractions(principalService);
    }

    /**
     * 反证锚点（卡面要求 4）：无 PRIMARY + 无 agent 默认 + 无 profile + 无可用连接。
     * 旧实现在此走 {@code defaultModel(null, ws)} → 500 {@code INTERNAL_ERROR}；
     * 修复后必须 400 {@code PROVIDER_REQUIRED}。
     */
    @Test
    void bindDefaultsWithoutPrimaryAnswersProviderRequiredInsteadOfFiveHundred() throws Exception {
        Fixture fixture = fixture("bind-1412-bare");
        String sessionId = bareSession(fixture, "bare session without primary");

        Reply reply = bindDefaults(fixture, sessionId);

        assertEquals(400, reply.status(), "no PRIMARY must be a readable 400: " + reply.body());
        assertEquals("PROVIDER_REQUIRED", reply.body().path("code").asText(),
                "the code the UI maps to the provider guide: " + reply.body());
        assertNotEquals("INTERNAL_ERROR", reply.body().path("code").asText(),
                "the 500 regression this card fixes: " + reply.body());
        Session stored = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        assertNull(stored.getModelProvider(), "a refused bind writes nothing");
        assertNull(stored.getProviderConnectionId(), "a refused bind writes nothing");
    }

    /**
     * 要求 5 的 CP 侧契约：UI 的 {@code ensureProviderBinding} 只在码已知时才走引导弹窗，
     * 未知码一律 {@code onBlocked}/{@code BIND_FAILED}。所以这里钉住「无 PRIMARY 时 CP 给出的码
     * 恰好是 {@code PROVIDER_REQUIRED}」——它就是 UI 映射到 {@code onGuide("provider_required")} 的那一个，
     * 500（无 problem code 或 {@code INTERNAL_ERROR}）才会落进 {@code BIND_FAILED}。
     */
    @Test
    void bindDefaultsWithoutPrimaryNeverReturnsAnUnmappedProblemCode() throws Exception {
        Fixture fixture = fixture("bind-1412-mapped");
        String sessionId = bareSession(fixture, "bare session, code mapping");

        Reply reply = bindDefaults(fixture, sessionId);

        assertNotEquals(500, reply.status(), "5xx is never an answer here: " + reply.body());
        String code = reply.body().path("code").asText();
        assertNotNull(code, "a problem document must carry a code: " + reply.body());
        assertTrue(isUiMapped(code), "unmapped code lands on BIND_FAILED: " + code);
    }

    /** 「无 profile」组合：无 PRIMARY 时就该直接落到 profile 链并给出可读的 400。 */
    @Test
    void bindDefaultsWithoutPrimaryAndWithoutProfileIsProviderRequired() throws Exception {
        Fixture fixture = fixture("bind-1412-no-profile");
        String sessionId = bareSession(fixture, "bare session, no profile");

        Reply reply = bindDefaults(fixture, sessionId);

        assertEquals(400, reply.status(), String.valueOf(reply.body()));
        assertEquals("PROVIDER_REQUIRED", reply.body().path("code").asText(), String.valueOf(reply.body()));
    }

    /**
     * 「无可用连接」组合（profile 存在但解析不到连接）：必须是 409 {@code LLM_PROFILE_CONFLICT}
     * —— 配置错 ≠ 没配置，不能被压平成 400，更不能是 500。
     *
     * <p>这不只是构造题：F4 的实盘就是「profile 存在、两条连接 status=UNVERIFIED」⇒ 解析不到可用连接。
     * 这里按同一形态做 —— 先建 READY 连接并通过校验写入 profile，再把连接翻成 UNVERIFIED，
     * 让 resolveLlmProfile 真的走 strict 解析失败分支（{@code putLayer} 对悬挂 connectionKey
     * 是写时拒绝的，所以只能在写成功之后再让连接失效）。</p>
     */
    @Test
    void bindDefaultsWithoutPrimaryKeepsProfileConflictReadable() throws Exception {
        Fixture fixture = fixture("bind-1412-conflict");
        String sessionId = bareSession(fixture, "bare session, dangling profile");
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", fixture.ownerId(), "bind-1412-unverified-" + UUID.randomUUID());
        configService.putLayer("user", "model-config",
                Map.of("profile", "{\"providerId\":\"" + connection.getProviderId()
                        + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                        + "\",\"model\":\"wire-model\"}"),
                "test", UUID.fromString(fixture.ownerId()), null);
        connection.setStatus(ProviderConnection.STATUS_UNVERIFIED);
        providerConnections.saveAndFlush(connection);

        Reply reply = bindDefaults(fixture, sessionId);

        assertEquals(409, reply.status(), String.valueOf(reply.body()));
        assertEquals("LLM_PROFILE_CONFLICT", reply.body().path("code").asText(), String.valueOf(reply.body()));
    }

    /**
     * 正向对照：同样的裸会话一旦有正确的 profile + 唯一可用连接，就必须真的补绑成功（200），
     * 证明跳过 agent 默认之后链是接着走的，而不是被一律拒绝。
     */
    @Test
    void bindDefaultsWithoutPrimaryStillBindsWhenTheProfileResolves() throws Exception {
        Fixture fixture = fixture("bind-1412-profile-ok");
        String sessionId = bareSession(fixture, "bare session, good profile");
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", fixture.ownerId(), "bind-1412-" + UUID.randomUUID());
        configService.putLayer("user", "model-config",
                Map.of("profile", "{\"providerId\":\"" + connection.getProviderId()
                        + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                        + "\",\"model\":\"wire-model\"}"),
                "test", UUID.fromString(fixture.ownerId()), null);

        Reply reply = bindDefaults(fixture, sessionId);

        assertEquals(200, reply.status(), String.valueOf(reply.body()));
        assertEquals(connection.getId().toString(), reply.body().path("providerConnectionId").asText(),
                "the profile's connection is persisted: " + reply.body());
        Session stored = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        assertEquals(connection.getId().toString(), stored.getProviderConnectionId());
        assertEquals("wire-model", stored.getModelName());
        assertNotNull(stored.getContextTemplateId(), "the template triple is filled by the same call");
    }

    /** 有 PRIMARY、有 agent 默认模型、但一条可用连接都没有：400 {@code PROVIDER_REQUIRED}，不是 500。 */
    @Test
    void bindDefaultsWithAgentDefaultButNoConnectionIsProviderRequired() throws Exception {
        Fixture fixture = fixture("bind-1412-agent-noconn");
        String principalId = createAgentPrincipal(fixture, "BindAgentNoConn");
        String sessionId = sessionWithPrimary(fixture, principalId, "agent default, no connection");

        Reply reply = bindDefaults(fixture, sessionId);

        assertEquals(400, reply.status(), String.valueOf(reply.body()));
        assertEquals("PROVIDER_REQUIRED", reply.body().path("code").asText(), String.valueOf(reply.body()));
    }

    /** 有 agent 默认模型、两条候选连接：400 {@code PROVIDER_CONNECTION_AMBIGUOUS}（同样不是 500）。 */
    @Test
    void bindDefaultsWithTwoUsableConnectionsIsAmbiguous() throws Exception {
        Fixture fixture = fixture("bind-1412-ambiguous");
        String principalId = createAgentPrincipal(fixture, "BindAgentAmbiguous");
        String sessionId = sessionWithPrimary(fixture, principalId, "agent default, two connections");
        ChatBindingTestSupport.ensureChatConnection(providerConnections, "USER", fixture.ownerId(),
                "bind-1412-a-" + UUID.randomUUID());
        ChatBindingTestSupport.ensureChatConnection(providerConnections, "USER", fixture.ownerId(),
                "bind-1412-b-" + UUID.randomUUID());

        Reply reply = bindDefaults(fixture, sessionId);

        assertEquals(400, reply.status(), String.valueOf(reply.body()));
        assertEquals("PROVIDER_CONNECTION_AMBIGUOUS", reply.body().path("code").asText(),
                String.valueOf(reply.body()));
    }

    // --- fixtures ---------------------------------------------------------------------------

    private record Fixture(AuthResponse owner, String ownerId, String workspaceId) {
        String token() {
            return owner.getAccessToken();
        }
    }

    /**
     * The F1 shape: a workspace-bound Session with no PRIMARY participant and every binding column
     * NULL. {@code createWithId} is the placeholder path (no agent id => no PRIMARY is seeded), which
     * is exactly what {@code SessionPrimaryParticipantTest#aPrincipalNullPlaceholderGetsNoPrimary}
     * documents as deliberate, not dirty data.
     */
    private String bareSession(Fixture fixture, String title) {
        String sessionId = UUID.randomUUID().toString();
        Session created = sessionService.createWithId(sessionId, fixture.ownerId(), fixture.workspaceId(),
                title, null, null);
        assertNull(created.getProviderConnectionId(), "fixture must start unbound");
        return sessionId;
    }

    private String sessionWithPrimary(Fixture fixture, String principalId, String title) {
        String sessionId = bareSession(fixture, title);
        bindPrimaryParticipant(sessionId, principalId);
        return sessionId;
    }

    /** A user-owned agent principal whose default model names the fixture provider. */
    private String createAgentPrincipal(Fixture fixture, String name) throws Exception {
        Reply created = send(fixture, "POST", "/api/v1/agent-principals",
                """
                {"name":"%s","defaultModelProvider":"%s","defaultModelName":"wire-model"}"""
                        .formatted(name, FIXTURE_PROVIDER));
        assertNotNull(created.body(), created.body().toString());
        String principalId = created.body().path("principalId").asText();
        assertFalse(principalId.isBlank(), "principal create failed: " + created.body());
        // defaultModel() requires an ACTIVE workspace binding (D-49), so bind it with an empty cap:
        // the session only needs the binding, not any capability atom.
        assertEquals(200, send(fixture, "PUT",
                "/api/v1/workspaces/" + fixture.workspaceId() + "/agents/" + principalId,
                """
                {"permissions":[]}""").status());
        return principalId;
    }

    private Fixture fixture(String label) throws Exception {
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        AuthResponse owner = response.getBody();
        assertNotNull(owner);
        String ownerId = owner.getUser().getId();
        String workspaceId = workspaceFixture.createOwnedWorkspace(label + " ws", ownerId).getId().toString();
        return new Fixture(owner, ownerId, workspaceId);
    }

    private Reply bindDefaults(Fixture fixture, String sessionId) throws Exception {
        return send(fixture, "POST", "/api/v1/sessions/" + sessionId + "/bind-defaults", null);
    }

    private Reply send(Fixture fixture, String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(path)))
                .header("Authorization", "Bearer " + fixture.token())
                .header("Content-Type", "application/json")
                .header("X-Workspace-Id", fixture.workspaceId())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), json.readTree(
                response.body() == null || response.body().isBlank() ? "{}" : response.body()));
    }

    /**
     * The codes {@code ensureProviderBinding} routes to the guide dialog (never to {@code BIND_FAILED}).
     * Keep this list aligned with {@code packages/ui/.../ensureProviderBinding.ts}.
     */
    private static boolean isUiMapped(String code) {
        return "PROVIDER_REQUIRED".equals(code)
                || "PROVIDER_CONNECTION_AMBIGUOUS".equals(code)
                || "LLM_PROFILE_CONFLICT".equals(code);
    }

    private record Reply(int status, JsonNode body) {
    }

    private static String fixtureUserId() {
        return "11111111-1111-4111-8111-111111111111";
    }

    private static String fixtureWorkspaceId() {
        return "22222222-2222-4222-8222-222222222222";
    }
}
