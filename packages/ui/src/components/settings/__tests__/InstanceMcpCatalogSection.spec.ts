import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { request } from "../../../composables/api";
import { i18n } from "../../../i18n";
import InstanceMcpCatalogSection from "../InstanceMcpCatalogSection.vue";
import type * as apiModule from "../../../composables/api";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>(),
    };
});

const mockedRequest = vi.mocked(request);

const runtimeEntry = {
    id: "playwright",
    name: "Playwright",
    category: "Browser",
    description: "Browser automation",
    transport: "stdio",
    url: null,
    command: "npx",
    args: ["@playwright/mcp@0.0.86"],
    runtime: { kind: "node", minVersion: "20" },
    browser: { kind: "system", channel: "chrome", download: false },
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
};

const remoteEntry = {
    ...runtimeEntry,
    id: "context7",
    name: "Context7",
    category: "Docs",
    description: "Versioned documentation lookup",
    transport: "http",
    url: "https://mcp.context7.com/mcp",
    command: null,
    args: null,
    runtime: null,
    browser: null,
    installSizeBytes: null,
    toolAllowlist: ["resolve-library-id"],
    versionLabel: "remote",
    availability: "ready",
};

function mountSection(
    props: {
        runtimeInstalled?: boolean;
        runtimeVersion?: string | null;
        runtimeInstalledBytes?: number;
        runtimeBusy?: boolean;
        runtimeInstallAction?: boolean;
        compact?: boolean;
    } = {},
) {
    return mount(InstanceMcpCatalogSection, {
        props: { servers: [], runtimeInstallAction: true, ...props },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    mockedRequest.mockImplementation(async (path, options) => {
        if (path === "/instance/mcp/catalog") {
            return {
                version: 1,
                updatedAt: "2026-12-01",
                entries: [runtimeEntry, remoteEntry],
                count: 2,
            } as never;
        }
        if (String(path).endsWith("/add")) {
            const body = JSON.parse(String(options?.body ?? "{}")) as { enabled?: boolean };
            return {
                server: { enabled: body.enabled === true },
                credentialRequired: false,
            } as never;
        }
        throw new Error(`unexpected request: ${path}`);
    });
});

describe("InstanceMcpCatalogSection", () => {
    it("紧凑模式将条目放进独立滚动区，标题与刷新入口保持固定", async () => {
        const wrapper = mountSection({ compact: true });
        await flushPromises();

        const catalog = wrapper.get('[data-testid="instance-mcp-catalog"]');
        const title = catalog.get("h3");
        const refresh = catalog.get('[data-testid="instance-mcp-catalog-refresh"]');
        const heading = catalog.get('[data-testid="instance-mcp-catalog-heading"]');

        expect(catalog.classes()).toEqual(
            expect.arrayContaining(["min-h-0", "flex-1", "overflow-y-auto"]),
        );
        expect(heading.classes()).toEqual(expect.arrayContaining(["sticky", "top-0"]));
        expect(heading.element.contains(title.element)).toBe(true);
        expect(heading.element.contains(refresh.element)).toBe(true);
        wrapper.unmount();
    });

    it("紧凑模式按分类分组，并折叠非运行时组避免文字墙", async () => {
        mockedRequest.mockImplementation(async (path) => {
            if (path === "/instance/mcp/catalog") {
                return {
                    version: 1,
                    updatedAt: "2026-12-01",
                    entries: [
                        runtimeEntry,
                        remoteEntry,
                        { ...remoteEntry, id: "github", name: "GitHub", category: "Code" },
                    ],
                    count: 3,
                } as never;
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mountSection({ runtimeInstalled: false, compact: true });
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-catalog-group-Browser"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="instance-mcp-catalog-group-Docs"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="instance-mcp-catalog-group-Code"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="instance-mcp-catalog-entry-playwright"]').exists()).toBe(
            true,
        );
        const docsToggle = wrapper.get('[data-testid="instance-mcp-catalog-group-toggle-Docs"]');
        expect(docsToggle.attributes("aria-expanded")).toBe("false");
        expect(wrapper.find('[data-testid="instance-mcp-catalog-entry-context7"]').exists()).toBe(
            false,
        );

        await docsToggle.trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="instance-mcp-catalog-entry-context7"]').exists()).toBe(
            true,
        );
        wrapper.unmount();
    });

    it("非紧凑模式保留分组标题但全部展开，避免设置页多一次点击", async () => {
        mockedRequest.mockImplementation(async (path) => {
            if (path === "/instance/mcp/catalog") {
                return {
                    version: 1,
                    updatedAt: "2026-12-01",
                    entries: [runtimeEntry, remoteEntry],
                    count: 2,
                } as never;
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mountSection({ runtimeInstalled: false });
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-catalog-entry-context7"]').exists()).toBe(
            true,
        );
        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-group-toggle-Docs"]').exists(),
        ).toBe(false);
        wrapper.unmount();
    });

    it("runtime 未安装时集中为一个阻断横幅，卡片不再各放安装主按钮", async () => {
        const wrapper = mountSection({ runtimeInstalled: false });
        await flushPromises();

        const blocker = wrapper.get('[data-testid="instance-mcp-catalog-runtime-blocker"]');
        expect(blocker.text()).toContain(i18n.global.t("settings.mcpCatalog.runtime"));
        expect(blocker.text()).toContain(i18n.global.t("settings.mcpCatalog.runtimeBlockerHint"));
        expect(blocker.text()).not.toContain(i18n.global.t("settings.mcpCatalog.subtitle"));
        expect(
            wrapper.findAll('[data-testid="instance-mcp-catalog-runtime-blocker-install"]'),
        ).toHaveLength(1);
        expect(
            wrapper.findAll('[data-testid="instance-mcp-catalog-runtime-blocker"]'),
        ).toHaveLength(1);
        expect(
            wrapper.findAll('[data-testid^="instance-mcp-catalog-install-runtime-"]'),
        ).toHaveLength(1);
        expect(wrapper.find('[data-testid="instance-mcp-catalog-add-playwright"]').exists()).toBe(
            false,
        );
        expect(wrapper.text()).toContain("Chrome (system)");

        // The recommendation catalog remains browsable while the runtime is blocked.
        expect(wrapper.find('[data-testid="instance-mcp-catalog-entry-context7"]').exists()).toBe(
            true,
        );

        await blocker
            .get('[data-testid="instance-mcp-catalog-runtime-blocker-install"]')
            .trigger("click");
        expect(wrapper.emitted("installRuntime")).toHaveLength(1);
        expect(wrapper.emitted("installRuntime")?.[0]).toEqual(["playwright", false]);
        expect(mockedRequest).toHaveBeenCalledTimes(1);
        expect(mockedRequest).toHaveBeenCalledWith("/instance/mcp/catalog");
        wrapper.unmount();
    });

    it("runtime 未安装时条目级安装入口携带条目的默认启用值", async () => {
        const wrapper = mountSection({ runtimeInstalled: false });
        await flushPromises();

        await wrapper
            .get('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");

        expect(wrapper.emitted("installRuntime")?.[0]).toEqual(["playwright", false]);
        wrapper.unmount();
    });

    it("runtime 已安装后恢复普通添加入口，并显示版本与磁盘读数", async () => {
        const wrapper = mountSection({
            runtimeInstalled: true,
            runtimeVersion: "v24.22.3",
            runtimeInstalledBytes: 107_375_634,
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-catalog-runtime-blocker"]').exists()).toBe(
            false,
        );
        const add = wrapper.find('[data-testid="instance-mcp-catalog-add-playwright"]');
        expect(add.exists()).toBe(true);
        expect(add.attributes("disabled")).toBeUndefined();
        expect(wrapper.text()).toContain("v24.22.3");
        expect(wrapper.text()).toContain("18.3 MB");
        expect(wrapper.text()).toContain("102.4 MB");
        expect(wrapper.text()).toContain("Chrome (system)");
        wrapper.unmount();
    });

    it("没有父级安装动作时只给状态，不渲染安装按钮或重复链接", async () => {
        const wrapper = mountSection({ runtimeInstallAction: false, runtimeInstalled: false });
        await flushPromises();

        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-runtime-blocker-install"]').exists(),
        ).toBe(false);
        expect(
            wrapper.get('[data-testid="instance-mcp-catalog-runtime-blocker-status"]').text(),
        ).toContain(i18n.global.t("settings.mcpCatalog.unavailableRuntime"));
        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-runtime-link-playwright"]').exists(),
        ).toBe(false);
        wrapper.unmount();
    });

    it("runtime 安装完成后通过同一目录事务原地添加所点条目", async () => {
        const wrapper = mountSection({ runtimeInstalled: true, runtimeVersion: "v24.22.3" });
        await flushPromises();

        const added = await (
            wrapper.vm as unknown as {
                addAfterRuntime: (entryId: string) => Promise<boolean>;
            }
        ).addAfterRuntime("playwright");
        await flushPromises();

        expect(added).toBe(true);
        expect(mockedRequest).toHaveBeenCalledWith("/instance/mcp/catalog/playwright/add", {
            method: "POST",
            body: JSON.stringify({ enabled: false }),
        });
        expect(
            wrapper
                .find('[data-testid="instance-mcp-catalog-add-playwright"]')
                .attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.emitted("added")).toHaveLength(1);
        wrapper.unmount();
    });

    it("runtime 安装后的目录刷新可添加 ready 条目", async () => {
        mockedRequest.mockImplementation(async (path, options) => {
            if (path === "/instance/mcp/catalog") {
                return {
                    version: 1,
                    updatedAt: "2026-12-01",
                    entries: [{ ...runtimeEntry, availability: "ready" }, remoteEntry],
                    count: 2,
                } as never;
            }
            if (String(path).endsWith("/add")) {
                const body = JSON.parse(String(options?.body ?? "{}")) as { enabled?: boolean };
                return {
                    server: { enabled: body.enabled === true },
                    credentialRequired: false,
                } as never;
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mountSection({ runtimeInstalled: true, runtimeVersion: "v24.22.3" });
        await flushPromises();

        const added = await (
            wrapper.vm as unknown as {
                addAfterRuntime: (entryId: string) => Promise<boolean>;
            }
        ).addAfterRuntime("playwright");
        await flushPromises();

        expect(added).toBe(true);
        expect(mockedRequest).toHaveBeenCalledWith("/instance/mcp/catalog/playwright/add", {
            method: "POST",
            body: JSON.stringify({ enabled: false }),
        });
        wrapper.unmount();
    });

    it("runtime 回调不会绕过仍不可用条目的目录状态", async () => {
        mockedRequest.mockImplementation(async (path) => {
            if (path === "/instance/mcp/catalog") {
                return {
                    version: 1,
                    updatedAt: "2026-12-01",
                    entries: [{ ...runtimeEntry, availability: "phase2" }, remoteEntry],
                    count: 2,
                } as never;
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mountSection({ runtimeInstalled: true, runtimeVersion: "v24.22.3" });
        await flushPromises();

        const added = await (
            wrapper.vm as unknown as {
                addAfterRuntime: (entryId: string) => Promise<boolean>;
            }
        ).addAfterRuntime("playwright");

        expect(added).toBe(false);
        expect(mockedRequest).not.toHaveBeenCalledWith(
            "/instance/mcp/catalog/playwright/add",
            expect.anything(),
        );
        wrapper.unmount();
    });

    it("does not claim a startup verification when Playwright is added disabled", async () => {
        const wrapper = mountSection({ runtimeInstalled: true, runtimeVersion: "v24.22.3" });
        await flushPromises();

        const added = await (
            wrapper.vm as unknown as {
                addAfterRuntime: (entryId: string, enabled?: boolean) => Promise<boolean>;
            }
        ).addAfterRuntime("playwright", false);
        await flushPromises();

        expect(added).toBe(true);
        expect(wrapper.text()).not.toContain("settings.mcpCatalog.startupVerified");
        wrapper.unmount();
    });

    it("shows startup verification only after the enabled add was accepted", async () => {
        mockedRequest.mockImplementation(async (path, options) => {
            if (path === "/instance/mcp/catalog") {
                return {
                    version: 1,
                    updatedAt: "2026-12-01",
                    entries: [{ ...runtimeEntry, defaultEnabled: true }, remoteEntry],
                    count: 2,
                } as never;
            }
            if (String(path).endsWith("/add")) {
                const body = JSON.parse(String(options?.body ?? "{}")) as { enabled?: boolean };
                return {
                    server: { enabled: body.enabled === true },
                    credentialRequired: false,
                } as never;
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = mountSection({ runtimeInstalled: true, runtimeVersion: "v24.22.3" });
        await flushPromises();

        await wrapper.find('[data-testid="instance-mcp-catalog-add-playwright"]').trigger("click");
        await flushPromises();
        await wrapper.find('[data-testid="instance-mcp-catalog-confirm-add"]').trigger("click");
        await flushPromises();

        expect(wrapper.text()).toContain("包启动与 tools/list：通过");
        expect(wrapper.text()).toContain("Playwright 探测已执行 tools/call");
        expect(wrapper.text()).toContain("tools/list");
        expect(wrapper.text()).toContain("tools/call");
        wrapper.unmount();
    });

    it("远程条目在未装 Node 时仍可完成确认后添加", async () => {
        const wrapper = mountSection({ runtimeInstalled: false });
        await flushPromises();

        await wrapper.find('[data-testid="instance-mcp-catalog-add-context7"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="instance-mcp-catalog-confirm"]').exists()).toBe(true);

        await wrapper.find('[data-testid="instance-mcp-catalog-confirm-add"]').trigger("click");
        await flushPromises();

        expect(mockedRequest).toHaveBeenCalledWith("/instance/mcp/catalog/context7/add", {
            method: "POST",
            body: JSON.stringify({ enabled: false }),
        });
        const remoteRequest = mockedRequest.mock.calls.find(([path]) =>
            String(path).endsWith("/context7/add"),
        );
        expect(JSON.parse(String(remoteRequest?.[1]?.body))).toEqual({ enabled: false });
        expect(wrapper.emitted("added")).toHaveLength(1);
        wrapper.unmount();
    });
});
