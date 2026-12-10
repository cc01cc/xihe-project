import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type * as apiTemplates from "../../../../services/apiRequestTemplates";
import { i18n } from "../../../../i18n";
import ModelRequestTemplatesView from "../ModelRequestTemplatesView.vue";

const mocks = vi.hoisted(() => ({
    readTemplateConfig: vi.fn<(layer: "instance" | "user") => Promise<Record<string, string>>>(),
    requestMock: vi.fn<(path: string, init?: RequestInit) => Promise<unknown>>(),
    listProviderConnections: vi.fn<() => Promise<{ connections: unknown[] }>>(),
    workspaceState: { id: "workspace-1" as string | null },
    sessionState: {
        sessions: [] as Array<Record<string, unknown>>,
        workspacelessSessions: [] as Array<Record<string, unknown>>,
        loadSessions:
            vi.fn<
                (options?: { suppressWorkspaceContextRecovery?: boolean }) => Promise<unknown[]>
            >(),
        loadWorkspacelessSessions: vi.fn<() => Promise<unknown[]>>(),
    },
}));
const { readTemplateConfig, requestMock, listProviderConnections, sessionState, workspaceState } =
    mocks;

vi.mock("../../../../services/apiRequestTemplates", async (importOriginal) => {
    const actual = await importOriginal<typeof apiTemplates>();
    return {
        ...actual,
        readTemplateConfig: mocks.readTemplateConfig,
    };
});

vi.mock("../../../../services/providerConnectionService", () => ({
    listProviderConnections: mocks.listProviderConnections,
}));

vi.mock("../../../../composables/api", () => ({
    request: mocks.requestMock,
}));

vi.mock("../../../../stores/session", () => ({
    useSessionStore: () => mocks.sessionState,
}));

vi.mock("../../../../lib/workspaceContext", () => ({
    readTabWorkspaceId: () => mocks.workspaceState.id,
}));

vi.mock("../../../../stores/auth", () => ({
    useAuthStore: () => ({ hasInstanceAdminCapability: false }),
}));

vi.mock("vue-router", () => ({
    RouterLink: { template: "<a><slot /></a>" },
}));

vi.mock("vue-sonner", () => ({
    toast: { success: vi.fn<(message?: unknown) => string | number>() },
}));

function template(id: string, version: number, status: "draft" | "published", name: string) {
    return {
        id,
        version,
        name,
        description: `${name} description`,
        apiTypeId: "openai-chat-completions",
        apiTypeVersion: 1,
        bodySource: JSON.stringify({ model: "x", version }),
        status,
    };
}

const builtinV1 = template("builtin-1", 1, "draft", "OpenAI Chat");
const builtinV2 = template("builtin-1", 2, "published", "OpenAI Chat");
builtinV2.description =
    "Built-in API Request Template (read-only). Copy it to create your own editable template.";
const customV1 = template("custom-1", 1, "published", "My OpenAI Chat");
const deploymentV1 = template("deployment-1", 1, "draft", "Deployment default");

function mountView() {
    return mount(ModelRequestTemplatesView, {
        global: {
            plugins: [i18n],
            stubs: {
                TemplateDiffViewer: { template: '<div data-testid="diff-stub" />' },
                ContextTemplatesPanelProbeBar: {
                    template: '<div data-testid="probe-stub" />',
                },
            },
        },
    });
}

let wrappers: Array<ReturnType<typeof mount>> = [];

