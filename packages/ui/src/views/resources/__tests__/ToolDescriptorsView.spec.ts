import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";

import { i18n } from "../../../i18n";
import type * as toolService from "../../../services/toolDescriptors";
import type { ToolDescriptorView } from "../../../services/toolDescriptors";

const routeQuery = vi.hoisted(() => ({ value: {} as Record<string, string> }));
const authState = vi.hoisted(() => ({
    hasInstanceAdminCapability: false,
    canManageWorkspace: false,
}));

vi.mock("vue-router", () => ({
    useRoute: () => ({ params: {}, query: routeQuery.value, meta: {} }),
    RouterLink: { template: "<a><slot /></a>" },
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
    },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => authState,
}));

vi.mock("../../../services/toolDescriptors", async (importOriginal) => {
    const actual = await importOriginal<typeof toolService>();
    return {
        ...actual,
        listToolDescriptors:
            vi.fn<(scope?: toolService.ToolScope) => Promise<ToolDescriptorView[]>>(),
        listWorkspaceToolDescriptors:
            vi.fn<(workspaceId: string) => Promise<ToolDescriptorView[]>>(),
        listSessionToolDescriptors:
            vi.fn<
                (sessionId: string, workspaceId?: string | null) => Promise<ToolDescriptorView[]>
            >(),
        putWorkspaceTool: vi.fn<(...args: unknown[]) => Promise<ToolDescriptorView>>(),
        putSessionTool: vi.fn<(...args: unknown[]) => Promise<ToolDescriptorView>>(),
    };
});

const descriptor: ToolDescriptorView = {
    id: "execute_command",
    displayName: "execute_command",
    description: "Run a foreground command.",
    source: "RUNTIME",
    parameterSchema: {
        type: "object",
        properties: {
            timeout: {
                type: "integer",
                title: "Timeout seconds",
                description: "Synchronous command budget.",
                minimum: 1,
                maximum: 30,
                "x-unit": "s",
            },
            truncate_limit: {
                type: "integer",
                title: "Preview bytes",
                description: "Maximum inline output preview bytes.",
            },
        },
    },
    instanceDefaults: { timeout: 30 },
    hardBounds: {
        timeout: {
            min: 1,
            max: 30,
            allowed: [],
            workspaceConfigurable: true,
            sessionConfigurable: true,
            unit: "s",
        },
    },
    configurableLevels: ["instance", "workspace", "session"],
    capabilityAtom: "action:exec",
    enabled: true,
    revision: 1,
    layers: [{ layer: "instance", values: { timeout: 30 }, bounds: {}, revision: 1 }],
    effectiveValues: {
        timeout: {
            toolId: "execute_command",
            parameter: "timeout",
            value: 30,
            sourceLayer: "instance",
            valueSource: "instanceDefault",
        },
    },
};

async function mountView(props: Record<string, unknown> = {}): Promise<ReturnType<typeof mount>> {
    const { default: ToolDescriptorsView } = await import("../ToolDescriptorsView.vue");
    return mount(ToolDescriptorsView, {
        props,
        global: { plugins: [i18n] },
    });
}

