import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import NetworkProxyView from "../NetworkProxyView.vue";
import type * as apiModule from "../../../composables/api";

/**
 * WUI-006（方案 A）：只读网络代理页。
 *
 * <p>判据钉三件事：</p>
 * ① **只读**：不发 PUT/PATCH/POST（页面没有写入口）；
 * ② **只复用既有读面**：`GET /instance/mcp/runtimes/node/proxy` 与
 *   `GET /provider-connections`（后者经 config store）；
 * ③ **缺口不伪装**：无实例管理员能力时实例代理解析显示受限说明，而不是拿空值冒充直连。
 */

const mocks = vi.hoisted(() => ({
    request: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
    auth: {
        hasInstanceAdminCapability: true,
        ensureSelfPermissions: vi.fn<() => Promise<boolean>>(async () => true),
    },
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: (path: string, options?: RequestInit) => mocks.request(path, options),
    };
});

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        get hasInstanceAdminCapability() {
            return mocks.auth.hasInstanceAdminCapability;
        },
        ensureSelfPermissions: mocks.auth.ensureSelfPermissions,
    }),
}));

const NODE_PROXY_VIEW = {
    source: "instance",
    selection: "proxy:corp",
    proxyKey: "corp",
    protocol: "http",
    host: "proxy.corp.test",
    port: 8080,
    credentialId: null,
    noProxy: [],
    legacyConfig: null,
    environment: "HTTPS_PROXY",
    direct: false,
    instanceDefaultSelection: "proxy:corp",
    approvedProxyKeys: ["corp"],
    allowDirect: true,
    revision: 3,
    configError: null,
};

function connectionRow(id: string, label: string, scope: string, proxySelection: string) {
    return {
        id,
        providerId: "openai",
        label,
        scope,
        connectionKey: label.toLowerCase(),
        apiTypeId: "openai-chat-completions",
        apiTypeVersion: 1,
        operation: "chat",
        hasKey: true,
        manualModels: [],
        enabled: true,
        status: "READY",
        revision: 1,
        modelDiscovery: "auto",
        proxySelection,
    };
}

let wrapper: VueWrapper | null = null;

function stubReadFaces(
    connections = [
        connectionRow("c1", "Corp chat", "INSTANCE", "proxy:corp"),
        connectionRow("c2", "Direct chat", "USER", "direct"),
        connectionRow("c3", "Default chat", "WORKSPACE", "system"),
    ],
) {
    mocks.request.mockImplementation(async (path: string) => {
        if (path === "/instance/mcp/runtimes/node/proxy") return NODE_PROXY_VIEW;
        if (path === "/provider-connections") return { connections };
        throw new Error(`unexpected endpoint: ${path}`);
    });
}

async function mountView() {
    setActivePinia(createPinia());
    wrapper = mount(NetworkProxyView, { global: { plugins: [i18n] } });
    await flushPromises();
    return wrapper;
}

afterEach(() => {
    wrapper?.unmount();
    wrapper = null;
});

beforeEach(() => {
    mocks.auth.hasInstanceAdminCapability = true;
    mocks.auth.ensureSelfPermissions.mockClear();
    mocks.request.mockReset();
});

