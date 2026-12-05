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
});
