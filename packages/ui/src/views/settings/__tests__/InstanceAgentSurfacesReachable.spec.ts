import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { i18n } from "../../../i18n";
import InstanceAgentsPanel from "../../../components/settings/InstanceAgentsPanel.vue";
import { listInstanceAgents, type InstanceAgent } from "../../../services/instanceResources";
import type * as instanceResourcesModule from "../../../services/instanceResources";
import type * as apiModule from "../../../composables/api";

/**
 * task-1168 要求 2（可达性硬判据）：从 `/settings/instance/agent-principals` 出发，
 * **只用点击**就能到达实例主体的全部操作面（详情 / 编辑 / 技能 / 删除）。
 *
 * <p>为什么单独开这份 spec：需要「页面 + 面板 + 行按钮」整条链路真实挂载，而
 * `InstanceAgentsPanel.spec.ts` 是 task-1123 的专属文件（本卡只读不写）。</p>
 *
 * <p>判据形状：按钮存在只是第一层；每一条都必须**点下去并在 teleport 到 body 的对话框里**
 * 找到对应 testid，否则「有按钮但点了没反应」会过。</p>
 */
const authState = vi.hoisted(() => ({
    isAdmin: true,
    isAuthenticated: true,
    atoms: new Set<string>(["MANAGE_AGENT_PRINCIPALS"]),
    selfPermissionsStatus: "ready" as "idle" | "loading" | "ready" | "error",
    ensureSelfPermissions: vi.fn<() => Promise<boolean>>(),
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        ensureSelfPermissions: authState.ensureSelfPermissions,
        isAuthenticated: authState.isAuthenticated,
        hasInstanceAdminCapability: authState.isAdmin,
        selfPermissionsStatus: authState.selfPermissionsStatus,
        hasInstanceAtom: (atom: string) => authState.atoms.has(atom),
    }),
}));

const configState = vi.hoisted(() => ({
    providerConnections: [] as Array<Record<string, unknown>>,
    providerConnectionsError: false,
    modelError: null as string | null,
    modelCache: { providers: {} as Record<string, unknown> },
    loadProviderConnections: vi.fn<() => Promise<void>>(async () => {}),
    fetchModels: vi.fn<() => Promise<void>>(async () => {}),
}));

vi.mock("../../../stores/config", () => ({ useConfigStore: () => configState }));

vi.mock("../../../services/providerConnectionService", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        listProviderCatalog: vi.fn<() => Promise<{ providers: unknown[] }>>(async () => ({
            providers: [],
        })),
    };
});

vi.mock("vue-sonner", () => ({
    toast: { success: vi.fn<(m: string) => void>(), error: vi.fn<(m: string) => void>() },
}));

vi.mock("../../../services/instanceResources", async (importOriginal) => {
    const actual = await importOriginal<typeof instanceResourcesModule>();
    return {
        ...actual,
        listInstanceAgents: vi.fn<typeof actual.listInstanceAgents>(),
        createInstanceAgent: vi.fn<typeof actual.createInstanceAgent>(),
        deleteInstanceAgent: vi.fn<typeof actual.deleteInstanceAgent>(),
        updateInstanceAgent: vi.fn<typeof actual.updateInstanceAgent>(),
    };
});

const skillReads = vi.hoisted(() => ({
    getAgentSkills: vi.fn<() => Promise<unknown[]>>(async () => []),
    getSkills: vi.fn<() => Promise<unknown[]>>(async () => []),
}));

const rolesRead = vi.hoisted(() => vi.fn<() => Promise<unknown[]>>(async () => []));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: { ...actual.api, ...skillReads, getAgentRoles: rolesRead },
    };
});

const guardHooks = vi.hoisted(() => ({ leave: [] as Array<() => unknown> }));
vi.mock("vue-router", () => ({
    RouterLink: {
        name: "RouterLink",
        props: { to: { type: [Object, String], required: true } },
        template: "<a><slot /></a>",
    },
    useRoute: () => ({ params: {}, query: {} }),
    useRouter: () => ({
        replace: vi.fn<() => Promise<void>>(() => Promise.resolve()),
        push: vi.fn<() => Promise<void>>(() => Promise.resolve()),
    }),
    onBeforeRouteLeave: (guard: () => unknown) => {
        guardHooks.leave.push(guard);
    },
    onBeforeRouteUpdate: (guard: () => unknown) => {
        guardHooks.leave.push(guard);
    },
}));

const mockedList = vi.mocked(listInstanceAgents);

function agent(): InstanceAgent {
    return {
        id: "agent-1",
        name: "代码评审助手",
        templateName: null,
        modelProvider: "anthropic",
        modelName: "claude-sonnet-4-5",
        allowedModels: null,
        createdAt: "2026-10-21T03:22:00Z",
        disabled: false,
        states: {
            name: "value",
            template: "absent",
            modelProvider: "value",
            modelName: "value",
            createdAt: "value",
            disabled: "value",
        },
        hooks: null,
        contextPolicy: null,
        delegationPolicy: { maxCount: 8, maxDepth: 3 },
        systemPrompt: null,
    };
}

function mountPanel() {
    return mount(InstanceAgentsPanel, {
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
}

function inBody(testid: string): HTMLElement | null {
    return document.querySelector(`[data-testid="${testid}"]`);
}

beforeEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
    authState.isAdmin = true;
    authState.isAuthenticated = true;
    authState.atoms = new Set(["MANAGE_AGENT_PRINCIPALS"]);
    authState.selfPermissionsStatus = "ready";
    authState.ensureSelfPermissions.mockResolvedValue(true);
    mockedList.mockResolvedValue({ agents: [agent()], count: 1 });
    skillReads.getAgentSkills.mockResolvedValue([]);
    skillReads.getSkills.mockResolvedValue([]);
    rolesRead.mockResolvedValue([]);
    configState.providerConnections = [];
});

describe("实例主体操作面只用点击可达（task-1168 要求 2）", () => {
    it("行上四个操作入口存在且各自带可访问名", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        for (const surface of ["details", "edit", "skills", "delete"] as const) {
            const button = wrapper.get(`[data-testid="instance-agent-${surface}-agent-1"]`);
            expect(button.attributes("title"), surface).toBeTruthy();
        }
        wrapper.unmount();
    });

    it("详情：点击行内详情 → 抽屉打开", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get('[data-testid="instance-agent-details-agent-1"]').trigger("click");
        await flushPromises();

        expect(inBody("agent-principal-detail-title")).not.toBeNull();
        wrapper.unmount();
    });

    it("编辑：点击行内编辑 → 编辑对话框打开", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get('[data-testid="instance-agent-edit-agent-1"]').trigger("click");
        await flushPromises();

        expect(inBody("instance-agents-edit-dialog")).not.toBeNull();
        wrapper.unmount();
    });

    it("技能：点击行内技能 → 技能对话框打开", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get('[data-testid="instance-agent-skills-agent-1"]').trigger("click");
        await flushPromises();

        expect(inBody("instance-agent-skills-dialog")).not.toBeNull();
        wrapper.unmount();
    });

    it("删除：点击行内删除 → 删除确认打开", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get('[data-testid="instance-agent-delete-agent-1"]').trigger("click");
        await flushPromises();

        expect(inBody("instance-agent-delete-dialog")).not.toBeNull();
        wrapper.unmount();
    });
});
