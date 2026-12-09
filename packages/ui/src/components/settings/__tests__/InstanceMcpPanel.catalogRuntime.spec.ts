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
    legacyConfig: null,
    environment: null,
    direct: false,
    instanceDefaultSelection: "proxy:corp-out",
    approvedProxyKeys: ["corp-out"],
    allowDirect: false,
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
    mockedRequest.mockImplementation(async (path: string) => {
        if (path === "/instance/mcp/runtimes/node") return runtime as never;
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

    it("提供系统/自定义/直连三档，并在选择系统或直连时写实例策略", async () => {
        const wrapper = mount(InstanceMcpPanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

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
            approvedProxyKeys: [],
            allowDirect: true,
        });
        expect(wrapper.find('[data-testid="instance-node-download-proxy-form"]').exists()).toBe(
            false,
        );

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
            approvedProxyKeys: [],
            allowDirect: true,
        });
        wrapper.unmount();
    });
});
