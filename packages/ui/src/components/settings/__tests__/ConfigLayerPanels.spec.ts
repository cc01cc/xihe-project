import { beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import ConfigLayerPanels from "../ConfigLayerPanels.vue";
import { i18n } from "../../../i18n";
import { useConfigStore } from "../../../stores/config";

const DomainPanelStub = defineComponent({
    name: "ConfigDomainPanel",
    props: {
        domain: { type: String, required: true },
        title: { type: String, default: "" },
        entries: { type: Object, default: () => ({}) },
        summary: { type: String, default: "" },
        schema: { type: Array, default: () => [] },
        layer: { type: String, required: true },
        readonly: { type: Boolean, default: false },
    },
    emits: ["save", "reset", "dirty"],
    template: '<div data-testid="domain-panel-stub">{{ domain }}</div>',
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
        warning: vi.fn<(message?: unknown) => string | number>(),
        info: vi.fn<(message?: unknown) => string | number>(),
    },
}));

async function mountAgentConfig() {
    vi.spyOn(globalThis, "fetch").mockResolvedValue(
        new Response(JSON.stringify({ catalogRevision: "v3", providers: [] }), { status: 200 }),
    );
    const pinia = createPinia();
    setActivePinia(pinia);
    const config = useConfigStore();
    vi.spyOn(config, "fetchModels").mockResolvedValue(undefined);
    vi.spyOn(config, "loadLayerDomains").mockResolvedValue(undefined);
    const wrapper = mount(ConfigLayerPanels, {
        props: { layer: "user", domain: "agent-config" },
        global: {
            plugins: [pinia, i18n],
            stubs: {
                ConfigDomainPanel: DomainPanelStub,
                ConfigSourceSummary: true,
            },
        },
    });
    await flushPromises();
    return wrapper;
}

describe("ConfigLayerPanels agent-config panel wiring (task-2074)", () => {
    beforeEach(() => {
        vi.restoreAllMocks();
    });

    it("renders only the runtime form; templates moved to the resource area", async () => {
        const wrapper = await mountAgentConfig();

        expect(wrapper.findComponent(DomainPanelStub).props("domain")).toBe("agent-config");
        expect(wrapper.findComponent({ name: "AgentTemplatesPanel" }).exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-config-panel"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-template-table"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-template-form"]').exists()).toBe(false);
    });
});
