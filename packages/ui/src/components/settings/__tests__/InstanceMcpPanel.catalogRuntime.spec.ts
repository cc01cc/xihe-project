import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { request } from "../../../composables/api";
import {
    listInstanceCredentials,
    listInstanceMcpServers,
} from "../../../services/instanceResources";
import { i18n } from "../../../i18n";
import InstanceMcpPanel from "../InstanceMcpPanel.vue";
import type * as apiModule from "../../../composables/api";
import type * as instanceResourcesModule from "../../../services/instanceResources";

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        isAdmin: true,
        hasInstanceAdminCapability: true,
        isAuthenticated: true,
    }),
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

vi.mock("../../../services/instanceResources", async (importOriginal) => {
    const actual = await importOriginal<typeof instanceResourcesModule>();
    return {
        ...actual,
        listInstanceMcpServers: vi.fn<typeof instanceResourcesModule.listInstanceMcpServers>(),
        listInstanceCredentials: vi.fn<typeof instanceResourcesModule.listInstanceCredentials>(),
    };
});

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>(),
    };
});

const runtime = {
    kind: "node",
    version: "24.22.3",
    platform: "win-x64",
    state: "not_installed",
    installDir: "C:\\Users\\test\\AppData\\Local\\Xihe\\runtimes\\node\\24.22.3",
    executablePath: null,
    sourceKind: "official",
    source: "official",
    downloadBytes: 37_762_649,
    downloadedBytes: 0,
    installedBytes: 0,
    probedVersion: null,
    pathIsolated: true,
    errorCode: "NODE_RUNTIME_MISSING",
    errorDetail: "Node is not installed",
    checkedAt: "2026-12-01T00:00:00Z",
};

const proxyView = {
    source: "instance",
    selection: "proxy:corp-out",
    proxyKey: "corp-out",
    protocol: "http",
    host: "proxy.corp.test",
    port: 8080,
    credentialId: "cred-1",
    noProxy: [".internal"],
    environment: "HTTPS_PROXY",
    direct: false,
    instanceDefaultSelection: "proxy:corp-out",
    approvedProxyKeys: ["corp-out"],
    allowDirect: true,
    revision: 1,
    configError: null,
};

const catalog = {
    version: 1,
    updatedAt: "2026-12-01",
    count: 1,
    entries: [
        {
            id: "playwright",
            name: "Playwright",
            category: "Browser",
            description: "Browser automation",
            transport: "stdio",
            url: null,
            command: "npx",
            args: ["@playwright/mcp@0.0.86"],
            runtime: { kind: "node", minVersion: "20" },
            installSizeBytes: 19_190_362,
            credential: { required: false, kind: "none", fields: [] },
            risk: "medium",
            sideEffect: "browser",
            defaultEnabled: false,
            toolAllowlist: ["browser_navigate"],
            homepage: null,
            license: "Apache-2.0",
            versionLabel: "0.0.86",
            availability: "runtime_required",
            notes: null,
        },
    ],
};

const mockedRequest = vi.mocked(request);
const mockedServers = vi.mocked(listInstanceMcpServers);
const mockedCredentials = vi.mocked(listInstanceCredentials);

beforeEach(() => {
    vi.clearAllMocks();
    mockedServers.mockResolvedValue({ servers: [], count: 0 });
    mockedCredentials.mockResolvedValue({ credentials: [], count: 0 });
    mockedRequest.mockImplementation(async (path: string, options?: RequestInit) => {
        if (path === "/instance/mcp/runtimes/node") return runtime as never;
        if (path === "/instance/mcp/runtimes/node/proxy" && options?.method === "PUT") {
            const body = JSON.parse(String(options.body));
            return {
                ...proxyView,
                selection: body.defaultSelection,
                instanceDefaultSelection: body.defaultSelection,
                approvedProxyKeys: body.approvedProxyKeys,
                allowDirect: body.allowDirect,
            } as never;
        }
        if (path === "/instance/mcp/runtimes/node/proxy") return proxyView as never;
        if (path === "/instance/mcp/runtimes/node/proxy/test") {
            return {
                source: "instance",
                proxyKey: "corp-out",
                endpoint: "proxy.corp.test:8080",
                result: "reachable",
                httpStatus: 200,
                elapsedMs: 5,
                errorCode: null,
            } as never;
        }
        if (path === "/instance/mcp/runtimes/node/proxy/entry") {
            return proxyView as never;
        }
        if (path === "/instance/mcp/catalog") return catalog as never;
        throw new Error(`unexpected request: ${path}`);
    });
});

