import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, reactive } from "vue";
import { createPinia, setActivePinia } from "pinia";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { i18n } from "../../../i18n";
import WorkspaceMembersPanel from "../components/WorkspaceMembersPanel.vue";
import { expectModalDialog } from "../../../test-utils/modalDialog";
import { useAuthStore } from "../../../stores/auth";

/**
 * PLAN-0773 M4-3（task-236）`/workspace/:id/members` 的机器判据：
 * ① 路由可达 + 一级导航第 6 项（order 45）——项数与顺序由 `workspaceNav.ssot.spec.ts` 钉；
 * ② **成员页与设置页 tab 时代渲染的是同一个组件**（`findComponent(WorkspaceMembersPanel)`，防复制一份成员逻辑）；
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

function mockMembersWithHumans(members: Array<Record<string, unknown>>) {
    return vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const url =
                typeof input === "string" ? input : input instanceof URL ? input.href : input.url,
            parsed = new URL(url, "http://localhost");
        if (parsed.pathname.endsWith(`/workspaces/${WORKSPACE_ID}/members`)) {
            return Promise.resolve(new Response(JSON.stringify(members), { status: 200 }));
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

describe("WorkspaceMembersView（M4-3 / task-236）", () => {
    it("渲染的是 WorkspaceMembersPanel 本体（同一组件，不复制成员逻辑）", async () => {
        const wrapper = await mountPage();

        expect(wrapper.find('[data-testid="workspace-members-page"]').exists()).toBe(true);
        const panel = wrapper.findComponent(WorkspaceMembersPanel);
        expect(panel.exists()).toBe(true);
        expect(panel.props("workspaceId")).toBe(WORKSPACE_ID);
        wrapper.unmount();
    });

    /**
     * task-470：管理面判据（task-414）读的是 `/me/permissions` 原子投影，但**成员页此前不加载它**
     * ——`App.vue` 启动只调 `refreshCapabilities()`（capabilities，不是 permissions），
     * 调用方全集里也没有成员页 ⇒ 真实 OWNER **直连或刷新成员页**时投影恒 null ⇒ 面板恒只读。
     * 这条钉的是「**谁负责把投影加载起来**」，不是「谁读它」——删掉 onMounted 就会红。
     */
    it("挂载即加载原子投影：成员页自己请求 /me/permissions", async () => {
        const fetchSpy = vi.spyOn(globalThis, "fetch");
        const wrapper = await mountPage();
        const urls = fetchSpy.mock.calls.map(([input]) =>
            typeof input === "string" ? input : (input as Request).url,
        );
        expect(urls.some((url) => url.includes("/me/permissions"))).toBe(true);
        wrapper.unmount();
    });

    /**
     * task-470 判据②（Lead/runtime-1 复核点）：**投影失败不得挡住列表渲染**。
     * 修只读缺口最容易顺手做出的回归是「等投影成功才渲染」⇒ 投影 500 时变白屏，
     * 那是用只读缺口换一个更重的缺陷。这里钉：投影 500 ⇒ 面板与列表照常在。
     */
    it("投影请求失败时成员面板仍渲染（fail-closed 不等于白屏）", async () => {
        const auth = (await import("../../../stores/auth")).useAuthStore();
        auth.workspace = { id: WORKSPACE_ID, name: "Ws", workspaceRole: "OWNER" } as never;
        vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
            const url = typeof input === "string" ? input : (input as Request).url;
            if (url.includes("/me/permissions")) {
                return Promise.resolve(new Response("{}", { status: 500 }));
            }
            if (url.includes(`/workspaces/${WORKSPACE_ID}/members`)) {
                return Promise.resolve(
                    new Response(JSON.stringify({ members: [] }), { status: 200 }),
                );
            }
            return Promise.resolve(new Response("{}", { status: 200 }));
        });
        const wrapper = await mountPage();
        expect(wrapper.findComponent(WorkspaceMembersPanel).exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-members-page"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("readonly 推导与设置页 tab 时代同一份：OWNER 可管理、EDITOR 只读", async () => {
        const auth = (await import("../../../stores/auth")).useAuthStore();
        let wrapper = await mountPage();
        // 工作区未解析 ⇒ undefined（面板首帧禁用表单，BL-344 语义）。
        expect(wrapper.findComponent(WorkspaceMembersPanel).props("readonly")).toBeUndefined();
        wrapper.unmount();

        // task-414：管理面的权威是 `workspace:admin` 能力位（CP CapabilitiesView.workspaceAdminOf），
        // 不再是角色名 OWNER。真实 OWNER 一定带这条能力（WS_OWNER 角色含 workspace:admin(cap)），
        // 所以夹具补上能力位才是「真实 OWNER」，只写角色名的夹具测的是已退役的特判路径。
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
        wrapper = await mountPage();
        expect(wrapper.findComponent(WorkspaceMembersPanel).props("readonly")).toBe(false);
        wrapper.unmount();

        auth.user = {
            id: "u1",
            email: "editor@test.com",
            capabilities: {
                isInstanceAdmin: false,
                isInstanceSuper: false,
                workspaceAdminOf: [],
            },
        } as never;
        auth.workspace = { id: WORKSPACE_ID, name: "Ws", workspaceRole: "EDITOR" } as never;
        wrapper = await mountPage();
        expect(wrapper.findComponent(WorkspaceMembersPanel).props("readonly")).toBe(true);
        wrapper.unmount();
    });

    it("canViewMembers=false（VIEWER）不渲染成员列表，也不发明 403 页", async () => {
        const wrapper = await mountPage();
        const auth = (await import("../../../stores/auth")).useAuthStore();
        auth.workspace = { id: WORKSPACE_ID, name: "Ws", workspaceRole: "VIEWER" } as never;
        await wrapper.vm.$nextTick();
        await flushPromises();

        expect(auth.canViewMembers).toBe(false);
        expect(wrapper.find('[data-testid="workspace-members-list"]').exists()).toBe(false);
        // 不发明 403 页：除页壳标题外没有任何「无权」面。
        expect(wrapper.text()).not.toContain("403");
        wrapper.unmount();
    });
});

