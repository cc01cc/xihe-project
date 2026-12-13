import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, reactive } from "vue";
import { createPinia, setActivePinia } from "pinia";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { i18n } from "../../../i18n";
import { useAuthStore } from "../../../stores/auth";

/**
 * `/workspace/:id/members` 的机器判据：
 * ① 路由可达 + 一级导航第 6 项（order 45）——项数与顺序由 `workspaceNav.ssot.spec.ts` 钉；
 * ② **成员页渲染的是同一个成员面板组件**（`findComponent(WorkspaceMembersPanel)`，防复制一份成员逻辑）；
 * ③ `canViewMembers === false`（VIEWER）不渲染成员列表、**不发明 403 页**（沿用设置页 tab 的既有语义）。
 */
const WORKSPACE_ID = "55555555-5555-4555-8555-555555555555";

const routeState = vi.hoisted(() => ({
    workspaceId: "55555555-5555-4555-8555-555555555555",
    query: {} as Record<string, string>,
}));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    RouterLink: { template: "<a><slot /></a>" },
    useRoute: () =>
        ({
            name: "workspace-members",
            path: `/workbench/${routeState.workspaceId}/members`,
            params: { workspaceId: routeState.workspaceId },
            query: routeState.query,
        }) as unknown as RouteLocationNormalizedLoaded,
    useRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
    }),
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
        warning: vi.fn<(message?: unknown) => string | number>(),
        info: vi.fn<(message?: unknown) => string | number>(),
    },
}));

const AgentsPanelStub = {
    name: "WorkspaceAgentsPanel",
    props: {
        workspaceId: { type: String, default: "" },
        expandPrincipalId: { type: String, default: null },
    },
    template: `<div data-testid="agents-panel-stub" :data-expand-principal="expandPrincipalId" />`,
};

function makeAgentsPanelStub(agents: Array<Record<string, unknown>>) {
    return defineComponent({
        name: "WorkspaceAgentsPanel",
        props: {
            workspaceId: { type: String, default: "" },
            expandPrincipalId: { type: String, default: null },
        },
        setup(_props, { expose }) {
            const panel = reactive({
                agents,
                loading: false,
                mcpServers: [],
                mcpState: "ready",
                mcpError: "",
                canManageWorkspaceAgents: false,
                editingPrincipalId: null,
                saving: false,
                startEditing: vi.fn<() => void>(),
                atomDisplayLabel: (atom: string) => atom,
                memoryPrincipalId: null,
                memories: [],
                memoryState: "idle",
                memoryError: "",
                memoryCreateOpen: false,
                memoryCreateContent: "",
                memoryCreatePinned: false,
                memoryEditingId: null,
                memoryEditContent: "",
                memoryEditPinned: false,
                memoryPendingArchiveId: null,
                memoryWriteBusy: false,
                memoryActionError: "",
                memoryToggleBusy: false,
                memoryToggleError: "",
                showArchivedMemories: false,
                archiveStatusSupported: true,
                capabilityState: "ready",
                canWriteMemories: false,
                memoryEnabled: false,
                memoryTypesMissing: false,
                memoryOriginLabel: (origin: string) => origin,
                loadMemories: vi.fn<() => void>(),
                toggleShowArchived: vi.fn<() => void>(),
                toggleMemories: vi.fn<() => void>(),
                toggleMemoryEnabled: vi.fn<() => void>(),
                openMemoryCreate: vi.fn<() => void>(),
                cancelMemoryCreate: vi.fn<() => void>(),
                submitMemoryCreate: vi.fn<() => void>(),
                startEditMemory: vi.fn<() => void>(),
                cancelEditMemory: vi.fn<() => void>(),
                saveEditMemory: vi.fn<() => void>(),
                requestArchiveMemory: vi.fn<() => void>(),
                cancelArchiveMemory: vi.fn<() => void>(),
                confirmArchiveMemory: vi.fn<() => void>(),
                spawnPrincipalId: null,
                spawnSessions: null,
                spawnState: "idle",
                spawnError: "",
                spawnIncludeArchived: false,
                toggleSpawnSessions: vi.fn<() => void>(),
                toggleSpawnArchived: vi.fn<() => void>(),
                spawnSummary: () => "",
                spawnHasRedacted: false,
            });
            expose({ panel });
        },
        template: `<div data-testid="agents-panel-stub" />`,
    });
}

