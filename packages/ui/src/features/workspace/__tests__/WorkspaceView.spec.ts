import { describe, it, expect, afterEach, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { setActivePinia, createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import WorkspaceView from "../pages/WorkspaceView.vue";
import MobileChatSheet from "../components/MobileChatSheet.vue";
import { useSessionStore } from "../../../stores/session";
import { useWorkspaceStore } from "../stores/workspace";
import { api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import {
    clearAllTabWorkspaceViews,
    patchTabSessionView,
} from "../../../composables/useTabWorkspaceView";
import { __resetWorkspaceRuntimeLayoutForTests } from "../components/workbench/useWorkbenchLayoutState";
// **真实全局 i18n** —— `stores/session.ts#createSession` 的默认标题读
// 的是 `i18n.global`（store 没有组件实例），本文件下方那个局部 `createI18n` 不参与求值。
import { i18n as globalI18n } from "../../../i18n";

/** 候选读面是模块级 `request`（不是 `api.*`），必须单独 mock。 */
const requestMock = vi.hoisted(() =>
    vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
);
const routeState = vi.hoisted(() => ({
    name: "workbench-session" as string,
    params: { workspaceId: "workspace-1" } as Record<string, string | undefined>,
    path: "/workbench/workspace-1",
    query: {} as Record<string, string>,
}));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    // 页面身份只由路由参数决定。`mountView` 会把测试当前的 currentSession
    // 显式写进 `sessionId` 参数，模拟真实会话 URL；工作区根页用例则显式不写该参数。
    useRoute: () => routeState,
    useRouter: () => ({
        push: async (target: Parameters<Router["push"]>[0]) => {
            const path =
                typeof target === "string"
                    ? target
                    : typeof target.path === "string"
                      ? target.path
                      : "";
            if (path) routeState.path = path;
            const sessionMatch = /\/workbench\/([^/]+)\/session\/([^/?#]+)/.exec(path);
            if (sessionMatch) {
                routeState.name = "workbench-session";
                routeState.params = {
                    workspaceId: sessionMatch[1],
                    sessionId: sessionMatch[2],
                };
                routeState.path = path;
            }
        },
        replace: async (target: Parameters<Router["replace"]>[0]) => {
            const path =
                typeof target === "string"
                    ? target
                    : typeof target.path === "string"
                      ? target.path
                      : "";
            if (path) routeState.path = path;
        },
    }),
    // 整模块 mock 必须补齐 useDraftLeaveGuard 注册的两条守卫钩子
    // （AgentPrincipalDetailDrawer → useDraftLeaveGuard.ts:71/77 读它们），
    // 缺导出时用例报 `No "onBeforeRouteLeave" export is defined on the "vue-router" mock`。
    onBeforeRouteLeave: () => undefined,
    onBeforeRouteUpdate: () => undefined,
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: requestMock,
        api: {
            ...actual.api,
            getSessions: vi.fn<typeof apiModule.api.getSessions>(),
            createSession: vi.fn<typeof apiModule.api.createSession>(),
            getWorkspaceAgents: vi.fn<typeof apiModule.api.getWorkspaceAgents>(),
            getAgentTemplates: vi.fn<typeof apiModule.api.getAgentTemplates>(),
            createAgentPrincipal: vi.fn<typeof apiModule.api.createAgentPrincipal>(),
            // 创建入口由 CP 能力投影驱动（缺这个 mock 会 fail-closed 到禁用）。
            getSelfPermissions: vi.fn<typeof apiModule.api.getSelfPermissions>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);

const SESSION_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    SESSION_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

const globalCopy = (key: string): string => globalI18n.global.t(key, {}, { locale: "en" });

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            // RunGroupHeader's audit action reads this key; the fixture used to omit it and the
            // checked-mount hook then reported a bare key for every test in this file.
            auditPanels: {
                sessionTitle: globalCopy("auditPanels.sessionTitle"),
            },
            common: {
                files: globalCopy("common.files"),
                openChat: globalCopy("common.openChat"),
                retry: globalCopy("common.retry"),
                loading: globalCopy("common.loading"),
            },
            chat: {
                titleChat: globalCopy("chat.titleChat"),
            },
            errors: {
                technicalDetail: globalCopy("errors.technicalDetail"),
                errorCodeLabel: globalCopy("errors.errorCodeLabel"),
            },
            files: {
                titleFiles: globalCopy("files.titleFiles"),
            },
            sidebar: {
                newChat: globalCopy("sidebar.newChat"),
                groupSessionsLoading: globalCopy("sidebar.groupSessionsLoading"),
                emptyNoSession: { title: globalCopy("sidebar.emptyNoSession.title") },
            },
            validation: {
                principalNameRequired: globalCopy("validation.principalNameRequired"),
            },
            workspaceAgents: {
                noDefaultHint: globalCopy("workspaceAgents.noDefaultHint"),
            },
            workspace: {
                panelCode: "Code",
                panelChanges: "Changes",
                panelMonitor: "Monitor",
                panelFiles: globalCopy("workspace.panelFiles"),
                panelMembers: globalCopy("workspace.panelMembers"),
                panelAgents: globalCopy("workspace.panelAgents"),
                panelSessionConfig: globalCopy("workspace.panelSessionConfig"),
                panelScratchpad: globalCopy("workspace.panelScratchpad"),
                panelDelegation: globalCopy("workspace.panelDelegation"),
                panelPickerTitle: globalCopy("workspace.panelPickerTitle"),
                panelPickerSearch: globalCopy("workspace.panelPickerSearch"),
                panelPickerHint: globalCopy("workspace.panelPickerHint"),
                panelPickerOpenGroup: globalCopy("workspace.panelPickerOpenGroup"),
                panelPickerSettingsTitle: globalCopy("workspace.panelPickerSettingsTitle"),
                panelPickerSettingsGroup: globalCopy("workspace.panelPickerSettingsGroup"),
                chatHeader: "Workspace chat",
                noSession: "No active session",
                noWorkspaceTitle: globalCopy("workspace.noWorkspaceTitle"),
                noWorkspaceBody: globalCopy("workspace.noWorkspaceBody"),
                noWorkspaceCreate: globalCopy("workspace.noWorkspaceCreate"),
                noWorkspaceFootnote: globalCopy("workspace.noWorkspaceFootnote"),
                tabChatFallback: "Chat",
                environmentState: globalCopy("workspace.environmentState"),
                environmentLoading: globalCopy("workspace.environmentLoading"),
                overviewEnvironmentUnavailable: globalCopy(
                    "workspace.overviewEnvironmentUnavailable",
                ),
                overviewExecutionModeLine: globalCopy("workspace.overviewExecutionModeLine"),
                overviewNoDescription: globalCopy("workspace.overviewNoDescription"),
                overviewEditEntry: globalCopy("workspace.overviewEditEntry"),
                overviewSeeDetail: globalCopy("workspace.overviewSeeDetail"),
                overviewMembersHeading: globalCopy("workspace.overviewMembersHeading"),
                overviewMembersHidden: globalCopy("workspace.overviewMembersHidden"),
                overviewSessionsHeading: globalCopy("workspace.overviewSessionsHeading"),
                overviewRecentSessions: globalCopy("workspace.overviewRecentSessions"),
                overviewRecentSessionsHint: globalCopy("workspace.overviewRecentSessionsHint"),
                overviewRecentSessionsEmpty: globalCopy("workspace.overviewRecentSessionsEmpty"),
                overviewRecentSessionsLoadFailed: globalCopy(
                    "workspace.overviewRecentSessionsLoadFailed",
                ),
                overviewRecentSessionsUpdated: globalCopy(
                    "workspace.overviewRecentSessionsUpdated",
                ),
                overviewSessionNoHistory: globalCopy("workspace.overviewSessionNoHistory"),
                overviewLoadFailed: globalCopy("workspace.overviewLoadFailed"),
                overviewSessionTimeUnknown: "Time unknown",
                createSession: "New chat",
                // 新建会话的默认标题（`stores/session.ts#createSession` 的默认参数）。
                sessionDefaultTitle: "Untitled session",
                usageCostUnmapped: globalI18n.global.t(
                    "workspace.usageCostUnmapped",
                    {},
                    { locale: "en" },
                ),
                usageCostNoteNoTokenCounts: "no token counts",
                usageCostNoteNoPricing: "model not in pricing config",
                usageCostNoteUnknown: "No cost explanation",
                usageSourceReal: globalI18n.global.t(
                    "workspace.usageSourceReal",
                    {},
                    { locale: "en" },
                ),
                usageSourceEstimated: "Estimated",
                usageSourceFallback: "Usage fallback",
                chooseAgentTitle: "Choose an Agent",
                chooseAgentLabel: "Choose Agent",
                chooseAgentPlaceholder: "Select Agent",
                chooseAgentEmpty: globalCopy("workspace.chooseAgentEmpty"),
                agentCandidatesTitle: globalCopy("workspace.agentCandidatesTitle"),
                agentCandidatesHint: globalCopy("workspace.agentCandidatesHint"),
                agentCandidatesCreateLink: globalCopy("workspace.agentCandidatesCreateLink"),
                agentCandidatesLoading: globalCopy("workspace.agentCandidatesLoading"),
                agentCandidatesForbidden: globalCopy("workspace.agentCandidatesForbidden"),
                agentCandidatesFailed: globalCopy("workspace.agentCandidatesFailed"),
                agentCandidatesEmpty: globalCopy("workspace.agentCandidatesEmpty"),
                agentCandidateDisabled: globalCopy("workspace.agentCandidateDisabled"),
                agentCandidateUnbindable: globalCopy("workspace.agentCandidateUnbindable"),
                agentCapExceedsActor: globalCopy("workspace.agentCapExceedsActor"),
                noBoundAgent: "No bound Agent",
                noEnabledAgent: "The bound Agents are disabled",
                noDefaultAgent: "This Workspace has no default TO Agent yet",
                viewerReadOnly: globalCopy("workspace.viewerReadOnly"),
                blankTab: globalCopy("workspace.blankTab"),
                createSessionWithoutAgent: "Create without an Agent",
                openAgentManagement: "Open Agent management",
                agentSessionMissingDefault: globalCopy("workspace.agentSessionMissingDefault"),
                agentSessionChooseAction: globalCopy("workspace.agentSessionChooseAction"),
                openProviderSettings: globalCopy("workspace.openProviderSettings"),
                providerNoticeMissingConnection: globalCopy(
                    "workspace.providerNoticeMissingConnection",
                ),
                providerNoticeAmbiguousConnection: globalCopy(
                    "workspace.providerNoticeAmbiguousConnection",
                ),
                providerNoticeProfileConflict: globalCopy(
                    "workspace.providerNoticeProfileConflict",
                ),
                providerNoticeDefaultAgentMissing: globalCopy(
                    "workspace.providerNoticeDefaultAgentMissing",
                ),
                providerNoticeMemberHint: globalCopy("workspace.providerNoticeMemberHint"),
                providerNoticeAdminPath: globalCopy("workspace.providerNoticeAdminPath"),
                providerNoticeMemberPath: globalCopy("workspace.providerNoticeMemberPath"),
                providerNoticeCopyPath: globalCopy("workspace.providerNoticeCopyPath"),
                providerNoticeCopied: globalCopy("workspace.providerNoticeCopied"),
                providerNoticeViewRole: globalCopy("workspace.providerNoticeViewRole"),
                openMyModelSettings: globalCopy("workspace.openMyModelSettings"),
                requestProviderAdminAction: globalCopy("workspace.requestProviderAdminAction"),
                returnToWorkspaceOverview: globalCopy("workspace.returnToWorkspaceOverview"),
                agentLoadFailed: "Failed to load Agents",
                agentManagement: "Agent management",
                activeAgent: "Active Agent",
                agentManagementDescription: "Manage Workspace Agents",
                boundAgents: "Bound Agents",
                refreshAgents: "Refresh",
                loadingAgents: "Loading Agents",
                noAgentCapabilities: "No tool permissions",
                defaultAgentTemplate: "Default template",
                unbindAgent: "Unbind",
                editAgentCap: "Edit cap",
                createAgentPrincipal: "Create Agent",
                agentName: "Agent name",
                agentCreatePermissionNote: "CREATE_ACCOUNT required",
                agentCapNote: "Choose cap",
                bindAgent: "Bind Agent",
                saveAgentCap: "Save cap",
                agentActionRead: "Read",
                agentActionWrite: "Write",
                agentActionDelete: "Delete",
                agentActionExec: "Execute",
                agentActionNetwork: "Network",
                agentActionCredential: "Credential",
                agentResourceFor: "Resource for {action}",
                agentCreatedUnbound: "Created but unbound",
                agentBindFailed: "Bind failed",
                agentCreateFailed: "Create failed",
                agentSaveFailed: "Save failed",
                agentUnbindFailed: "Unbind failed",
                confirmAgentUnbind: "Confirm unbind",
                cancel: "Cancel",
                closePanel: "Close",
                // 主列行尾右栏开合图标 + 右栏「+」/空态文案。
                dockToggleOpen: "Expand the right panel",
                dockToggleClose: "Collapse the right panel",
                containerPlusNew: "New tab: choose a panel type",
                dockTabOpen: "Open",
                dockEmptyHint: "No panels are open yet. Use + above to pick one.",
                tabClose: globalCopy("workspace.tabClose"),
                containerTabsLabelMain: globalCopy("workspace.containerTabsLabelMain"),
                containerMain: globalCopy("workspace.containerMain"),
                containerTabsLabelRight: globalCopy("workspace.containerTabsLabelRight"),
                containerRight: globalCopy("workspace.containerRight"),
                dockTabs: globalCopy("workspace.dockTabs"),
                dockResize: globalCopy("workspace.dockResize"),
                dockFocusExpand: globalCopy("workspace.dockFocusExpand"),
                dockFocusHint: globalCopy("workspace.dockFocusHint"),
                expandFiles: "Expand the file tree",
                collapseFiles: "Collapse the file tree",
                toggleCode: "Toggle the code panel",
                toggleDiff: "Toggle the changes panel",
                toggleMonitor: "Toggle the monitor panel",
                membersEntryLabel: globalCopy("workspace.membersEntryLabel"),
                membersEntryLabelWithMentions: globalCopy(
                    "workspace.membersEntryLabelWithMentions",
                ),
                toolbarMore: globalCopy("workspace.toolbarMore"),
                sseReconnectingTitle: globalCopy("workspace.sseReconnectingTitle"),
                sseReconnectingHint: globalCopy("workspace.sseReconnectingHint"),
                agentPermissionLoading: globalCopy("workspace.agentPermissionLoading"),
                agentTemplateChoice: globalCopy("workspace.agentTemplateChoice"),
                agentDefaultModelProvider: globalCopy("workspace.agentDefaultModelProvider"),
                agentModelProviderPlaceholder: globalCopy(
                    "workspace.agentModelProviderPlaceholder",
                ),
                agentDefaultModelName: globalCopy("workspace.agentDefaultModelName"),
                agentModelNamePlaceholder: globalCopy("workspace.agentModelNamePlaceholder"),
                agentAllowedModels: globalCopy("workspace.agentAllowedModels"),
                agentAllowedModelAdd: globalCopy("workspace.agentAllowedModelAdd"),
                agentAllowedModelsHint: globalCopy("workspace.agentAllowedModelsHint"),
                agentCapSnapshotHint: globalCopy("workspace.agentCapSnapshotHint"),
            },
            workspaceNav: {
                breadcrumbLabel: globalCopy("workspaceNav.breadcrumbLabel"),
                overview: globalCopy("workspaceNav.overview"),
            },
            orgMembers: {
                kindHuman: globalCopy("orgMembers.kindHuman"),
                kindAgent: globalCopy("orgMembers.kindAgent"),
            },
            workspacePicker: {
                workbenchSubtitle: globalCopy("workspacePicker.workbenchSubtitle"),
            },
        },
    },
});

const stubs = {
    ChatPanel: {
        emits: ["open-context-panel"],
        template:
            '<div data-testid="chat-panel-stub"><button data-testid="chat-open-context" @click="$emit(\'open-context-panel\')" /></div>',
    },
    SessionContextPanel: {
        props: { sessionId: { type: String, default: null } },
        template: '<div data-testid="session-context-panel-stub" />',
    },
    FileEditor: { template: '<div data-testid="file-editor-stub" />' },
    // The collapse control lives in the file-tree panel head, so the stub
    // exposes it with the same id the old toolbar button had.
    FileTreePanel: {
        emits: ["collapse"],
        template: `<div data-testid="file-tree-stub"><button data-testid="workspace-toolbar-toggle-tree" @click="$emit('collapse')" /></div>`,
    },
    WorkspaceChangesPanel: { template: '<div data-testid="changes-panel-stub" />' },
    SessionMonitorPanel: { template: '<div data-testid="session-monitor-stub" />' },
};

/**
 * **本文件所有挂载都必须经此函数登记**，`afterEach` 统一 `unmount()`。
 *
 * <p>原因与 `WorkspaceWorkbench.spec.ts:130-172` 同一根因：布局持久化是 250 ms 合并写入
 * （`createWorkspaceLayoutWriter`，`WorkspaceWorkbench.vue:179-187` 的 deep watch → `schedule`）。
 * 不卸载的实例会把 pending timer 活到下一条用例里落地，用**上一条用例**的几何（比如它开过的
 * `code`/`changes` 页签）覆盖下一条用例刚种下的固定布局 —— 期望 `dockTabs:[files,monitor]`，
 * 实测被追加 `code`（或 `changes`）。</p>
 *
 * <p>卸载会把 pending 值 flush 在本用例内（`WorkspaceWorkbench.vue:206` 的 `onBeforeUnmount`），
 * 下一条用例的 `beforeEach` 里的 `localStorage.clear()` 就能清掉它。</p>
 */
const mountedWrappers: VueWrapper[] = [];

function mountView(options: { sessionId?: string | null } = {}): VueWrapper {
    const routedSessionId =
        options.sessionId !== undefined ? options.sessionId : useSessionStore().currentSessionId;
    routeState.name = "workbench-session";
    routeState.params = {
        workspaceId: "workspace-1",
        ...(routedSessionId ? { sessionId: routedSessionId } : {}),
    };
    routeState.path = routedSessionId
        ? `/workbench/workspace-1/session/${routedSessionId}`
        : "/workbench/workspace-1";
    const wrapper = mount(WorkspaceView, { global: { plugins: [i18n], stubs } });
    mountedWrappers.push(wrapper);
    return wrapper;
}

/**
 * 打开右栏面板的**唯一入口** —— 主列行尾开合图标 `workspace-dock-toggle` →
 * 右栏页签行「+」→ 类型项 `dock-reopen-item-<id>`。没有第二套工具栏图标。
 * 幂等：已开就只选中。
 */
async function openPanel(wrapper: VueWrapper, id: string): Promise<void> {
    const toggle = wrapper.get('[data-testid="workspace-dock-toggle"]');
    if (toggle.attributes("aria-pressed") !== "true") await toggle.trigger("click");
    await settle();
    const tab = wrapper.find(`[data-testid="dock-tab-${id}"]`);
    if (tab.exists()) {
        await tab.trigger("click");
    } else {
        await wrapper.get('[data-testid="workspace-container-plus-right"]').trigger("click");
        await wrapper.get(`[data-testid="dock-panel-picker-tile-${id}"]`).trigger("click");
    }
    await settle();
    await flushPromises();
}

async function settle() {
    await nextTick();
    await nextTick();
}

/**
 * 显式「开右栏 + 断言树本体渲染」的用例必须跑在**宽档视口**。
 *
 * <p>jsdom 默认 1024：右栏一开就吃掉 360，主列低于舒适线 ⇒ 挤压模型让树让位（`squeeze.treeYielded`
 * ⇒ `effectiveTreeCollapsed` 为 true），于是面板体渲染成 rail 而不是树。那是**视口**的决定，
 * 不是 fold 判据要测的东西；把它们混在一起，判据就成了「当前挤压阈值色不色」的测量仪
 * （挤压阈值可能继续调整）。</p>
 */
async function withWideViewport(run: () => Promise<void>): Promise<void> {
    const previousWidth = window.innerWidth;
    window.innerWidth = 1920;
    window.dispatchEvent(new Event("resize"));
    try {
        await run();
    } finally {
        window.innerWidth = previousWidth;
        window.dispatchEvent(new Event("resize"));
    }
}

beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    clearAllTabWorkspaceViews();
    __resetWorkspaceRuntimeLayoutForTests();
    localStorage.setItem("xihe-token", "mock-token");
    localStorage.setItem("xihe-user", JSON.stringify({ id: "user-1", email: "test@xihe.local" }));
    sessionStorage.setItem(
        "xihe-workspace",
        JSON.stringify({ id: "workspace-1", name: "Mock Workspace", ownerId: "user-1" }),
    );
    setActivePinia(createPinia());
    mockedApi.getSessions.mockResolvedValue({
        sessions: [
            {
                id: SESSION_A,
                title: "A",
                createdAt: new Date().toISOString(),
                updatedAt: new Date().toISOString(),
                workspaceId: "workspace-1",
                archived: false,
            },
            {
                id: SESSION_B,
                title: "B",
                createdAt: new Date().toISOString(),
                updatedAt: new Date().toISOString(),
                workspaceId: "workspace-1",
                archived: false,
            },
        ],
    });
    mockedApi.getWorkspaceAgents.mockResolvedValue([]);
    requestMock.mockReset();
    requestMock.mockResolvedValue({ agents: [], bindableCandidates: [] });
    mockedApi.getSelfPermissions.mockResolvedValue({
        userId: "user-1",
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: [
            {
                workspaceId: "workspace-1",
                workspaceAdmin: true,
                permissions: [{ actionClass: "MANAGE_WORKSPACE_AGENTS", resource: "workspace-1" }],
            },
        ],
    } as never);
    mockedApi.getAgentTemplates.mockImplementation(async (layer) => ({
        layer,
        workspaceId: layer === "workspace" ? "workspace-1" : null,
        templates:
            layer === "user"
                ? [
                      {
                          id: "template-1",
                          name: "Stored template",
                          systemPrompt: "Frozen prompt",
                          toolMode: "workspace",
                          presetId: "preset-1",
                          provider: "openai",
                          model: "gpt-example",
                      },
                  ]
                : [],
    }));
    mockedApi.createAgentPrincipal.mockResolvedValue({
        principalId: "principal-created",
        templateId: "template-1",
        templateName: "Stored template",
        createdAt: new Date().toISOString(),
        origin: "USER" as const,
    });
});

