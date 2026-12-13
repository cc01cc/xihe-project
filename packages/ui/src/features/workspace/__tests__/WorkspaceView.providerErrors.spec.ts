import { describe, it, expect, afterEach, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { setActivePinia, createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import WorkspaceView from "../pages/WorkspaceView.vue";
import { useSessionStore } from "../../../stores/session";
import { useChatStore } from "../chat/stores/chat";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { clearAllTabWorkspaceViews } from "../../../composables/useTabWorkspaceView";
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

function unmountView(wrapper: VueWrapper): void {
    const index = mountedWrappers.indexOf(wrapper);
    if (index >= 0) mountedWrappers.splice(index, 1);
    wrapper.unmount();
}

/**
 * 打开右栏面板的**唯一入口** —— 主列行尾开合图标 `workspace-dock-toggle` →
 * 右栏页签行「+」→ 类型项 `dock-reopen-item-<id>`。没有第二套工具栏图标。
 * 幂等：已开就只选中。
 */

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
function boundAgent(principalId: string, isDefault: boolean) {
    return {
        principalId,
        name: principalId,
        templateId: null,
        templateName: null,
        createdAt: new Date().toISOString(),
        origin: "USER" as const,
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
        isDefault,
    };
}

function workspaceSession(id: string, agentPrincipalId: string) {
    return {
        id,
        title: "New Chat",
        createdAt: new Date().toISOString(),
        updatedAt: new Date().toISOString(),
        workspaceId: "workspace-1",
        agentPrincipalId,
        archived: false,
    };
}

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

it("默认智能体缺失：不显示 provider 按钮，只保留选择智能体入口", async () => {
    mockedApi.createSession.mockClear();
    mockedApi.getSessions.mockResolvedValue({ sessions: [] });
    mockedApi.getWorkspaceAgents.mockResolvedValue([boundAgent("agent-default", true)]);
    mockedApi.createSession.mockRejectedValue(
        new ApiError({
            status: 400,
            code: "INVALID_REQUEST",
            detail: "agentPrincipalId is required: no usable default agent was resolved",
            requestId: "req-default-missing",
        }),
    );
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="workspace-create-session"]').trigger("click");
    await flushPromises();

    expect(wrapper.find('[data-testid="workspace-agent-provider-settings"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="workspace-agent-provider-member-guidance"]').exists()).toBe(
        false,
    );
    expect(wrapper.find('[data-testid="workspace-agent-session-action"]').exists()).toBe(true);
});

it("默认智能体缺失时首层只给中文可执行文案，原始 detail 只在技术详情展开后渲染", async () => {
    mockedApi.createSession.mockClear();
    mockedApi.getSessions.mockResolvedValue({ sessions: [] });
    // 默认标记以服务端列表为准。这里模拟“列表曾给出默认，但创建时已失效”，
    // 仍要验证 CP 400 的错误呈现与手动选择回退；列表本身没有默认则不应发起空 principal 请求。
    mockedApi.getWorkspaceAgents.mockResolvedValue([boundAgent("agent-default", true)]);
    const rawDetail =
        "agentPrincipalId is required: no usable default agent was resolved. " +
        "Set one with PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}/default.";
    mockedApi.createSession.mockRejectedValue(
        new ApiError({
            status: 400,
            code: "INVALID_REQUEST",
            detail: rawDetail,
            requestId: "req-agent-default",
        }),
    );
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="workspace-create-session"]').trigger("click");
    await flushPromises();

    const notice = wrapper.find('[data-testid="workspace-agent-session-notice"]');
    expect(notice.exists()).toBe(true);
    expect(notice.text()).toContain(globalCopy("workspace.providerNoticeDefaultAgentMissing"));
    expect(notice.text()).not.toMatch(/https?:\/\/|\/api\/|\b(?:PUT|POST)\b/);
    const action = wrapper.find('[data-testid="workspace-agent-session-action"]');
    expect(action.exists()).toBe(true);
    expect(action.element.tagName).toBe("BUTTON");
    expect(action.attributes("disabled")).toBeUndefined();
    expect(
        wrapper.find('[data-testid="workspace-agent-session-detail-body"]').exists(),
        "collapsed technical detail must not be mounted",
    ).toBe(false);

    await wrapper.find('[data-testid="workspace-agent-session-detail-toggle"]').trigger("click");
    await flushPromises();

    const detail = wrapper.find('[data-testid="workspace-agent-session-detail-body"]');
    expect(detail.exists()).toBe(true);
    expect(detail.text()).toContain("agentPrincipalId is required");
    expect(detail.text()).toContain("PUT /api/v1/");
});