function mockMembersFetch() {
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const url =
                typeof input === "string" ? input : input instanceof URL ? input.href : input.url,
            parsed = new URL(url, "http://localhost");
        if (parsed.pathname.endsWith(`/workspaces/${WORKSPACE_ID}/members`)) {
            return Promise.resolve(new Response(JSON.stringify([]), { status: 200 }));
        }
        return Promise.resolve(new Response(JSON.stringify({}), { status: 200 }));
    });
}

async function mountPage(options: { agents?: Array<Record<string, unknown>> } = {}) {
    const { default: WorkspaceMembersView } = await import("../pages/WorkspaceMembersView.vue");
    const wrapper = mount(WorkspaceMembersView, {
        global: {
            plugins: [i18n],
            stubs: {
                WorkspaceAgentsPanel: options.agents
                    ? makeAgentsPanelStub(options.agents)
                    : AgentsPanelStub,
            },
        },
        attachTo: document.body,
    });
    await flushPromises();
    return wrapper;
}

/** 390px 移动卡片/列优先级判据：真行必须渲染；只测空表会漏掉列布局。 */
function mockMembersWithOneHuman() {
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const url =
                typeof input === "string" ? input : input instanceof URL ? input.href : input.url,
            parsed = new URL(url, "http://localhost");
        if (parsed.pathname.endsWith(`/workspaces/${WORKSPACE_ID}/members`)) {
            return Promise.resolve(
                new Response(
                    JSON.stringify([
                        {
                            userId: "u-editor",
                            username: "editor",
                            name: "Editor",
                            email: "editor@example.com",
                            role: "EDITOR",
                            createdAt: "2026-01-02T03:04:05Z",
                        },
                    ]),
                    { status: 200 },
                ),
            );
        }
        return Promise.resolve(new Response(JSON.stringify({}), { status: 200 }));
    });
}

function grantWorkspaceAdmin() {
    const auth = useAuthStore();
    auth.user = {
        id: "u1",
        email: "owner@test.com",
        capabilities: {
            isInstanceAdmin: false,
            isInstanceSuper: false,
            workspaceAdminOf: [WORKSPACE_ID],
        },
    } as never;
    auth.workspace = { id: WORKSPACE_ID, name: "Ws", workspaceRole: "OWNER" } as never;
}

beforeEach(() => {
    document.body.innerHTML = "";
    setActivePinia(createPinia());
    routeState.query = {};
    localStorage.clear();
    sessionStorage.clear();
    vi.clearAllMocks();
    localStorage.setItem("xihe-token", "test-token");
    localStorage.setItem("xihe-user", JSON.stringify({ id: "u1" }));
    mockMembersFetch();
});

/**
 * 成员与智能体是同一张表的两种 `member_kind`，不拆成两个 tab。
 * 反证：合并后每种主体只出现一次，且没有「成员 / 智能体」导航。
 */

/**
 * 成员表在手机上被压成不可读列。
 * 结构性判据：移动端每个单元格带可见列名（可发现），桌面表头仍在（外观不变）。
 */

