import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";

import { i18n } from "../../../i18n";
import type * as toolService from "../../../services/toolDescriptors";
import type { ToolDescriptorView } from "../../../services/toolDescriptors";

vi.mock("vue-router", () => ({
    useRoute: () => ({ params: {}, query: {}, meta: {} }),
    RouterLink: { template: "<a><slot /></a>" },
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
    },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        hasInstanceAdminCapability: false,
        canManageWorkspace: false,
    }),
}));

vi.mock("../../../services/toolDescriptors", async (importOriginal) => {
    const actual = await importOriginal<typeof toolService>();
    return {
        ...actual,
        listToolDescriptors:
            vi.fn<(scope?: toolService.ToolScope) => Promise<ToolDescriptorView[]>>(),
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

async function mountView(): Promise<ReturnType<typeof mount>> {
    const { default: ToolDescriptorsView } = await import("../ToolDescriptorsView.vue");
    return mount(ToolDescriptorsView, {
        props: {},
        global: { plugins: [i18n] },
    });
}

describe("ToolDescriptorsView", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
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
        ).toBe("Run a foreground command.");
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
            "Timeout seconds",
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
});