describe("会话头身份行", () => {
    it("无工作区空态保留唯一 h1，而不是 h2", async () => {
        const auth = (await import("../../../stores/auth")).useAuthStore();
        auth.workspace = null;
        routeState.params = {};
        const wrapper = mount(WorkspaceView, { global: { plugins: [i18n], stubs } });

        expect(wrapper.findAll("h1")).toHaveLength(1);
        expect(wrapper.get('[data-testid="workspace-session-title"]').text()).toBe(
            globalCopy("workspace.noWorkspaceTitle"),
        );
        wrapper.unmount();
    });

    async function mountWithSession(): Promise<VueWrapper> {
        mockedApi.getSessions.mockResolvedValue({
            sessions: [workspaceSession(SESSION_A, "agent-default")],
        } as never);
        mockedApi.getWorkspaceAgents.mockResolvedValue([boundAgent("agent-default", true)]);
        useSessionStore().currentSessionId = SESSION_A;
        useChatStore().setSessionLastUsage(SESSION_A, {
            inputTokens: 12,
            outputTokens: 3,
            source: "real",
            cost: 0.01,
            costSource: "price_table",
            costNote: null,
        });
        const wrapper = mountView();
        await settle();
        await flushPromises();
        return wrapper;
    }

    it("不再渲染连接态与沙箱提示（两者搬到底部状态栏）", async () => {
        const wrapper = await mountWithSession();
        expect(wrapper.find('[data-testid="workspace-session-title"]').exists()).toBe(true);
        const headings = wrapper.findAll("h1");
        expect(headings).toHaveLength(1);
        expect(headings[0]?.attributes("data-testid")).toBe("workspace-session-title");
        expect(headings[0]?.text()).toBe(workspaceSession(SESSION_A, "agent-default").title);
        expect(headings[0]?.attributes("title")).toBe(headings[0]?.text());
        expect(headings[0]?.attributes("aria-label")).toBe(headings[0]?.text());
        expect(wrapper.find('[data-testid="workspace-event-status"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="session-sandbox-enforcement"]').exists()).toBe(false);
        const pageTab = wrapper.get(
            '[data-testid="workspace-container-tabs"][data-container="main"] [data-tab-id^="session:"]',
        );
        expect(pageTab.text()).toBe("Chat");
    });

    it("sets a dynamic document title and restores it on unmount", async () => {
        const previous = document.title;
        const wrapper = await mountWithSession();
        expect(document.title).toBe("New Chat · Mock Workspace · XIHE");

        unmountView(wrapper);
        expect(document.title).toBe(previous);
    });

    it("头部子节点 ≤3（可见 h1 / 只读徽标 / 右栏开关）", async () => {
        const wrapper = await mountWithSession();
        const header = wrapper.get('[data-testid="workspace-session-title"]').element.parentElement;
        expect(header).not.toBeNull();
        const children = Array.from((header as HTMLElement).children).filter(
            (node) => node.nodeType === 1 && node.id !== "session-topbar-actions",
        );
        // 夹具里 canWriteWorkspace 为真 ⇒ 只读徽标不渲染，正常态就是 2（标题 + 右栏开关）。
        expect(children.length).toBeLessThanOrEqual(3);
        // 会话页必须有唯一可见 h1；不能再用 sr-only 冒充页面标题。
        expect(wrapper.get('[data-testid="workspace-session-title"]').classes()).not.toContain(
            "sr-only",
        );
        expect(wrapper.get('[data-testid="workspace-session-title"]').classes()).toContain(
            "text-foreground",
        );
        // 会话头右侧是唯一右栏开关，语义为 button + aria-pressed。
        const toggle = wrapper.get('[data-testid="workspace-dock-toggle"]');
        expect(toggle.element.tagName).toBe("BUTTON");
        expect(toggle.attributes("aria-pressed")).toBe("false");
        expect(toggle.attributes("aria-label")).toBeTruthy();
    });

    /**
     * 右栏开合开关必须在**页级 topbar**，且同一屏只允许一颗。
     *
     * <p>它由 `WorkspaceWorkbench` 的 `session-topbar` 渲染：topbar 在**两栏之上**、
     * 宽度 = 页面内容区宽度 ⇒ 右栏开合/侧栏/窗口缩放都不会改变它的 x。</p>
     */
    it("右栏开关在页级 topbar，同一屏恒为 1 颗，且与页签行同源", async () => {
        const wrapper = await mountWithSession();
        expect(wrapper.find('[data-testid="session-topbar"]').exists()).toBe(true);
        const toggles = wrapper.findAll('[data-testid="workspace-dock-toggle"]');
        expect(toggles.length).toBe(1);
        // 它必须落在 topbar 内（而不是中栏 slot、也不在容器页签行）。
        const topbar = wrapper.get('[data-testid="session-topbar"]');
        expect(topbar.find('[data-testid="workspace-dock-toggle"]').exists()).toBe(true);
        // 状态只有一个来源：点它翻的就是 WorkspaceWorkbench 的 dockOpen。
        expect(toggles[0].attributes("aria-pressed")).toBe("false");
        await toggles[0].trigger("click");
        expect(
            wrapper.get('[data-testid="workspace-dock-toggle"]').attributes("aria-pressed"),
        ).toBe("true");
        expect(wrapper.findAll('[data-testid="workspace-dock-toggle"]').length).toBe(1);
    });
});