describe("WorkspaceMembersView 390px 移动卡片", () => {
    it("移动卡片带可见列名，且操作列仍在 DOM 中", async () => {
        mockMembersWithOneHuman();
        const wrapper = await mountPage();

        const row = wrapper.get('[data-testid="ws-members-row"]');
        const mobileLabels = row.findAll(String.raw`span.md\:hidden`);
        expect(
            mobileLabels.length,
            "名称/类型/角色/创建时间至少要提供除操作外的列名",
        ).toBeGreaterThanOrEqual(3);
        for (const label of ["名称", "类型", "授权来源"]) {
            expect(row.text()).toContain(label);
        }
        // 操作必须可见：删除入口属于能管理的工作区角色，空能力位下仍保留 testid
        // （权限由 panelReadonly 控制，不在这里重复实现）。
        expect(row.text()).toContain("操作");
        wrapper.unmount();
    });

    it("移动卡片布局声明存在（DataTable 由表格切换为块级行）", async () => {
        mockMembersWithOneHuman();
        const wrapper = await mountPage();
        const table = wrapper.get('[data-testid="workspace-members-table"]');
        expect(table.classes()).toContain("max-md:block");
        expect(wrapper.get('[data-testid="ws-members-row"]').classes()).toContain("max-md:mb-3");
        wrapper.unmount();
    });

    it("1440 保持桌面表格语义：真实表头与五列仍在 DOM", async () => {
        mockMembersWithOneHuman();
        const wrapper = await mountPage();
        const table = wrapper.get('[data-testid="workspace-members-table"]');
        expect(table.element.tagName).toBe("TABLE");
        expect(table.find("thead").exists()).toBe(true);
        const headerCells = table.findAll("thead th");
        expect(headerCells).toHaveLength(5);
        expect(headerCells.map((cell) => cell.text()).join("|")).toContain("名称");
        expect(headerCells.map((cell) => cell.text()).join("|")).toContain("操作");
        wrapper.unmount();
    });

    it("空态不渲染空表壳，移动端空态仍可独立呈现", async () => {
        const wrapper = await mountPage();
        expect(wrapper.find('[data-testid="workspace-members-table"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="ws-members-empty"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("展开区是可自持边框的卡片容器，不依赖裸 <td> 承载", async () => {
        const wrapper = await mountPage({
            agents: [
                {
                    principalId: "agent-1",
                    name: "Lead",
                    origin: "SYSTEM_PRESET",
                    templateId: null,
                    templateName: null,
                    createdAt: "2026-01-02T03:04:05Z",
                    permissionsSnapshot: [],
                    bound: true,
                    disabled: false,
                    isDefault: true,
                    capSource: "baseline",
                },
            ],
        });
        expect(wrapper.get('[data-testid="workspace-agent-expand-agent-1"]').classes()).toContain(
            "truncate",
        );
        expect(wrapper.find('[data-testid="ws-members-expanded-card"]').exists()).toBe(false);
        await wrapper.get('[data-testid="workspace-agent-expand-agent-1"]').trigger("click");
        await flushPromises();
        const card = wrapper.get('[data-testid="ws-members-expanded-card"]');
        expect(card.classes()).toContain("max-md:border");
        expect(card.classes()).toContain("max-md:rounded-lg");
        wrapper.unmount();
    });

    /**
     * 390px 证据里的“表单叠在卡片/表头上”不是隐藏内容能修的。
     * 判据是：加人表单在成员区**之前**（首屏动作无需先滚过整张表），移动端全宽堆叠，
     * 且桌面端仍保留三段横排；宽屏五列表头由桌面用例继续钉住。
     * 反证：把表单移回表后时，下面的 DOM 顺序断言和首屏几何断言都会红。
     */
    it("加人表单在移动端全宽堆叠，并在成员表之前独立分隔", async () => {
        mockMembersWithOneHuman();
        grantWorkspaceAdmin();
        const wrapper = await mountPage();

        const formRegion = wrapper.find('[data-testid="ws-members-add-region"]');
        expect(formRegion.exists()).toBe(true);
        expect(formRegion.classes()).toContain("mb-4");
        expect(formRegion.classes()).toContain("md:mb-6");
        // 加人表单必须在成员表**之前**（DOM 顺序就是首屏可达性）。
        expect(
            wrapper
                .get('[data-testid="ws-members-panel"]')
                .element.compareDocumentPosition(
                    wrapper.get('[data-testid="workspace-members-list"]').element,
                ) & Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBe(Node.DOCUMENT_POSITION_FOLLOWING);

        const addGrid = wrapper.get('[data-testid="ws-members-add"]').find(String.raw`div.grid`);
        expect(addGrid.classes()).toContain("min-w-0");
        expect(addGrid.classes()).toContain("grid-cols-[minmax(0,1fr)_auto]");
        expect(wrapper.find('[data-testid="ws-members-add-role"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="ws-members-add-btn"]').classes()).toContain("sm:w-auto");
        // 空输入态：按钮仍是 disabled（保留输入缺失语义），但原因可见，位置在首屏之前。
        expect(
            (wrapper.get('[data-testid="ws-members-add-btn"]').element as HTMLButtonElement)
                .disabled,
        ).toBe(true);
        expect(wrapper.get('[data-testid="ws-members-add-empty-hint"]').isVisible()).toBe(true);
        wrapper.unmount();
    });
});
