import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import AgentTemplatesPanel from "../AgentTemplatesPanel.vue";
import ConfigLayerPanels from "../ConfigLayerPanels.vue";
import { ApiError, api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import { useConfigStore } from "../../../stores/config";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getAgentTemplates: vi.fn<typeof apiModule.api.getAgentTemplates>(),
            getAgentTemplate: vi.fn<typeof apiModule.api.getAgentTemplate>(),
            getAgentTemplateVersions: vi.fn<typeof apiModule.api.getAgentTemplateVersions>(),
            getAgentTemplateReferences: vi.fn<typeof apiModule.api.getAgentTemplateReferences>(),
            createAgentPrincipal: vi.fn<typeof apiModule.api.createAgentPrincipal>(),
            getAgentPrincipal: vi.fn<typeof apiModule.api.getAgentPrincipal>(),
            updateAgentPrincipal: vi.fn<typeof apiModule.api.updateAgentPrincipal>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);

const TEMPLATE_ID = "11111111-2222-4333-8444-555555555555";
const VERSION_ID = "66666666-7777-4888-8999-aaaaaaaaaaaa";
const PRINCIPAL_ID = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff";

const TEMPLATE = {
    id: TEMPLATE_ID,
    name: "Workspace Reader",
    description: "Reads project files",
    systemPrompt: "Answer using project sources.",
    toolMode: "workspace" as const,
    presetId: "33333333-4444-4555-8666-777777777777",
    category: "standard",
    template_kind: "agent",
    scope: "user",
    scopeId: null,
    version: 2,
    status: "active",
};

