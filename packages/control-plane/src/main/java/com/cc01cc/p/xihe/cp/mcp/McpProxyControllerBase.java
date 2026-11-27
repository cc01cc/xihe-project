package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyApproval;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAttempt;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAuth;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyCatalog;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyInvoke;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyProtocol;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTransport;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;

/**
 * task-1264：{@link McpProxyController} 的委派基类。
 *
 * <p>本类只做一件事：把调用转给 {@code proxy/} 下的分段实现（catalog / invoke /
 * dispatch / attempt / transport / approval / support / auth / protocol）。
 * 放在父类而非 Controller 里，是为了让 Controller 只剩 REST 端点与装配。
 * {@code ReflectionTestUtils.invokeMethod} 沿父类查找，故测试仍能命中；
 * 三个 {@code getDeclaredMethod} 锚点（extractToolName / extractMethod /
 * spawnAgentToolDefinition）必须留在 Controller 本身。</p>
 */
public abstract class McpProxyControllerBase {

    /** 子类提供的只读钩子（父类的委派方法要用到）。 */
    protected abstract String buildVersionOf();

    public abstract long forwardTimeoutS();

    protected McpProxySupport support;
    protected McpProxyAuth auth;
    protected McpProxyProtocol protocol;
    protected McpProxyInvoke invoke;
    protected McpProxyApproval approval;
    protected McpProxyDispatch dispatch;
    protected McpProxyCatalog catalog;
    protected McpProxyAttempt attempt;
    protected McpProxyTransport transport;
    protected AuditLogger audit;
    protected PolicyEngine policy;
    protected ObjectMapper objectMapper;
    protected McpProxyCatalogService catalogService;
    protected McpToolTimeoutService toolTimeoutService;
    protected ToolTimeoutPolicy toolTimeoutPolicy;
    protected AgentSpawnExecutionService agentSpawnExecutionService;
    protected McpInvocationService mcpInvocationService;
    protected LineageInvocationService lineageInvocationService;
    protected Environment environment;

    /** 由子类构造末尾调用一次，绑定分段实现。 */
    protected void bind(McpProxySupport support, McpProxyAuth auth, McpProxyProtocol protocol,
            McpProxyCatalog catalog, McpProxyInvoke invoke, McpProxyDispatch dispatch,
            McpProxyAttempt attempt, McpProxyTransport transport, McpProxyApproval approval,
            AuditLogger audit, PolicyEngine policy, ObjectMapper objectMapper,
            McpProxyCatalogService catalogService, McpToolTimeoutService toolTimeoutService,
            ToolTimeoutPolicy toolTimeoutPolicy, AgentSpawnExecutionService agentSpawnExecutionService,
            McpInvocationService mcpInvocationService,
            LineageInvocationService lineageInvocationService, Environment environment) {
        this.support = support;
        this.auth = auth;
        this.protocol = protocol;
        this.catalog = catalog;
        this.invoke = invoke;
        this.dispatch = dispatch;
        this.attempt = attempt;
        this.transport = transport;
        this.approval = approval;
        this.audit = audit;
        this.policy = policy;
        this.objectMapper = objectMapper;
        this.catalogService = catalogService;
        this.toolTimeoutService = toolTimeoutService;
        this.toolTimeoutPolicy = toolTimeoutPolicy;
        this.agentSpawnExecutionService = agentSpawnExecutionService;
        this.mcpInvocationService = mcpInvocationService;
        this.lineageInvocationService = lineageInvocationService;
        this.environment = environment;
    }
}