afterEach(() => {
    // 见 mountView 上方注释：不卸载的实例会让 250 ms 合并写入跨用例落地（顺序敏感）。
    for (const wrapper of mountedWrappers.splice(0)) wrapper.unmount();
});

// 会话选择器只列**已绑定且未禁用**的 agent
// （未绑定 → CP 403 not bound；已禁用 → CP 409 AGENT_PRINCIPAL_DISABLED）。

// 工作区里的 agent 都**已绑定但被禁用**时，不能对用户说"尚未绑定"
// （那是错误归因 —— 用户会去重复绑定一个已经绑好的 agent）。UI 必须给出可操作的原因。

// 第三态 —— 有可用 agent、只是工作区没设默认 TO。
// 只看 bound 不看 disabled 会把这一态误报成「已绑定的智能体已被禁用」。

// 第一态 —— 一个都没绑。

/**
 * 会话头**不承载** token/费用/来源计量。
 *
 * <p>用量在底部状态栏（`WorkspaceStatusBar` 的 `workspace-status-usage`，in/out 已在渲染）。
 * 费用与计费来源仍需 `WorkspaceStatusBar.vue` + `stores/workspaceConnection.ts` 的扩写域。</p>
 *
 * <p>本用例钉住「旧节点不许回潮」：标题行一旦再挂 `workspace-usage-*`，这条断言同时红。</p>
 */