describe("InstanceMcpPanel catalog runtime wiring", () => {
    it("未装 Node 时只保留运行时卡片一个安装入口，推荐横幅退为状态", async () => {
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const install = wrapper.find('[data-testid="instance-node-runtime-install"]');
        expect(install.exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-runtime-blocker-install"]').exists(),
        ).toBe(false);
        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-runtime-blocker-status"]').exists(),
        ).toBe(true);
        await install.trigger("click");

        expect(wrapper.find('[data-testid="instance-node-runtime-install-dialog"]').exists()).toBe(
            true,
        );
        expect(
            mockedRequest.mock.calls.filter(([path]) =>
                String(path).endsWith("/runtimes/node/install"),
            ),
        ).toHaveLength(0);
        wrapper.unmount();
    });

    it("确认安装会调用真实安装端点并刷新 installed 状态", async () => {
        let runtimeReads = 0;
        mockedRequest.mockImplementation(async (path: string, options?: RequestInit) => {
            if (path === "/instance/mcp/runtimes/node/install" && options?.method === "POST") {
                return { ...runtime, state: "installed", probedVersion: "v24.22.3" } as never;
            }
            if (path === "/instance/mcp/runtimes/node") {
                runtimeReads += 1;
                return runtimeReads === 1
                    ? (runtime as never)
                    : ({ ...runtime, state: "installed", probedVersion: "v24.22.3" } as never);
            }
            if (path === "/instance/mcp/runtimes/node/proxy") return proxyView as never;
            if (path === "/instance/mcp/catalog") return catalog as never;
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        await wrapper.get('[data-testid="instance-node-runtime-install"]').trigger("click");
        await wrapper.get('[data-testid="instance-node-runtime-install-confirm"]').trigger("click");
        await flushPromises();

        expect(
            mockedRequest.mock.calls.some(
                ([path, options]) =>
                    path === "/instance/mcp/runtimes/node/install" && options?.method === "POST",
            ),
        ).toBe(true);
        expect(wrapper.get('[data-testid="instance-node-runtime-state"]').text()).toBe("已安装");
        expect(wrapper.text()).toContain("v24.22.3");
        wrapper.unmount();
    });

    it("安装请求失败时显示可读失败状态并保留诊断详情边界", async () => {
        mockedRequest.mockImplementation(async (path: string, options?: RequestInit) => {
            if (path === "/instance/mcp/runtimes/node/install" && options?.method === "POST") {
                throw new Error("download proxy refused the connection");
            }
            if (path === "/instance/mcp/runtimes/node") return runtime as never;
            if (path === "/instance/mcp/runtimes/node/proxy") return proxyView as never;
            if (path === "/instance/mcp/catalog") return catalog as never;
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        await wrapper.get('[data-testid="instance-node-runtime-install"]').trigger("click");
        await wrapper.get('[data-testid="instance-node-runtime-install-confirm"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="instance-node-runtime-load-error"]').text()).toContain(
            "操作失败",
        );
        expect(wrapper.text()).not.toContain("download proxy refused the connection");
        wrapper.unmount();
    });

    it("本地化运行时状态、来源、PATH 与错误，技术码只进折叠详情", async () => {
        const previousLocale = i18n.global.locale.value;
        i18n.global.locale.value = "zh-Hans";
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const text = wrapper.text();
        expect(wrapper.get('[data-testid="instance-node-runtime-state"]').text()).toBe("未安装");
        expect(text).toContain("官方源");
        expect(text).toContain("PATH 隔离");
        expect(text).toContain("已隔离");
        expect(text).toContain("安装目录");
        expect(text).toContain("下载来源");
        expect(text).toContain("Node.js 尚未安装");
        expect(text).not.toContain("not_installed");
        expect(text).not.toContain("PATH true");
        expect(text).not.toContain("source official");
        expect(text).not.toContain("NODE_RUNTIME_MISSING");
        expect(text).not.toContain("Node is not installed");
        expect(
            wrapper.find('[data-testid="instance-node-runtime-error-detail-body"]').exists(),
        ).toBe(false);

        await wrapper
            .get('[data-testid="instance-node-runtime-error-detail-toggle"]')
            .trigger("click");
        await flushPromises();
        const detail = wrapper.get('[data-testid="instance-node-runtime-error-detail-body"]');
        expect(detail.text()).toContain("NODE_RUNTIME_MISSING");
        expect(detail.text()).toContain("Node is not installed");
        wrapper.unmount();
        i18n.global.locale.value = previousLocale;
    });

    it("英文语言下仍显示英文状态与标签", async () => {
        const previousLocale = i18n.global.locale.value;
        i18n.global.locale.value = "en";
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const text = wrapper.text();
        expect(wrapper.get('[data-testid="instance-node-runtime-state"]').text()).toBe(
            "Not installed",
        );
        expect(text).toContain("Official");
        expect(text).toContain("PATH isolation");
        expect(text).toContain("Node.js is not installed");
        expect(text).not.toContain("未安装");
        wrapper.unmount();
        i18n.global.locale.value = previousLocale;
    });

    it("显示运行时下载代理的生效来源，测试结果不含凭据值", async () => {
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(
            wrapper.find('[data-testid="instance-node-download-proxy-source"]').text(),
        ).toContain("实例配置");
        await wrapper.find('[data-testid="instance-node-download-proxy-test"]').trigger("click");
        await flushPromises();
        const result = wrapper.find('[data-testid="instance-node-download-proxy-test-result"]');
        expect(result.text()).toContain("200");
        expect(wrapper.text()).not.toContain("cred-1");
        wrapper.unmount();
    });

    it("保存代理条目走同一 registry 端点，并提交 host/port/凭据引用", async () => {
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        await wrapper.find('[data-testid="instance-node-download-proxy-key"]').setValue("corp-out");
        await wrapper
            .find('[data-testid="instance-node-download-proxy-url"]')
            .setValue("http://proxy.corp.test:8080");
        await wrapper.find('[data-testid="instance-node-download-proxy-form"]').trigger("submit");
        await flushPromises();

        const call = mockedRequest.mock.calls.find(([path]) =>
            String(path).endsWith("/proxy/entry"),
        );
        expect(call).toBeTruthy();
        const body = JSON.parse(String((call?.[1] as { body?: string } | undefined)?.body));
        expect(body).toMatchObject({
            proxyKey: "corp-out",
            protocol: "http",
            host: "proxy.corp.test",
            port: 8080,
        });
        expect(body.credentialId).toBe("cred-1");
        // The request carries the reference only; the test fixture never contains a plaintext.
        expect(JSON.stringify(body)).not.toContain("proxy-secret");
        wrapper.unmount();
    });

    it("系统与直连切换保留批准边界，系统不要求 URL，直连明确绕过系统代理", async () => {
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const effective = wrapper.get('[data-testid="instance-node-download-proxy-effective"]');
        expect(effective.text()).toContain("自定义代理");
        expect(effective.text()).toContain("实例配置");
        expect(
            wrapper.find('[data-testid="instance-node-download-proxy-mode-system"]').exists(),
        ).toBe(true);
        expect(
            wrapper.find('[data-testid="instance-node-download-proxy-mode-custom"]').exists(),
        ).toBe(true);
        expect(
            wrapper.find('[data-testid="instance-node-download-proxy-mode-direct"]').exists(),
        ).toBe(true);
        expect(wrapper.find('[data-testid="instance-node-download-proxy-form"]').exists()).toBe(
            true,
        );

        await wrapper
            .get('[data-testid="instance-node-download-proxy-mode-system"]')
            .setValue(true);
        await flushPromises();

        let write = mockedRequest.mock.calls.find(
            ([path, options]) =>
                String(path).endsWith("/runtimes/node/proxy") &&
                (options as { method?: string } | undefined)?.method === "PUT",
        );
        expect(write).toBeTruthy();
        expect(
            JSON.parse(String((write?.[1] as { body?: string } | undefined)?.body)),
        ).toMatchObject({
            defaultSelection: "system",
            approvedProxyKeys: ["corp-out"],
            allowDirect: true,
        });
        expect(wrapper.find('[data-testid="instance-node-download-proxy-form"]').exists()).toBe(
            false,
        );
        expect(wrapper.text()).toContain("不需要填写 URL 或凭据");
        expect(
            wrapper.get('[data-testid="instance-node-download-proxy-effective-mode"]').text(),
        ).toBe("跟随系统");
        expect(
            wrapper.get('[data-testid="instance-node-download-proxy-effective-source"]').text(),
        ).toBe("实例配置");
        expect(
            wrapper.get('[data-testid="instance-node-download-proxy-effective-summary"]').text(),
        ).toContain("HTTPS_PROXY");

        mockedRequest.mockClear();
        await wrapper
            .get('[data-testid="instance-node-download-proxy-mode-direct"]')
            .setValue(true);
        await flushPromises();

        write = mockedRequest.mock.calls.find(
            ([path, options]) =>
                String(path).endsWith("/runtimes/node/proxy") &&
                (options as { method?: string } | undefined)?.method === "PUT",
        );
        expect(write).toBeTruthy();
        expect(
            JSON.parse(String((write?.[1] as { body?: string } | undefined)?.body)),
        ).toMatchObject({
            defaultSelection: "direct",
            approvedProxyKeys: ["corp-out"],
            allowDirect: true,
        });
        expect(wrapper.text()).toContain("显式绕过系统代理");
        expect(
            wrapper.get('[data-testid="instance-node-download-proxy-effective-mode"]').text(),
        ).toBe("直连");
        expect(
            wrapper.get('[data-testid="instance-node-download-proxy-effective-summary"]').text(),
        ).toContain("不经过任何代理");
        expect(wrapper.find('[data-testid="instance-node-download-proxy-form"]').exists()).toBe(
            false,
        );
        wrapper.unmount();
    });

    it("系统与直连模式测试已保存的决策，不发送自定义 URL 候选", async () => {
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        await wrapper
            .get('[data-testid="instance-node-download-proxy-mode-system"]')
            .setValue(true);
        await flushPromises();
        mockedRequest.mockClear();

        await wrapper.find('[data-testid="instance-node-download-proxy-test"]').trigger("click");
        await flushPromises();
        let call = mockedRequest.mock.calls.find(([path]) => String(path).endsWith("/proxy/test"));
        expect(call).toBeTruthy();
        expect((call?.[1] as { body?: string } | undefined)?.body).toBeUndefined();

        mockedRequest.mockClear();
        await wrapper
            .get('[data-testid="instance-node-download-proxy-mode-direct"]')
            .setValue(true);
        await flushPromises();
        mockedRequest.mockClear();

        await wrapper.find('[data-testid="instance-node-download-proxy-test"]').trigger("click");
        await flushPromises();
        call = mockedRequest.mock.calls.find(([path]) => String(path).endsWith("/proxy/test"));
        expect(call).toBeTruthy();
        expect((call?.[1] as { body?: string } | undefined)?.body).toBeUndefined();
        wrapper.unmount();
    });
});
