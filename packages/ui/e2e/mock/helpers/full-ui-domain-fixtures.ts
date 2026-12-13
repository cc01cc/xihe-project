/**
 * PLAN-269 全 UI 验收的 provider 目录与设置域路由桩。
 *
 * <p>由 `full-ui-domain.spec.ts` 拆分而来。
 */
import { DEFAULT_MOCK_ALLOW, test } from "./mock-test";
import { type Page } from "@playwright/test";
// `invalid login keeps the form and renders a user-safe error` 故意桩 401 登录（验错误文案），
// 逐条放行登录端点与该行 logger 输出；其它通道不放行。
test.use({
    mockAllow: [
        ...DEFAULT_MOCK_ALLOW,
        String.raw`/auth/login`,
        // 当前 logger 形态：[time] [ERROR] Login failed [INVALID_CREDENTIALS] Invalid credentials undefined {}
        String.raw`Login failed \[INVALID_CREDENTIALS\] Invalid credentials`,
        // MCP 回滚用例故意让 PUT /mcp-settings 失败，只放行这条改面。
        String.raw`/workspaces/[^/]+/mcp-settings$`,
    ],
});

export const providerCatalog = {
    catalogRevision: "mock-revision",
    providers: [
        {
            id: "openai",
            displayName: "OpenAI",
            category: "recommended",
            description: "OpenAI-compatible provider",
            adapter: "openai-compatible",
            defaultBaseUrl: "https://api.openai.com/v1",
            modelDiscovery: "remote-models",
            credential: { type: "api-key", required: true, placeholder: "sk-test" },
            supports: { customBaseUrl: true, streaming: true, tools: true, vision: true },
            supportedApiTypes: [{ apiTypeId: "openai-chat-completions", version: 1 }],
            defaultApiType: { apiTypeId: "openai-chat-completions", version: 1 },
        },
        {
            id: "local",
            displayName: "Local model",
            category: "custom",
            description: "Local manual model",
            adapter: "manual-model",
            modelDiscovery: "manual",
            credential: { type: "none", required: false },
            supports: { customBaseUrl: false, streaming: false },
            supportedApiTypes: [{ apiTypeId: "openai-chat-completions", version: 1 }],
            defaultApiType: { apiTypeId: "openai-chat-completions", version: 1 },
        },
    ],
};

export async function mockSettingsApis(page: Page) {
    await page.route("**/api/v1/events**", (route) =>
        route.fulfill({
            status: 200,
            headers: { "Content-Type": "text/event-stream" },
            body: "retry: 5000\n\n",
        }),
    );
    await page.route("**/api/v1/mcp", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                jsonrpc: "2.0",
                id: 1,
                result: { content: [{ type: "text", text: JSON.stringify({ entries: [] }) }] },
            }),
        }),
    );
    await page.route("**/api/v1/config/**", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                logLevel: "info",
                profile: JSON.stringify({
                    providerId: "openai",
                    connectionKey: "default",
                    model: "gpt-test",
                }),
            }),
        }),
    );
    await page.route("**/api/v1/workspaces/*/mcp-config", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ mcpServers: {} }),
        }),
    );
    await page.route("**/api/v1/workspaces/*/environment", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                workspaceId: "11111111-1111-4111-8111-111111111111",
                status: "ready",
                storageBackend: "host_directory",
                storageRef: "11111111-1111-4111-8111-111111111111",
                executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "spec" },
                runtime: { status: "ready", deviceId: "device-1", lastHeartbeatAt: "now" },
            }),
        }),
    );
    await page.route("**/api/v1/status", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                status: "healthy",
                timestamp: Date.now(),
                services: [
                    { name: "Control Plane", key: "control-plane", status: "up", responseMs: 5 },
                ],
            }),
        }),
    );
    await page.route("**/api/v1/rag/stats", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ documents: [] }),
        }),
    );
    await page.route("**/api/v1/provider-catalog", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(providerCatalog),
        }),
    );
    await page.route("**/api/v1/provider-connections", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ connections: [] }),
        }),
    );
}