async function mountPanel(readonly = false) {
    const wrapper = mount(AgentTemplatesPanel, {
        props: { layer: "user" as const, readonly },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
    await flushPromises();
    return wrapper;
}

function apiError(status: number, code: string): ApiError {
    return new ApiError({
        status,
        code,
        detail: "raw diagnostic detail",
        requestId: "req-test",
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
    setActivePinia(createPinia());
    mockedApi.getAgentTemplates.mockResolvedValue({
        layer: "user",
        workspaceId: null,
        templates: [TEMPLATE],
    });
    mockedApi.getAgentTemplate.mockResolvedValue(TEMPLATE);
    mockedApi.getAgentTemplateVersions.mockResolvedValue([
        {
            id: VERSION_ID,
            name: "Workspace Reader",
            version: 2,
            status: "active",
            updatedAt: "2026-12-01T00:00:00Z",
        },
        {
            id: "88888888-9999-4aaa-8bbb-cccccccccccc",
            name: "Workspace Reader",
            version: 1,
            status: "archived",
            updatedAt: "2026-11-01T00:00:00Z",
        },
    ]);
    mockedApi.getAgentTemplateReferences.mockResolvedValue({
        templateId: TEMPLATE_ID,
        count: 1,
        principalIds: [PRINCIPAL_ID],
    });
});

describe("AgentTemplatesPanel table-driven read face (task-2073)", () => {
    it("lists rows from getAgentTemplates and exposes all required columns", async () => {
        const wrapper = await mountPanel();

        expect(mockedApi.getAgentTemplates).toHaveBeenCalledWith("user", undefined);
        const row = wrapper.get(`[data-testid="agent-template-row-${TEMPLATE_ID}"]`);
        expect(row.text()).toContain("Workspace Reader");
        expect(row.text()).toContain("Reads project files");
        expect(row.text()).toContain("Answer using project sources.");
        expect(row.text()).toContain("工作区工具");
        expect(row.text()).toContain("user");
        expect(row.text()).toContain("standard / agent");
        expect(row.text()).toContain("第 2 版");
        expect(row.text()).toContain("当前");
        expect(wrapper.find('[data-testid="agent-template-form"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-config-editor"]').exists()).toBe(false);
    });

    it("fails closed when the list payload omits the templates array", async () => {
        mockedApi.getAgentTemplates.mockResolvedValue({
            layer: "user",
            workspaceId: null,
        } as apiModule.AgentTemplateLayerResponse);
        const wrapper = await mountPanel();

        expect(wrapper.get('[data-testid="agent-template-list-error"]').text()).toContain(
            "模板列表读取失败",
        );
        expect(wrapper.find('[data-testid="agent-template-table"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-config-empty"]').exists()).toBe(false);
    });

    it.each([
        ["empty object", {}],
        [
            "wrong nested row type",
            {
                layer: "user",
                workspaceId: null,
                templates: [{ ...TEMPLATE, toolMode: "all" }],
            },
        ],
        [
            "missing nested row id",
            {
                layer: "user",
                workspaceId: null,
                templates: [{ ...TEMPLATE, id: undefined }],
            },
        ],
    ])("fails closed on a malformed list payload: %s", async (_name, payload) => {
        mockedApi.getAgentTemplates.mockResolvedValue(
            payload as unknown as apiModule.AgentTemplateLayerResponse,
        );
        const wrapper = await mountPanel();

        expect(wrapper.get('[data-testid="agent-template-list-error"]').text()).toContain(
            "模板列表读取失败",
        );
        expect(wrapper.find('[data-testid="agent-template-table"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-config-empty"]').exists()).toBe(false);
    });

    it("does not emit presets/templates JSON and never calls the retired config PUT", async () => {
        const fetchMock = vi
            .spyOn(globalThis, "fetch")
            .mockResolvedValue(new Response(JSON.stringify(TEMPLATE), { status: 200 }));
        const wrapper = await mountPanel();

        await wrapper.get(`[data-testid="agent-template-manage-${TEMPLATE_ID}"]`).trigger("click");
        await wrapper
            .get('[data-testid="agent-template-edit-description"]')
            .setValue("Updated description");
        await wrapper.get('[data-testid="agent-template-edit-form"]').trigger("submit");
        await flushPromises();

        expect(wrapper.emitted("save")).toBeUndefined();
        expect(wrapper.emitted("presets")).toBeUndefined();
        expect(wrapper.emitted("templates")).toBeUndefined();
        expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/config/"))).toBe(
            false,
        );
    });

    it("renders versions and references from the CP read faces", async () => {
        const wrapper = await mountPanel();
        await wrapper.get(`[data-testid="agent-template-open-${TEMPLATE_ID}"]`).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-drawer"]').exists()).toBe(true);
        expect(mockedApi.getAgentTemplate).toHaveBeenCalledWith(TEMPLATE_ID);
        expect(mockedApi.getAgentTemplateVersions).toHaveBeenCalledWith(TEMPLATE_ID);
        expect(mockedApi.getAgentTemplateReferences).toHaveBeenCalledWith(TEMPLATE_ID);
        expect(wrapper.get('[data-testid="agent-template-detail-versions-list"]').text()).toContain(
            "第 2 版",
        );
        expect(
            wrapper.get(`[data-testid="agent-template-detail-reference-${PRINCIPAL_ID}"]`).text(),
        ).toBe(PRINCIPAL_ID);
    });

    it("shows empty version and reference states inside the settings detail drawer", async () => {
        mockedApi.getAgentTemplateVersions.mockResolvedValue([]);
        mockedApi.getAgentTemplateReferences.mockResolvedValue({
            templateId: TEMPLATE_ID,
            count: 0,
            principalIds: [],
        });
        const wrapper = await mountPanel();
        await wrapper.get(`[data-testid="agent-template-open-${TEMPLATE_ID}"]`).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-versions-empty"]').exists()).toBe(
            true,
        );
        expect(
            wrapper.find('[data-testid="agent-template-detail-references-empty"]').exists(),
        ).toBe(true);
    });

    it("previews the template diff inside the settings drawer without writing", async () => {
        mockedApi.getAgentPrincipal.mockResolvedValue({
            principalId: PRINCIPAL_ID,
            name: "Reader Agent",
            templateId: TEMPLATE_ID,
            templateName: "Workspace Reader",
            createdAt: "2026-12-03T00:00:00Z",
            disabled: false,
            origin: "USER",
            defaultModelProvider: "openai",
            defaultModelName: "gpt-example",
            systemPrompt: "Old persona",
        });
        const wrapper = await mountPanel();
        await wrapper.get(`[data-testid="agent-template-open-${TEMPLATE_ID}"]`).trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="agent-template-detail-sync"]').trigger("click");
        await wrapper.get('[data-testid="agent-template-sync-target"]').setValue(PRINCIPAL_ID);
        await wrapper.get('[data-testid="agent-template-sync-target"]').trigger("change");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-sync-diff-body"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="agent-template-sync-row-systemPrompt"]').text(),
        ).toContain("Old persona");
        expect(
            wrapper.get('[data-testid="agent-template-sync-row-systemPrompt"]').text(),
        ).toContain("changed");
        expect(mockedApi.updateAgentPrincipal).not.toHaveBeenCalled();
        expect(mockedApi.createAgentPrincipal).not.toHaveBeenCalled();
    });

    it.each([
        [410, "AGENT_TEMPLATE_CONFIG_RETIRED"],
        [400, "UNKNOWN_CONFIG_KEY"],
    ])("renders a readable %s error instead of an empty editor", async (status, code) => {
        mockedApi.getAgentTemplates.mockRejectedValue(apiError(status, code));
        const wrapper = await mountPanel();

        const alert = wrapper.get('[data-testid="agent-template-list-error"]');
        expect(alert.text()).toContain("请求失败");
        expect(alert.text()).toContain(code);
        expect(wrapper.find('[data-testid="agent-template-form"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-config-empty"]').exists()).toBe(false);
    });

    it("keeps the read face when the detail or history faces answer 403/404", async () => {
        mockedApi.getAgentTemplateVersions.mockRejectedValue(apiError(403, "FORBIDDEN"));
        mockedApi.getAgentTemplateReferences.mockRejectedValue(
            apiError(404, "AGENT_TEMPLATE_NOT_FOUND"),
        );
        const wrapper = await mountPanel();
        await wrapper.get(`[data-testid="agent-template-open-${TEMPLATE_ID}"]`).trigger("click");
        await flushPromises();

        expect(
            wrapper.get('[data-testid="agent-template-detail-versions-error"]').text(),
        ).toContain("没有权限");
        expect(
            wrapper.get('[data-testid="agent-template-detail-references-error"]').text(),
        ).toContain("AGENT_TEMPLATE_NOT_FOUND");
    });
});

describe("AgentTemplatesPanel settings-page composition (task-2074)", () => {
    it("reaches the real detail drawer through the agent-config settings domain", async () => {
        const pinia = createPinia();
        setActivePinia(pinia);
        const config = useConfigStore();
        vi.spyOn(config, "fetchModels").mockResolvedValue(undefined);
        vi.spyOn(config, "loadLayerDomains").mockResolvedValue(undefined);
        vi.spyOn(globalThis, "fetch").mockImplementation(async () => {
            return new Response(JSON.stringify({ catalogRevision: "v3", providers: [] }), {
                status: 200,
            });
        });

        const wrapper = mount(ConfigLayerPanels, {
            props: { layer: "user" as const, domain: "agent-config" },
            global: {
                plugins: [pinia, i18n],
                stubs: { ConfigDomainPanel: true, ConfigSourceSummary: true },
            },
            attachTo: document.body,
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-config-panel"]').exists()).toBe(true);
        await wrapper.get(`[data-testid="agent-template-open-${TEMPLATE_ID}"]`).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-drawer"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="agent-template-detail-identity"]').text()).toContain(
            "Workspace Reader",
        );
        wrapper.unmount();
    });
});