// 工作区「默认智能体」—— 建会话不必经选择框。
// 契约：
// - `WorkspaceAgentBinding.isDefault` 由 `GET /workspaces/{id}/agents` 的真实响应给出，
//   UI **不缓存**（每次 loadAgents 重新读），因此改默认后刷新仍要能看到标记。
// - `POST /sessions` 在不带已选 agent 时由 CP 取工作区默认值；这里的做法是**读列表里的默认值
//   显式传参**，因为会话身份必须在创建时确定（principal-null 空 Session 不存在）。
// - 只有「没有可用默认值」这一种情况才回退到选择框（400），其余错误照旧 toast，不弹框 ——
//   把 500/403 也弹成选择框会让用户以为选一个就能成功。

/**
 * 会话头 = 页面身份行。
 *
 * <p><b>判什么</b>：①「文件事件已连接」与「只限启动目录」这两个状态节点**不在会话头**——
 * 它们搬到壳层底部状态栏（`WorkspaceStatusBar`：连接态 `workspace-status-connection`、
 * 沙箱 `workspace-status-sandbox`）；②头部子节点 ≤ 3（标题 / 只读徽标 / 用量），
 * 再加就回到用户抱怨的「一行毫无意义的状态」。</p>
 *
 * <p>为什么不在这里断言底部有那两个节点：`WorkspaceStatusBar` 由 `WorkspaceShell` 挂载，
 * 本文件里根本不存在它的实例（判断放 `components/__tests__/WorkspaceStatusBar.spec.ts`）。</p>
 */