async function mountAndLoad() {
    const wrapper = mountView();
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    workspaceState.id = "workspace-1";
    sessionState.sessions = [
        {
            id: "session-1",
            title: "Chat one",
            contextTemplateLayer: "instance",
            contextTemplateId: "builtin-1",
            contextTemplateVersion: 2,
        },
    ];
    sessionState.workspacelessSessions = [];
    sessionState.loadSessions.mockResolvedValue([]);
    sessionState.loadWorkspacelessSessions.mockResolvedValue([]);
    readTemplateConfig.mockImplementation(async (layer): Promise<Record<string, string>> => {
        if (layer === "instance") {
            return { templates: JSON.stringify([builtinV1, builtinV2]) };
        }
        return {
            templates: JSON.stringify([customV1]),
            connectionDefaultTemplates: JSON.stringify({
                "conn-1": { layer: "instance", templateId: "builtin-1", version: 2 },
            }),
            providerModelBindings: JSON.stringify({
                "conn-1": {
                    "gpt-4": { layer: "user", templateId: "custom-1", version: 1 },
                },
            }),
        };
    });
    requestMock.mockImplementation(async (path) => {
        if (path.includes("layer=workspace-default")) {
            return { entries: { templates: JSON.stringify([deploymentV1]) } };
        }
        if (path.includes("/workspaces/")) return { entries: {} };
        return {};
    });
    listProviderConnections.mockResolvedValue({
        connections: [
            {
                id: "conn-1",
                label: "Primary connection",
                operation: "chat",
                apiTypeId: "openai-chat-completions",
                apiTypeVersion: 1,
                enabled: true,
                manualModels: ["gpt-4"],
            },
        ],
    });
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
});

