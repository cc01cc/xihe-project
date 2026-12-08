import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../../i18n";
import ContextTemplatesView from "../ContextTemplatesView.vue";

const mocks = vi.hoisted(() => ({
    requestMock: vi.fn<(path: string, init?: RequestInit) => Promise<unknown>>(),
    authState: {
        canReadInstanceContent: true,
        ensureSelfPermissions: vi.fn<() => Promise<boolean>>(),
    },
    sessionState: {
        sessions: [] as Array<Record<string, unknown>>,
        workspacelessSessions: [] as Array<Record<string, unknown>>,
        loadSessions:
            vi.fn<
                (options?: { suppressWorkspaceContextRecovery?: boolean }) => Promise<unknown[]>
            >(),
        loadWorkspacelessSessions: vi.fn<() => Promise<unknown[]>>(),
    },
    workspaceState: { id: "workspace-1" as string | null },
}));

vi.mock("../../../../composables/api", () => ({
    request: mocks.requestMock,
}));

vi.mock("../../../../stores/auth", () => ({
    useAuthStore: () => mocks.authState,
}));

vi.mock("../../../../stores/session", () => ({
    useSessionStore: () => mocks.sessionState,
}));

vi.mock("../../../../lib/workspaceContext", () => ({
    readTabWorkspaceId: () => mocks.workspaceState.id,
}));

const TEMPLATE_ID = "11111111-1111-4111-8111-111111111111";
const USER_TEMPLATE_ID = "22222222-2222-4222-8222-222222222222";
const WORKSPACE_TEMPLATE_ID = "33333333-3333-4333-8333-333333333333";
const DEFAULT_TEMPLATE_ID = "44444444-4444-4444-8444-444444444444";
const COMPONENT_ID = "55555555-5555-4555-8555-555555555555";

function template(id: string, name: string, version = 1) {
    return {
        id,
        version,
        name,
        description: `${name} description`,
        document: "{{component:" + COMPONENT_ID + "}}",
        components: [
            {
                instanceId: COMPONENT_ID,
                type: "agent_memory",
                enabled: true,
                config: { maxEntries: 24, maxTokens: 4000 },
            },
        ],
    };
}

function entriesFor(layer: string): Record<string, string> {
    if (layer === "instance") {
        return {
            templates: JSON.stringify([template(TEMPLATE_ID, "Platform default")]),
            defaultTemplate: JSON.stringify({
                layer: "instance",
                templateId: TEMPLATE_ID,
                version: 1,
            }),
        };
    }
    if (layer === "user") {
        return {
            templates: JSON.stringify([template(USER_TEMPLATE_ID, "My default")]),
            userDefault: JSON.stringify({
                layer: "user",
                templateId: USER_TEMPLATE_ID,
                version: 1,
            }),
            providerModelDefaults: JSON.stringify([
                {
                    provider: "openai",
                    model: "gpt-5",
                    templateId: USER_TEMPLATE_ID,
                    version: 1,
                },
            ]),
        };
    }
    if (layer === "workspace-default") {
        return {
            templates: JSON.stringify([template(DEFAULT_TEMPLATE_ID, "Deployment template")]),
        };
    }
    return {
        templates: JSON.stringify([template(WORKSPACE_TEMPLATE_ID, "Workspace template")]),
    };
}

function mockAllLayers(): void {
    mocks.requestMock.mockImplementation(async (path) => {
        const match = /layer=(instance|user|workspace-default|workspace)/.exec(path);
        return { entries: entriesFor(match?.[1] ?? "") };
    });
}

function mountView() {
    return mount(ContextTemplatesView, {
        global: { plugins: [i18n] },
    });
}

let wrappers: Array<ReturnType<typeof mount>> = [];

async function mountAndLoad() {
    const wrapper = mountView();
    wrappers.push(wrapper);
    await flushPromises();
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    mocks.authState.canReadInstanceContent = true;
    mocks.authState.ensureSelfPermissions.mockResolvedValue(true);
    mocks.workspaceState.id = "workspace-1";
    mocks.sessionState.sessions = [
        {
            id: "session-1",
            title: "Pinned chat",
            contextTemplateLayer: "instance",
            contextTemplateId: TEMPLATE_ID,
            contextTemplateVersion: 1,
        },
    ];
    mocks.sessionState.workspacelessSessions = [];
    mocks.sessionState.loadSessions.mockResolvedValue([]);
    mocks.sessionState.loadWorkspacelessSessions.mockResolvedValue([]);
    mockAllLayers();
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
});