describe("ToolDescriptorsView", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
        routeQuery.value = {};
        authState.hasInstanceAdminCapability = false;
        authState.canManageWorkspace = false;
        sessionStorage.clear();
    });

    it("renders the real descriptor schema and the effective source layer", async () => {
        const service = await import("../../../services/toolDescriptors");
        vi.mocked(service.listToolDescriptors).mockResolvedValue([descriptor]);

        const wrapper = await mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').text()).toContain(
            "execute_command",
        );
        expect(
            wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').attributes("title"),
        ).toBe(i18n.global.t("resources.toolDescriptors.tools.execute_command.description"));
        await wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').trigger("click");

        expect(
            wrapper
                .get('[data-testid="tool-descriptor-row-execute_command"]')
                .attributes("aria-current"),
        ).toBe("true");
        expect(
            wrapper
                .get('[data-testid="tool-descriptor-row-execute_command"]')
                .attributes("aria-controls"),
        ).toBe("tool-descriptor-detail");
        expect(wrapper.get('[data-testid="tool-descriptor-detail"]').text()).toContain(
            i18n.global.t("resources.toolDescriptors.parameters.timeout.label"),
        );
        const parameterValues = wrapper.findAll('[data-testid^="tool-descriptor-value-"]');
        expect(parameterValues.map((input) => input.attributes("data-testid"))).toEqual([
            "tool-descriptor-value-timeout",
            "tool-descriptor-value-truncate_limit",
        ]);
        expect(wrapper.get('[data-testid="tool-descriptor-source-timeout"]').text()).toContain(
            i18n.global.t("resources.toolDescriptors.sourceInstanceDefault"),
        );
    });

    it("is read-only when the account has no instance admin capability", async () => {
        const service = await import("../../../services/toolDescriptors");
        vi.mocked(service.listToolDescriptors).mockResolvedValue([descriptor]);

        const wrapper = await mountView();
        await flushPromises();
        await wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').trigger("click");

        expect(wrapper.get('[data-testid="tool-descriptor-readonly"]').text()).toContain(
            i18n.global.t("resources.toolDescriptors.readOnly"),
        );
        expect(
            wrapper.get('[data-testid="tool-descriptor-save"]').attributes("disabled"),
        ).toBeDefined();
    });

    it("uses the workspace surface and keeps inherited bounds editable", async () => {
        const service = await import("../../../services/toolDescriptors");
        const workspaceDescriptor: ToolDescriptorView = {
            ...descriptor,
            layers: [
                {
                    layer: "instance",
                    values: { timeout: 30 },
                    bounds: { timeout: { min: 1, max: 30 } },
                    revision: 1,
                },
                {
                    layer: "workspace",
                    values: { timeout: 10 },
                    bounds: { timeout: { min: 1, max: 30 } },
                    revision: 2,
                },
            ],
            effectiveValues: {
                timeout: {
                    toolId: "execute_command",
                    parameter: "timeout",
                    value: 10,
                    sourceLayer: "workspace",
                    valueSource: "workspaceDefault",
                },
            },
        };
        authState.canManageWorkspace = true;
        vi.mocked(service.listWorkspaceToolDescriptors).mockResolvedValue([workspaceDescriptor]);
        vi.mocked(service.putWorkspaceTool).mockResolvedValue(workspaceDescriptor);

        const wrapper = await mountView({ workspaceId: "ws-1" });
        await flushPromises();
        await wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').trigger("click");

        expect(service.listWorkspaceToolDescriptors).toHaveBeenCalledWith("ws-1");
        expect(wrapper.findAll('input[type="number"]')).toHaveLength(4);
        expect(wrapper.get('[data-testid="tool-descriptor-source-timeout"]').text()).toContain(
            i18n.global.t("resources.toolDescriptors.sourceWorkspaceDefault"),
        );

        await wrapper.get('[data-testid="tool-descriptor-save"]').trigger("click");
        await flushPromises();
        expect(service.putWorkspaceTool).toHaveBeenCalledWith(
            "ws-1",
            "execute_command",
            expect.any(Object),
        );
    });

    it("session writes actual values only and does not render editable bounds", async () => {
        const service = await import("../../../services/toolDescriptors");
        const sessionDescriptor: ToolDescriptorView = {
            ...descriptor,
            layers: [
                {
                    layer: "instance",
                    values: { timeout: 30 },
                    bounds: { timeout: { min: 1, max: 30 } },
                    revision: 1,
                },
            ],
        };
        vi.mocked(service.listSessionToolDescriptors).mockResolvedValue([sessionDescriptor]);
        vi.mocked(service.putSessionTool).mockResolvedValue(sessionDescriptor);

        const wrapper = await mountView({ sessionId: "session-1", workspaceId: "ws-1" });
        await flushPromises();
        await wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').trigger("click");

        expect(service.listSessionToolDescriptors).toHaveBeenCalledWith("session-1", "ws-1");
        expect(wrapper.findAll('input[type="number"]')).toHaveLength(0);
        await wrapper.get('[data-testid="tool-descriptor-save"]').trigger("click");
        await flushPromises();
        expect(service.putSessionTool).toHaveBeenCalledWith(
            "session-1",
            "execute_command",
            expect.objectContaining({ workspaceId: "ws-1" }),
        );
    });

    it("does not inherit the tab workspace on the instance layer", async () => {
        const service = await import("../../../services/toolDescriptors");
        routeQuery.value = { layer: "INSTANCE" };
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: "ws-should-not-leak" }));
        vi.mocked(service.listToolDescriptors).mockResolvedValue([]);

        await mountView();
        await flushPromises();

        expect(service.listToolDescriptors).toHaveBeenCalled();
        expect(service.listWorkspaceToolDescriptors).not.toHaveBeenCalled();
    });

    it("WUI-021: the workspace deep link falls back to the instance surface", async () => {
        const service = await import("../../../services/toolDescriptors");
        routeQuery.value = { layer: "WORKSPACE" };

        const wrapper = await mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="tool-descriptors-workspace-required"]').exists()).toBe(
            false,
        );
        expect(service.listToolDescriptors).toHaveBeenCalled();
        expect(service.listWorkspaceToolDescriptors).not.toHaveBeenCalled();
    });

    it("task-2229 groups by namespace and shows load/risk badges", async () => {
        const service = await import("../../../services/toolDescriptors");
        const mcpDescriptor: ToolDescriptorView = {
            ...descriptor,
            id: "github__create_issue",
            displayName: "github__create_issue",
            description: "Create an issue",
            source: "MCP",
            capabilityAtom: "action:write",
            loading: "deferred",
            risk: "high",
        };
        vi.mocked(service.listToolDescriptors).mockResolvedValue([
            descriptor,
            mcpDescriptor,
            { ...descriptor, id: "github__search_issues", displayName: "github__search_issues" },
        ]);

        const wrapper = await mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="tool-descriptor-group-builtin"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="tool-descriptor-group-github"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="tool-descriptor-group-github"]').text()).toContain("2");
        expect(
            wrapper.get('[data-testid="tool-descriptor-load-github__create_issue"]').text(),
        ).toBe(i18n.global.t("resources.toolDescriptors.loadDeferred"));
        expect(
            wrapper.get('[data-testid="tool-descriptor-risk-github__create_issue"]').text(),
        ).toBe(i18n.global.t("resources.toolDescriptors.riskHigh"));
        expect(wrapper.get('[data-testid="tool-descriptor-load-execute_command"]').text()).toBe(
            i18n.global.t("resources.toolDescriptors.loadEager"),
        );
        expect(wrapper.get('[data-testid="tool-descriptor-risk-execute_command"]').text()).toBe(
            i18n.global.t("resources.toolDescriptors.riskUnknown"),
        );
    });

    it("task-2234 renders the CP catalog fields instead of the builtin fallback", async () => {
        const service = await import("../../../services/toolDescriptors");
        vi.mocked(service.listToolDescriptors).mockResolvedValue([
            {
                ...descriptor,
                namespace: "core",
                loading: "eager",
                risk: "low",
                displayNameI18n: { en: "read_file", zh: "读取文件（CP）" },
                descriptionI18n: { en: "Read a file.", zh: "读取工作区文件内容（CP）。" },
            },
        ]);

        const wrapper = await mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="tool-descriptor-group-core"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="tool-descriptor-load-execute_command"]').text()).toBe(
            i18n.global.t("resources.toolDescriptors.loadEager"),
        );
        expect(wrapper.get('[data-testid="tool-descriptor-risk-execute_command"]').text()).toBe(
            i18n.global.t("resources.toolDescriptors.riskLow"),
        );
        expect(wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').text()).toContain(
            "读取文件（CP）",
        );
        expect(
            wrapper.get('[data-testid="tool-descriptor-row-execute_command"]').text(),
        ).not.toContain("风险未标注");
    });
});