describe("ModelRequestTemplatesView", () => {
    it("lists built-in, workspace-default and personal templates with references", async () => {
        const wrapper = await mountAndLoad();

        expect(wrapper.findAll('[data-testid="model-template-row"]')).toHaveLength(3);
        expect(wrapper.text()).toContain(i18n.global.t("resources.modelTemplates.groupBuiltin"));
        expect(wrapper.text()).toContain(
            i18n.global.t("resources.modelTemplates.groupWorkspaceDefault"),
        );
        expect(wrapper.text()).toContain(i18n.global.t("resources.modelTemplates.groupMine"));

        const detail = wrapper.get('[data-testid="model-template-detail"]');
        expect(detail.text()).toContain("OpenAI Chat");
        expect(detail.text()).toContain("Primary connection");
        expect(detail.text()).toContain("Chat one");
        expect(detail.text()).toContain(
            i18n.global.t("resources.modelTemplates.refKindSessionPin"),
        );
        expect(wrapper.find('[data-testid="model-template-copy"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="model-templates-new"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="model-template-edit-settings"]').exists()).toBe(false);
    });

    it("shows personal template history, model bindings and a built-in diff baseline", async () => {
        const wrapper = await mountAndLoad();
        const customRow = wrapper
            .findAll('[data-testid="model-template-row"]')
            .find((row) => row.attributes("data-family-key") === "user:custom-1");
        expect(customRow).toBeTruthy();
        await customRow!.trigger("click");

        const detail = wrapper.get('[data-testid="model-template-detail"]');
        expect(detail.text()).toContain("My OpenAI Chat");
        expect(detail.text()).toContain(i18n.global.t("resources.modelTemplates.sourceUser"));
        expect(detail.text()).toContain("gpt-4");
        expect(wrapper.get('[data-testid="model-template-diff"]').attributes("data-base")).toBe(
            "builtin",
        );
        expect(wrapper.find('[data-testid="model-template-body"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="model-template-body-copy"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="model-template-raw-json"]').exists()).toBe(false);
        const helpPanel = wrapper.get('[data-testid="model-template-help"]');
        const helpPanelElement = helpPanel.element as HTMLDetailsElement;
        expect(helpPanelElement.open).toBe(false);
        await helpPanel.get("summary").trigger("click");
        expect(helpPanelElement.open).toBe(true);
        const tokenPrefix = String.fromCharCode(36) + "{xh.";
        for (const variable of [
            "model",
            "user_input",
            "conversation_history",
            "skill_catalog",
            "agent_instructions",
            "agent_memory",
        ]) {
            expect(helpPanel.text()).toContain(tokenPrefix + variable + "}");
        }
        for (const sample of ['"test-model"', '"hi"', "HIST", "SKILLS", "SYS", "MEMORY"]) {
            expect(helpPanel.text()).toContain(sample);
        }
        expect(
            wrapper
                .get('[data-testid="model-template-diff"]')
                .element.closest("details")
                ?.getAttribute("open"),
        ).toBeNull();
        expect(wrapper.find('[data-testid="probe-stub"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="model-template-copy"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="model-template-edit"]').exists()).toBe(true);
    });

    it("localizes known built-in descriptions and keeps custom descriptions unchanged", async () => {
        const wrapper = await mountAndLoad();
        const detail = wrapper.get('[data-testid="model-template-detail"]');

        expect(detail.text()).toContain(
            i18n.global.t("resources.modelTemplates.editorBuiltinReadonly"),
        );
        expect(detail.text()).not.toContain("Built-in API Request Template (read-only)");

        const customRow = wrapper
            .findAll('[data-testid="model-template-row"]')
            .find((row) => row.attributes("data-family-key") === "user:custom-1");
        expect(customRow).toBeTruthy();
        await customRow!.trigger("click");

        expect(wrapper.get('[data-testid="model-template-detail"]').text()).toContain(
            "My OpenAI Chat description",
        );
    });

    it("filters by custom/built-in and clears a no-match state", async () => {
        const wrapper = await mountAndLoad();

        await wrapper.get('[data-testid="model-templates-filter-custom"]').trigger("click");
        expect(wrapper.findAll('[data-testid="model-template-row"]')).toHaveLength(2);
        expect(wrapper.text()).not.toContain("OpenAI Chat description");

        await wrapper.get('[data-testid="model-templates-search"]').setValue("does-not-exist");
        expect(wrapper.find('[data-testid="model-templates-no-match"]').exists()).toBe(true);
        await wrapper.get('[data-testid="model-templates-clear-filters"]').trigger("click");
        expect(wrapper.findAll('[data-testid="model-template-row"]')).toHaveLength(3);
    });

    it("reports partial reads instead of pretending the library is complete", async () => {
        requestMock.mockImplementation(async (path) => {
            if (path.includes("layer=workspace-default")) throw new Error("workspace-default down");
            if (path.includes("/workspaces/")) return { entries: {} };
            return {};
        });
        listProviderConnections.mockRejectedValue(new Error("connections down"));

        const wrapper = await mountAndLoad();
        const partial = wrapper.get('[data-testid="model-templates-partial"]').text();
        expect(partial).toContain(
            i18n.global.t("resources.modelTemplates.partialWorkspaceDefault"),
        );
        expect(partial).toContain(i18n.global.t("resources.modelTemplates.partialConnections"));
        expect(wrapper.findAll('[data-testid="model-template-row"]')).toHaveLength(2);
    });

    it("stays on the template surface without a workspace and reads the workspaceless scope", async () => {
        workspaceState.id = null;
        sessionState.sessions = [];
        sessionState.workspacelessSessions = [
            {
                id: "standalone-1",
                title: "Standalone chat",
                contextTemplateLayer: "instance",
                contextTemplateId: "builtin-1",
                contextTemplateVersion: 2,
            },
        ];
        sessionState.loadWorkspacelessSessions.mockResolvedValue(
            sessionState.workspacelessSessions,
        );

        const wrapper = await mountAndLoad();

        expect(sessionState.loadSessions).not.toHaveBeenCalled();
        expect(sessionState.loadWorkspacelessSessions).toHaveBeenCalledTimes(1);
        expect(wrapper.findAll('[data-testid="model-template-row"]')).toHaveLength(3);
        expect(wrapper.find('[data-testid="model-templates-partial"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="model-template-detail"]').text()).toContain(
            "Standalone chat",
        );
    });

    it("degrades a failing optional session read to a partial banner", async () => {
        sessionState.sessions = [];
        sessionState.loadSessions.mockRejectedValue(
            Object.assign(new Error("workspace context required"), {
                code: "WORKSPACE_CONTEXT_REQUIRED",
            }),
        );

        const wrapper = await mountAndLoad();

        expect(sessionState.loadSessions).toHaveBeenCalledWith({
            suppressWorkspaceContextRecovery: true,
        });
        expect(wrapper.get('[data-testid="model-templates-partial"]').text()).toContain(
            i18n.global.t("resources.modelTemplates.partialSessions"),
        );
        expect(wrapper.findAll('[data-testid="model-template-row"]')).toHaveLength(3);
    });
});