describe("NetworkProxyView（WUI-006 只读页）", () => {
    it("实例管理员：展示运行时代理解析、环境变量与 Provider 连接的代理现状", async () => {
        stubReadFaces();
        const view = await mountView();

        expect(view.find('[data-testid="settings-network-proxy"]').exists()).toBe(true);
        expect(view.find('[data-testid="settings-network-proxy-system-view"]').exists()).toBe(true);
        expect(view.get('[data-testid="settings-network-proxy-system-source"]').text()).toBe(
            i18n.global.t("settings.downloadProxy.sourceInstance"),
        );
        expect(view.get('[data-testid="settings-network-proxy-system-mode"]').text()).toBe(
            i18n.global.t("settings.proxy.systemRegistry"),
        );
        // 窄栏不能把「生效模式」拆成两行：标签不换行，且两列布局只在 lg 以上启用。
        const modeRow = view.get('[data-testid="settings-network-proxy-system-mode"]');
        expect(modeRow.element.parentElement?.firstElementChild?.className).toContain(
            "whitespace-nowrap",
        );
        expect(view.get('[data-testid="settings-network-proxy-system-view"]').classes()).toContain(
            "lg:grid-cols-2",
        );
        expect(
            view.get('[data-testid="settings-network-proxy-system-view"]').classes(),
        ).not.toContain("sm:grid-cols-2");
        expect(view.get('[data-testid="settings-network-proxy-instance-default"]').text()).toBe(
            i18n.global.t("settings.proxy.selectionRegistry"),
        );
        expect(
            view.get('[data-testid="settings-network-proxy-system-environment"]').text(),
        ).toContain("HTTPS_PROXY");
        expect(view.get('[data-testid="settings-network-proxy-system-endpoint"]').text()).toBe(
            "proxy.corp.test:8080",
        );

        const table = view.get('[data-testid="settings-network-proxy-provider-table"]');
        expect(table.text()).toContain("Corp chat");
        expect(table.text()).toContain("Direct chat");
        expect(table.text()).toContain("Default chat");
        expect(table.text()).toContain(i18n.global.t("settings.proxy.selectionRegistry"));
        expect(table.text()).toContain(i18n.global.t("settings.proxy.selectionDirect"));
        expect(table.text()).toContain(i18n.global.t("settings.proxy.selectionSystem"));
        expect(
            view.get('[data-testid="settings-network-proxy-provider-summary"]').text(),
        ).toContain("2/3");
    });

    it("只读：页面没有任何写方法，且只命中两个既有读端点", async () => {
        stubReadFaces();
        await mountView();

        const writeCalls = mocks.request.mock.calls.filter(([, options]) => {
            const method = options?.method ?? "GET";
            return method !== "GET";
        });
        expect(writeCalls).toEqual([]);
        const paths = mocks.request.mock.calls.map(([path]) => path);
        expect(paths).toEqual(["/instance/mcp/runtimes/node/proxy", "/provider-connections"]);
    });

    it("非实例管理员：实例级解析显示受限说明，Provider 连接现状仍可读", async () => {
        mocks.auth.hasInstanceAdminCapability = false;
        stubReadFaces([connectionRow("c2", "Direct chat", "USER", "direct")]);
        const view = await mountView();

        expect(view.find('[data-testid="settings-network-proxy-system-restricted"]').exists()).toBe(
            true,
        );
        expect(view.find('[data-testid="settings-network-proxy-system-view"]').exists()).toBe(
            false,
        );
        expect(view.get('[data-testid="settings-network-proxy-provider-table"]').text()).toContain(
            "Direct chat",
        );
        expect(mocks.request.mock.calls.map(([path]) => path)).toEqual(["/provider-connections"]);
    });

    it("连接列表为空时给空态，而不是假装有连接或显示加载中", async () => {
        stubReadFaces([]);
        const view = await mountView();

        expect(view.find('[data-testid="settings-network-proxy-provider-empty"]').exists()).toBe(
            true,
        );
        expect(view.find('[data-testid="settings-network-proxy-provider-loading"]').exists()).toBe(
            false,
        );
    });

    it("系统模式且宿主未配置代理：显式说等同直连，不拿空端点冒充已配置", async () => {
        mocks.request.mockImplementation(async (path: string) => {
            if (path === "/instance/mcp/runtimes/node/proxy") {
                return {
                    ...NODE_PROXY_VIEW,
                    source: "environment",
                    selection: "system",
                    proxyKey: null,
                    host: null,
                    port: null,
                    environment: "none",
                    direct: false,
                    instanceDefaultSelection: null,
                };
            }
            if (path === "/provider-connections") return { connections: [] };
            throw new Error(`unexpected endpoint: ${path}`);
        });
        const view = await mountView();

        expect(view.find('[data-testid="settings-network-proxy-system-view"]').exists()).toBe(true);
        expect(view.get('[data-testid="settings-network-proxy-system-mode"]').text()).toBe(
            i18n.global.t("settings.proxy.systemMissing"),
        );
        expect(view.get('[data-testid="settings-network-proxy-instance-default"]').text()).toBe(
            i18n.global.t("settings.proxy.instanceDefaultUnset"),
        );
        expect(view.get('[data-testid="settings-network-proxy-system-environment"]').text()).toBe(
            "none",
        );
        expect(view.get('[data-testid="settings-network-proxy-system-endpoint"]').text()).toBe(
            i18n.global.t("settings.proxy.endpointSystemMissing"),
        );
    });

    it("运行时代理读取失败走本地化错误面，不回显原始负载", async () => {
        mocks.request.mockImplementation(async (path: string) => {
            if (path === "/instance/mcp/runtimes/node/proxy") {
                throw new Error("proxy endpoint exploded");
            }
            if (path === "/provider-connections") return { connections: [] };
            throw new Error(`unexpected endpoint: ${path}`);
        });
        const view = await mountView();

        expect(view.find('[data-testid="settings-network-proxy-system-error"]').exists()).toBe(
            true,
        );
        expect(view.text()).not.toContain("proxy endpoint exploded");
    });
});
