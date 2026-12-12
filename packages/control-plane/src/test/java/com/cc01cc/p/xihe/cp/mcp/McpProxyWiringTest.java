package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpToolAliasRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code McpProxyController} is split into segments; if the constructor only calls
 * {@code bind(...)} (filling this class's fields) and never {@code wire(...)} on each segment,
 * {@code McpProxyInvoke.catalog} / {@code McpProxyApproval.transport} stay null, the first
 * {@code tools/call} throws an NPE, and the faces answer {@code POST /api/v1/mcp} 500 and
 * {@code /api/v1/approvals/pending} 502.
 *
 * <p>This class pins two things: every segment's reference to its collaborators is non-null after
 * construction, and {@code tools/call} answers a structured error (not an NPE) when a downstream is
 * missing. {@code McpProxyTest} is left untouched.
 */
class McpProxyWiringTest {

    private static final String TEST_WS_UUID = "66666666-6666-6666-6666-666666666666";

    private McpProxyController controller;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        var configService = mock(com.cc01cc.p.xihe.cp.config.ConfigService.class);
        var toolTimeoutPolicy = new ToolTimeoutPolicy();
        var stdioServerRepository = mock(McpStdioServerRepository.class);
        var mcpServerRepository = mock(McpServerRepository.class);
        var aliasRepository = mock(McpToolAliasRepository.class);
        var catalogService = new McpProxyCatalogService(
                stdioServerRepository, mcpServerRepository, aliasRepository);
        var toolTimeoutService = new McpToolTimeoutService(mcpServerRepository, configService, toolTimeoutPolicy);

        controller = new McpProxyController(
                mock(RequestRewriter.class),
                mock(PolicyEngine.class),
                mock(AuditLogger.class),
                mock(ApprovalService.class),
                objectMapper,
                mock(SseEmitterManager.class),
                catalogService,
                mock(WorkspaceService.class),
                mock(SessionService.class),
                mock(com.cc01cc.p.xihe.cp.operation.JobStateService.class),
                configService,
                toolTimeoutPolicy,
                new org.springframework.mock.env.MockEnvironment(),
                mock(AgentSpawnExecutionService.class),
                mock(McpInvocationService.class),
                mock(LineageInvocationService.class),
                toolTimeoutService,
                mock(com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService.class),
                mock(com.cc01cc.p.xihe.cp.skill.SkillReadService.class),
                new com.cc01cc.p.xihe.cp.status.BuildVersion(),
                mock(com.cc01cc.p.xihe.cp.chat.DelegationBudgetService.class),
                mock(com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService.class),
                mock(com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient.class),
                mock(com.cc01cc.p.xihe.cp.chat.TeamTaskService.class),
                mock(com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService.class),
                new com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter(
                        mock(com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService.class), false));
        // 立刻拒绝的连接：本类只验证「不再 NPE」，不需要真 Runtime。
        ReflectionTestUtils.setField(controller, "runtimeBaseUrl", "http://127.0.0.1:1");
    }

    @Test
    @DisplayName("构造完成后：六段对协作段的引用全部非 null（catalog / approval / dispatch 至少三段）")
    void constructorWiresEverySegmentCollaborator() throws Exception {
        // 本类字段：constructor 里直接 new 出来的六段
        assertNotNull(controller.invoke, "invoke 段未构造");
        assertNotNull(controller.approval, "approval 段未构造");
        assertNotNull(controller.dispatch, "dispatch 段未构造");
        assertNotNull(controller.catalog, "catalog 段未构造");
        assertNotNull(controller.attempt, "attempt 段未构造");
        assertNotNull(controller.transport, "transport 段未构造");

        // catalog: populateSystemTools depends on transport (the other NPE site)
        assertNotNull(privateField(controller.catalog, "transport"), "McpProxyCatalog.transport 为 null");
        // approval: the 502 site on /api/v1/approvals/pending
        assertNotNull(privateField(controller.approval, "transport"), "McpProxyApproval.transport 为 null");
        // dispatch
        assertNotNull(privateField(controller.dispatch, "transport"), "McpProxyDispatch.transport 为 null");
        assertNotNull(privateField(controller.dispatch, "attempt"), "McpProxyDispatch.attempt 为 null");
        // attempt
        assertNotNull(privateField(controller.attempt, "dispatch"), "McpProxyAttempt.dispatch 为 null");
        // invoke：tools/call 主路径
        assertNotNull(privateField(controller.invoke, "transport"), "McpProxyInvoke.transport 为 null");
        assertNotNull(privateField(controller.invoke, "attempt"), "McpProxyInvoke.attempt 为 null");
        assertNotNull(privateField(controller.invoke, "catalog"), "McpProxyInvoke.catalog 为 null");
        assertNotNull(privateField(controller.invoke, "dispatch"), "McpProxyInvoke.dispatch 为 null");
        assertNotNull(privateField(controller.invoke, "approval"), "McpProxyInvoke.approval 为 null");
        // transport
        assertNotNull(privateField(controller.transport, "attempt"), "McpProxyTransport.attempt 为 null");
        assertNotNull(privateField(controller.transport, "catalog"), "McpProxyTransport.catalog 为 null");
        assertNotNull(privateField(controller.transport, "dispatch"), "McpProxyTransport.dispatch 为 null");
    }

    @Test
    @DisplayName("tools/call 无下游：返回结构化错误，不再抛 NPE")
    void toolsCallWithoutDownstreamReturnsStructuredError() {
        HttpHeaders headers = new HttpHeaders();
        headers.add("Authorization", "Bearer test-token");
        var access = new McpProxyController.AccessContext(TEST_WS_UUID, "user-1", "session-1", true);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"no_such_tool\",\"arguments\":{}}}";

        ResponseEntity<String> response = assertDoesNotThrow(
                () -> controller.handleToolsCall(TEST_WS_UUID, body, headers, "session-1", access),
                "tools/call 在无下游时不得抛 NPE（wire 未接上时的原始症状）");
        assertNotNull(response, "必须产出响应，而不是异常");
        assertTrue(response.getStatusCode().isError() || response.getStatusCode().is2xxSuccessful(),
                "响应必须是终态：结构化错误或 2xx，实际 " + response.getStatusCode());
        if (response.getBody() != null && response.getStatusCode().isError()) {
            // problem+json 用 `code`；JSON-RPC 错误体用 `error`。两者都是「结构化」，
            // 关键是**不是**空 body 也不是异常。
            String bodyText = response.getBody();
            assertTrue(bodyText.contains("\"code\"") || bodyText.contains("\"error\""),
                    "错误体应是结构化 problem JSON，实际：" + bodyText);
        }
    }

    @Test
    @DisplayName("task-1736：web_fetch 目标只从 OutboundUrlPolicy 读取；空配置显式发 none")
    void webFetchTargetsComeOnlyFromOutboundPolicy() {
        var policy = new com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy("", false, "web.example");
        controller.setOutboundUrlPolicy(policy);

        HttpHeaders headers = new HttpHeaders();
        com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyProtocol.applyWebFetchTargetPolicy(
                headers, "web_fetch", controller.webFetchAllowedHosts());

        assertTrue(controller.webFetchAllowedHosts().contains("web.example"));
        org.junit.jupiter.api.Assertions.assertEquals(
                "web.example", headers.getFirst("X-Xihe-Web-Fetch-Allowed-Hosts"));

        var empty = new com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy("", false, "");
        controller.setOutboundUrlPolicy(empty);
        HttpHeaders emptyHeaders = new HttpHeaders();
        com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyProtocol.applyWebFetchTargetPolicy(
                emptyHeaders, "web_fetch", controller.webFetchAllowedHosts());

        org.junit.jupiter.api.Assertions.assertTrue(controller.webFetchAllowedHosts().isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals(
                "none", emptyHeaders.getFirst("X-Xihe-Web-Fetch-Allowed-Hosts"));
    }

    private static Object privateField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException missing) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }
}