/**
 * task-1410 N1（用户 2026-11-28 裁 (a)）：成员与智能体是同一张表的两种 `member_kind`，
 * 不再拆成两个 tab。反证：合并后每种主体只出现一次，且没有「成员 / 智能体」导航。
 */
describe("合并的成员列表（task-1410 N1）", () => {
    it("没有两个 tab，人类与智能体面板同屏挂在同一份列表下", async () => {
        const wrapper = await mountPage();

        expect(wrapper.find('[data-testid="members-tab-members"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="members-tab-agents"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-members-list"]').exists()).toBe(true);
        // 一套真相：人类面板与智能体面板各挂一次（不复制第二份状态）。
        expect(wrapper.findAllComponents(WorkspaceMembersPanel)).toHaveLength(1);
        expect(wrapper.findAll('[data-testid="agents-panel-stub"]')).toHaveLength(1);
        // 空表也由 DataTable 提供列定义（task-1561 已删除外层手写表头）。
        expect(wrapper.find('[data-testid="ws-members-empty"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("?agent=<pid>（task-1409 深链新落点）把该主体交给智能体面板展开", async () => {
        routeState.query = { agent: "principal-123" };
        const wrapper = await mountPage();

        expect(
            wrapper.get('[data-testid="agents-panel-stub"]').attributes("data-expand-principal"),
        ).toBe("principal-123");
        wrapper.unmount();
    });

    it("按 origin 把系统预设主体显示为系统守卫，与概览口径一致（WUI-056）", async () => {
        const wrapper = await mountPage({
            agents: [
                {
                    principalId: "guard-context",
                    name: "ContextGuard",
                    origin: "SYSTEM_PRESET",
                    templateId: "guard-template",
                    templateName: "System guard",
                    createdAt: "2026-01-02T03:04:05Z",
                    permissionsSnapshot: [],
                    bound: true,
                    disabled: false,
                },
                {
                    principalId: "agent-worker",
                    name: "Worker",
                    origin: "USER",
                    templateId: null,
                    templateName: "Worker template",
                    createdAt: "2026-01-02T03:04:05Z",
                    permissionsSnapshot: [],
                    bound: true,
                    disabled: false,
                },
            ],
        });

        const guardKind = wrapper.get('[data-testid="workspace-members-kind-agent:guard-context"]');
        const agentKind = wrapper.get('[data-testid="workspace-members-kind-agent:agent-worker"]');
        expect(guardKind.attributes("data-kind")).toBe("guard");
        expect(guardKind.text()).toBe(i18n.global.t("workspace.overviewGuardCount"));
        expect(agentKind.attributes("data-kind")).toBe("agent");
        expect(agentKind.text()).toBe(i18n.global.t("orgMembers.kindAgent"));
        wrapper.unmount();
    });
});

describe("成员列表读面与移除（迁移自旧 WorkspaceMembersPanel.spec）", () => {
    it("列表渲染人类身份字段与角色，加人表单不再重复渲染列表", async () => {
        mockMembersWithHumans([
            {
                userId: "u-owner",
                username: "owner",
                name: "Owner",
                email: "owner@example.com",
                role: "OWNER",
                createdAt: "2026-01-02T03:04:05Z",
            },
            {
                userId: "u-editor",
                username: "editor",
                name: "Editor",
                email: "editor@example.com",
                role: "EDITOR",
                createdAt: "2026-01-03T03:04:05Z",
            },
        ]);
        const wrapper = await mountPage();

        expect(wrapper.findAll('[data-testid="ws-members-row"]')).toHaveLength(2);
        expect(wrapper.text()).toContain("owner");
        expect(wrapper.text()).toContain("editor@example.com");
        expect(wrapper.findComponent(WorkspaceMembersPanel).text()).not.toContain(
            "editor@example.com",
        );
        wrapper.unmount();
    });

    it("权限列使用授权来源语义，不再出现权限角色词", async () => {
        mockMembersWithHumans([
            {
                userId: "u-owner",
                username: "owner",
                name: "Owner",
                email: "owner@example.com",
                role: "OWNER",
                createdAt: "2026-01-02T03:04:05Z",
            },
            {
                userId: "u-editor",
                username: "editor",
                name: "Editor",
                email: "editor@example.com",
                role: "EDITOR",
                createdAt: "2026-01-03T03:04:05Z",
            },
        ]);
        const wrapper = await mountPage();
        const text = wrapper.text();

        expect(text).toContain("授权来源");
        expect(text).not.toContain("工作区角色");
        expect(text).not.toContain("调整角色");
        expect(text).not.toContain("角色已更新");
        wrapper.unmount();
    });

    it("加载态显示成员加载文案，不先渲染空态或表格", async () => {
        vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
            const url =
                    typeof input === "string"
                        ? input
                        : input instanceof URL
                          ? input.href
                          : input.url,
                parsed = new URL(url, "http://localhost");
            if (parsed.pathname.endsWith(`/workspaces/${WORKSPACE_ID}/members`)) {
                return new Promise<Response>(() => {});
            }
            return Promise.resolve(new Response(JSON.stringify({}), { status: 200 }));
        });
        const wrapper = await mountPage();

        const busy = wrapper.get('[aria-busy="true"]');
        expect(busy.text()).toContain(i18n.global.t("workspace.membersLoading"));
        expect(wrapper.find('[data-testid="workspace-members-table"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="ws-members-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("列表错误显示本地化主文案与稳定错误码，不泄露后端 detail", async () => {
        vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
            const url =
                    typeof input === "string"
                        ? input
                        : input instanceof URL
                          ? input.href
                          : input.url,
                parsed = new URL(url, "http://localhost");
            if (parsed.pathname.endsWith(`/workspaces/${WORKSPACE_ID}/members`)) {
                return Promise.resolve(
                    new Response(
                        JSON.stringify({
                            status: 500,
                            code: "WORKSPACE_INTERNAL",
                            detail: "SQLSTATE 42P01 backend exploded",
                        }),
                        { status: 500, headers: { "Content-Type": "application/problem+json" } },
                    ),
                );
            }
            return Promise.resolve(new Response(JSON.stringify({}), { status: 200 }));
        });
        const wrapper = await mountPage();

        const error = wrapper.get('[data-testid="ws-members-error"]');
        expect(error.text()).toContain(i18n.global.t("workspace.membersLoadFailed"));
        expect(wrapper.get('[data-testid="ws-members-error-code"]').text()).toContain(
            "WORKSPACE_INTERNAL",
        );
        expect(wrapper.text()).not.toContain("SQLSTATE 42P01 backend exploded");
        wrapper.unmount();
    });

    it("非 ApiError 的英文异常不得成为列表主文案", async () => {
        vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
            const url =
                    typeof input === "string"
                        ? input
                        : input instanceof URL
                          ? input.href
                          : input.url,
                parsed = new URL(url, "http://localhost");
            if (parsed.pathname.endsWith(`/workspaces/${WORKSPACE_ID}/members`)) {
                return Promise.reject(
                    new Error("Backend exploded: permission denied for table members"),
                );
            }
            return Promise.resolve(new Response(JSON.stringify({}), { status: 200 }));
        });
        const wrapper = await mountPage();

        const error = wrapper.get('[data-testid="ws-members-error"]');
        expect(error.text()).toContain(i18n.global.t("workspace.membersLoadFailed"));
        expect(wrapper.text()).not.toContain("Backend exploded");
        expect(wrapper.find('[data-testid="ws-members-error-code"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("唯一所有者行不渲染空角色选择器，移除入口禁用并给出原因", async () => {
        mockMembersWithHumans([
            {
                userId: "u-owner",
                username: "owner",
                name: "Owner",
                email: "owner@example.com",
                role: "OWNER",
                createdAt: "2026-01-02T03:04:05Z",
            },
        ]);
        grantWorkspaceAdmin();
        const wrapper = await mountPage();
        const ownerRow = wrapper.get('[data-testid="ws-members-row"]');

        expect(ownerRow.findAll('[data-slot="select-trigger"]')).toHaveLength(0);
        const removeButton = ownerRow.get('[data-testid="ws-members-remove-u-owner"]');
        expect(removeButton.attributes("disabled")).toBeDefined();
        expect(removeButton.attributes("title")).toBe(i18n.global.t("workspace.membersLastOwner"));
        wrapper.unmount();
    });

    it("非最后一名 OWNER 的移除按钮保持可用", async () => {
        mockMembersWithHumans([
            {
                userId: "u-owner-1",
                username: "owner1",
                name: "Owner One",
                email: "owner1@example.com",
                role: "OWNER",
                createdAt: "2026-01-02T03:04:05Z",
            },
            {
                userId: "u-owner-2",
                username: "owner2",
                name: "Owner Two",
                email: "owner2@example.com",
                role: "OWNER",
                createdAt: "2026-01-03T03:04:05Z",
            },
        ]);
        grantWorkspaceAdmin();
        const wrapper = await mountPage();

        const removeButtons = wrapper.findAll('[data-testid^="ws-members-remove-"]');
        expect(removeButtons).toHaveLength(2);
        for (const button of removeButtons) {
            expect(button.attributes("disabled")).toBeUndefined();
        }
        wrapper.unmount();
    });

    it("人类成员行不再提供角色改写入口", async () => {
        mockMembersWithHumans([
            {
                userId: "u-editor",
                username: "editor",
                name: "Editor",
                email: "editor@example.com",
                role: "EDITOR",
                createdAt: "2026-01-03T03:04:05Z",
            },
        ]);
        grantWorkspaceAdmin();
        const wrapper = await mountPage();
        const row = wrapper.get('[data-testid="ws-members-row"]');

        expect(
            row.find('[data-testid^="ws-members-role-"]').exists(),
            "人类行不得再有角色下拉",
        ).toBe(false);
        expect(row.text()).toContain("—");
        wrapper.unmount();
    });

    it("移除入口保持中性，确认弹窗承担危险视觉并调用删除接口", async () => {
        const fetchSpy = mockMembersWithHumans([
            {
                userId: "u-editor",
                username: "editor",
                name: "Editor",
                email: "editor@example.com",
                role: "EDITOR",
                createdAt: "2026-01-03T03:04:05Z",
            },
        ]);
        grantWorkspaceAdmin();
        const wrapper = await mountPage();
        const rowRemove = wrapper.get('[data-testid="ws-members-remove-u-editor"]');

        expect(rowRemove.attributes("data-variant")).toBe("outline");
        expect(rowRemove.text()).toBe(i18n.global.t("workspace.membersRemove"));
        await rowRemove.trigger("click");
        await flushPromises();

        expectModalDialog(
            "ws-members-remove-confirm",
            "alertdialog",
            i18n.global.t("workspace.membersRemoveTitle"),
        );
        const confirm = document.body.querySelector(
            '[data-testid="ws-members-remove-btn"]',
        ) as HTMLButtonElement | null;
        expect(confirm?.getAttribute("data-variant")).toBe("destructive");
        confirm?.click();
        await flushPromises();

        const deleteCall = fetchSpy.mock.calls.find(([, init]) => init?.method === "DELETE");
        expect(deleteCall).toBeDefined();
        const deleteInput = deleteCall?.[0];
        const deleteUrl = String(
            typeof deleteInput === "string"
                ? deleteInput
                : deleteInput instanceof URL
                  ? deleteInput.href
                  : deleteInput?.url,
        );
        expect(deleteUrl).toContain(`/workspaces/${WORKSPACE_ID}/members/u-editor`);
        wrapper.unmount();
    });
});

