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

const AgentTemplatesPanelStub = defineComponent({
    name: "AgentTemplatesPanel",
    props: {
        layer: { type: String, required: true },
        workspaceId: { type: String, default: null },
        readonly: { type: Boolean, default: false },
    },
    template: '<div data-testid="agent-templates-panel-stub">{{ layer }}</div>',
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
                AgentTemplatesPanel: AgentTemplatesPanelStub,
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

    it("mounts the new template panel with layer context and no legacy editor", async () => {
        const wrapper = await mountAgentConfig();

        expect(wrapper.findComponent(DomainPanelStub).props("domain")).toBe("agent-config");
        const templates = wrapper.findComponent(AgentTemplatesPanelStub);
        expect(templates.exists()).toBe(true);
        expect(templates.props("layer")).toBe("user");
        expect(templates.props("workspaceId")).toBe(null);
        expect(templates.props("readonly")).toBe(false);
        expect(wrapper.find('[data-testid="agent-template-form"]').exists()).toBe(false);
    });
});