describe("WorkspaceView workbench layout (part 1/2)", () => {
    it("会话页不渲染工作区概览（根页已改由 workspace root host 承载）", async () => {
        useSessionStore().currentSessionId = SESSION_A;
        const wrapper = mountView();
        await settle();
        await flushPromises();

        expect(wrapper.find('[data-testid="session-topbar"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-overview-page"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-recent-sessions"]').exists()).toBe(false);
    });

    it("mobile editor drill-down exposes the FAB that returns to chat", async () => {
        useSessionStore().currentSessionId = SESSION_A;
        const originalMatchMedia = window.matchMedia;
        window.matchMedia = ((query: string) => ({
            matches: query.includes("max-width: 767px"),
            media: query,
            onchange: null,
            addListener: vi.fn<(callback: () => void) => void>(),
            removeListener: vi.fn<(callback: () => void) => void>(),
            addEventListener: vi.fn<(type: string, listener: () => void) => void>(),
            removeEventListener: vi.fn<(type: string, listener: () => void) => void>(),
            dispatchEvent: vi.fn<(event: Event) => boolean>(),
        })) as unknown as typeof window.matchMedia;
        try {
            const wrapper = mountView();
            await settle();
            await flushPromises();

            const ws = useWorkspaceStore();
            ws.activeDirPath = "src";
            await settle();
            expect(wrapper.find('[data-testid="workspace-file-editor-mobile"]').exists()).toBe(
                true,
            );

            const sheet = wrapper.findComponent(MobileChatSheet);
            expect(sheet.props("hideChatPanel")).toBe(false);

            ws.activeDirPath = null;
            await settle();
            expect(wrapper.find('[data-testid="workspace-file-editor-mobile"]').exists()).toBe(
                false,
            );
            expect(wrapper.find('[data-testid="workspace-conversation"]').exists()).toBe(true);
        } finally {
            window.matchMedia = originalMatchMedia;
        }
    });

    it("renders the conversation as the main column with the dock closed", async () => {
        useSessionStore().currentSessionId = SESSION_A;
        const wrapper = mountView();
        await settle();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-conversation"]').exists()).toBe(true);
        expect(
            wrapper
                .find('[data-testid="workspace-conversation"]')
                .find('[data-testid="chat-panel-stub"]')
                .exists(),
        ).toBe(true);

        // The dock defaults to closed — no panel, no panel content.
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="session-monitor-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(false);
        // 树是右栏面板 ⇒ 右栏没渲染时它也不渲染。重开入口在主列行尾的开合图标（不是树上）。
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-file-rail"]').exists()).toBe(false);
        // 行尾开合图标的展开态（默认收起 ⇒ false）。
        expect(
            wrapper.get('[data-testid="workspace-dock-toggle"]').attributes("aria-pressed"),
        ).toBe("false");
    });

    it("collapses the files panel into a 40px rail inside the panel body and expands it again", async () => {
        useSessionStore().currentSessionId = SESSION_A;
        await withWideViewport(async () => {
            const wrapper = mountView();
            await settle();
            await flushPromises();

            // 宽档首启右栏就开着 files（defaultWorkspaceLayoutForViewport ≥1800），树可见。
            expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(true);
            // 再挂上另一个页签，验证折叠后它们仍在行内、仍可达。
            await openPanel(wrapper, "code");
            await settle();
            await wrapper.find('[data-testid="dock-tab-files"]').trigger("click");
            await settle();

            // 折叠控制在同一面板的头部。
            await wrapper.find('[data-testid="workspace-toolbar-toggle-tree"]').trigger("click");
            await settle();
            const rail = wrapper.get('[data-testid="workspace-file-rail"]');
            expect(rail.find('[data-testid="workspace-tree-expand"]').exists()).toBe(true);
            expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(false);
            // 折叠 ≠ 整栏消失：dock 本体与其它页签仍然渲染。
            expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
            expect(
                wrapper
                    .find('[data-testid="workspace-container-tabs"][data-container="right"]')
                    .exists(),
            ).toBe(true);
            expect(wrapper.find('[data-testid="dock-tab-code"]').exists()).toBe(true);

            await wrapper.find('[data-testid="workspace-tree-expand"]').trigger("click");
            await settle();
            expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(true);
            expect(wrapper.find('[data-testid="workspace-tree-expand"]').exists()).toBe(false);
        });
    });

    it("opens dock tabs through the toolbar and keeps a single active tab", async () => {
        useSessionStore().currentSessionId = SESSION_A;
        // <1800 首启自带 files+monitor 两个页签 ⇒ 再开 code+changes 就是 4 个，
        // 第 4 个会落进 overflow 菜单（`maxVisibleTabs: 3`），本用例就取不到 `dock-tab-changes` 了。
        // 这条用例测的是**页签切换**，不是首启默认集合 ⇒ 显式种一个空右栏，让它只受自己控制。
        patchTabSessionView(
            { userId: "user-1", workspaceId: "workspace-1", sessionId: SESSION_A },
            {
                rightTabs: [],
                activeRightTab: null,
                dockCollapsed: true,
            },
        );
        const wrapper = mountView();
        await settle();
        await flushPromises();

        await openPanel(wrapper, "code");
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(true);
        // Only the active tab's content is mounted, so opening another one swaps it.
        await openPanel(wrapper, "changes");
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="changes-panel-stub"]').exists()).toBe(true);
        // The code tab is still open, just inactive.
        expect(wrapper.find('[data-testid="dock-tab-code"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-changes"]').attributes("aria-selected")).toBe(
            "true",
        );

        await openPanel(wrapper, "changes");
        // 再点已激活页签 = 聚焦它，**不收起整列** —— 收起只走行尾开合图标
        // `workspace-dock-toggle`（或面板关闭键）。这是语义变更，不是回归。
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-changes"]').attributes("aria-selected")).toBe(
            "true",
        );

        await wrapper.find('[data-testid="workspace-dock-toggle"]').trigger("click");
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);

        await openPanel(wrapper, "monitor");
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-monitor-stub"]').exists()).toBe(true);
    });

    it("opens the dock context panel when the chat asks for it", async () => {
        useSessionStore().currentSessionId = SESSION_A;
        const wrapper = mountView();
        await settle();
        await flushPromises();

        await wrapper.find('[data-testid="chat-open-context"]').trigger("click");
        await settle();

        // ChatPanel → page → workbench.openSessionConfigTab(sessionId)
        // ⇒ 右栏开出 `pane:right:session-config:<sid>` 页签，面板体仍是同一份 SessionContextPanel。
        const configTab = `dock-tab-pane:right:session-config:${SESSION_A}`;
        expect(wrapper.find(`[data-testid="${configTab}"]`).attributes("aria-selected")).toBe(
            "true",
        );
        expect(wrapper.find('[data-testid="session-context-panel-stub"]').exists()).toBe(true);

        // 门：再点一次摘要行只聚焦，不重复开。
        await wrapper.find('[data-testid="chat-open-context"]').trigger("click");
        await settle();
        expect(
            wrapper.findAll('[data-testid^="dock-tab-pane:right:session-config:"]'),
        ).toHaveLength(1);
    });
});