describe("ContextTemplatesView", () => {
    it("renders an independent library with layer-scoped revisions and bindings", async () => {
        const wrapper = await mountAndLoad();

        expect(wrapper.findAll('[data-testid="context-template-row"]')).toHaveLength(4);
        expect(wrapper.get('[data-testid="context-templates-view"]').text()).toContain(
            i18n.global.t("resources.contextTemplates.layerRuleInstance"),
        );
        expect(
            mocks.requestMock.mock.calls
                .map(([path]) => path)
                .some((path) => path.includes("layer=workspace-default")),
        ).toBe(true);

        const userRow = wrapper.get('[data-family-key="user:' + USER_TEMPLATE_ID + '"]');
        await userRow.trigger("click");
        const detail = wrapper.get('[data-testid="context-template-detail"]');
        expect(detail.text()).toContain("My default");
        expect(detail.text()).toContain("agent_memory");
        expect(detail.text()).toContain("openai");
        expect(detail.text()).toContain("gpt-5");
        expect(wrapper.findAll('[data-testid="context-template-binding"]')).toHaveLength(2);
        expect(wrapper.find('[data-testid="context-templates-api-gap"]').exists()).toBe(true);
    });

    it("keeps partial-read and parse failures visible instead of claiming a complete library", async () => {
        mocks.requestMock.mockImplementation(async (path) => {
            if (path.includes("layer=workspace-default")) throw new Error("deployment down");
            const match = /layer=(instance|user|workspace)/.exec(path);
            return { entries: entriesFor(match?.[1] ?? "") };
        });

        const wrapper = await mountAndLoad();

        expect(wrapper.get('[data-testid="context-templates-partial"]').text()).toContain(
            i18n.global.t("resources.contextTemplates.partialWorkspaceDefault"),
        );
        expect(wrapper.findAll('[data-testid="context-template-row"]')).toHaveLength(3);
    });

    it("does not request instance layers when the caller lacks the CP read atom", async () => {
        mocks.authState.canReadInstanceContent = false;

        const wrapper = await mountAndLoad();

        const requested = mocks.requestMock.mock.calls.map(([path]) => path);
        expect(requested.some((path) => path.includes("layer=instance"))).toBe(false);
        expect(requested.some((path) => path.includes("layer=workspace-default"))).toBe(false);
        expect(wrapper.get('[data-testid="context-templates-skipped"]').text()).toContain(
            i18n.global.t("resources.contextTemplates.layerInstance"),
        );
        expect(wrapper.findAll('[data-testid="context-template-row"]')).toHaveLength(2);
    });

    it("reads the workspaceless session scope when no workspace context exists", async () => {
        mocks.workspaceState.id = null;
        mocks.sessionState.sessions = [];

        const wrapper = await mountAndLoad();

        expect(mocks.sessionState.loadSessions).not.toHaveBeenCalled();
        expect(mocks.sessionState.loadWorkspacelessSessions).toHaveBeenCalledTimes(1);
        expect(wrapper.findAll('[data-testid="context-template-row"]')).toHaveLength(3);
        expect(wrapper.find('[data-testid="context-templates-partial"]').exists()).toBe(false);
    });

    it("degrades an optional session read failure to a partial banner instead of losing the page", async () => {
        mocks.sessionState.sessions = [];
        mocks.sessionState.loadSessions.mockRejectedValue(
            Object.assign(new Error("workspace context required"), {
                code: "WORKSPACE_CONTEXT_REQUIRED",
            }),
        );

        const wrapper = await mountAndLoad();

        expect(mocks.sessionState.loadSessions).toHaveBeenCalledWith({
            suppressWorkspaceContextRecovery: true,
        });
        expect(wrapper.get('[data-testid="context-templates-partial"]').text()).toContain(
            i18n.global.t("resources.contextTemplates.partialSessions"),
        );
        expect(wrapper.findAll('[data-testid="context-template-row"]')).toHaveLength(4);
    });
});