describe("成员空态的可执行下一步（task-1953）", () => {
    it("有管理权限时只给一个主行动，点击后焦点落到既有加人输入", async () => {
        const auth = (await import("../../../stores/auth")).useAuthStore();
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
        const wrapper = await mountPage();
        const empty = wrapper.get('[data-testid="ws-members-empty"]');
        const actions = empty.findAll('[data-testid="ws-members-empty-action"]');
        expect(actions).toHaveLength(1);
        expect(actions[0].text()).toContain("添加第一个成员");
        expect(empty.text()).toContain("还没有成员");

        const input = wrapper.get('[data-testid="ws-members-add-input"]');
        Object.defineProperty(input.element, "scrollIntoView", {
            value: vi.fn<() => void>(),
            configurable: true,
        });
        expect((input.element as HTMLInputElement).disabled).toBe(false);
        expect(actions[0].attributes("type")).toBe("button");
        await actions[0].trigger("click");
        expect(document.activeElement).toBe(input.element);
        wrapper.unmount();
    });

    it("确定只读时不伪造按钮，只显示权限原因", async () => {
        const auth = (await import("../../../stores/auth")).useAuthStore();
        auth.user = {
            id: "u1",
            email: "editor@test.com",
            capabilities: {
                isInstanceAdmin: false,
                isInstanceSuper: false,
                workspaceAdminOf: [],
            },
        } as never;
        auth.workspace = { id: WORKSPACE_ID, name: "Ws", workspaceRole: "EDITOR" } as never;
        const wrapper = await mountPage();
        const empty = wrapper.get('[data-testid="ws-members-empty"]');
        expect(empty.find('[data-testid="ws-members-empty-action"]').exists()).toBe(false);
        expect(empty.get('[data-testid="ws-members-empty-readonly"]').text()).toContain(
            "仅工作区所有者可以管理成员",
        );
        expect(document.activeElement).not.toBe(
            wrapper.get('[data-testid="ws-members-add-input"]').element,
        );
        wrapper.unmount();
    });

    it("权限尚未解析时显示读取状态，不把未知当成只读或无权", async () => {
        const wrapper = await mountPage();
        const empty = wrapper.get('[data-testid="ws-members-empty"]');
        expect(empty.find('[data-testid="ws-members-empty-action"]').exists()).toBe(false);
        expect(empty.find('[data-testid="ws-members-empty-readonly"]').exists()).toBe(false);
        expect(empty.find('[data-testid="ws-members-empty-permissions"]').text()).toContain(
            i18n.global.t("common.loading"),
        );
        const input = wrapper.get('[data-testid="ws-members-add-input"]');
        expect((input.element as HTMLInputElement).disabled).toBe(true);
        expect(document.activeElement).not.toBe(input.element);
        wrapper.unmount();
    });
});

/**
 * task-1897 / 390px P1-1：成员表在手机上被压成不可读列。
 * 结构性判据：移动端每个单元格带可见列名（可发现），桌面表头仍在（外观不变）。
 */
describe("WorkspaceMembersView 390px 移动卡片（P1-1）", () => {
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
     * task-1942：390px 证据里的“表单叠在卡片/表头上”不是隐藏内容能修的。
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
        // task-1942：加人表单必须在成员表**之前**（DOM 顺序就是首屏可达性）。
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
