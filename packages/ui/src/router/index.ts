import {
    createRouter,
    createWebHistory,
    type RouteLocationNormalized,
    type RouteLocationRaw,
} from "vue-router";
import {
    Boxes,
    CalendarClock,
    Gavel,
    LayoutDashboard,
    LayoutGrid,
    ListChecks,
    NotebookPen,
    Server,
    Settings,
    Users,
} from "@lucide/vue";
import { api, request } from "../composables/api";
import {
    clearTabWorkspace,
    migrateLegacyWorkspace,
    readActiveWorkspaceId,
    readTabWorkspaceId,
    writeActiveRouteWorkspaceId,
    writeTabWorkspaceId,
} from "../lib/workspaceContext";
import { isUuid } from "../lib/uuid";
import { WORKSPACE_PICKER_PATH, workspaceMembersPath, workspacePath } from "../lib/routes";
import {
    forgetLastLocationForWorkspace,
    isColdEntryNavigation,
    isExplicitPickerEntry,
    lastLocationForRoute,
    readLastLocation,
    resolveLastLocationTarget,
    writeLastLocation,
} from "../lib/lastLocation";
import { resolveUnauthenticatedEntry } from "../lib/authEntry";
import { isEntryRouteName, shouldBounceEntryToWorkspace } from "./loginEntry";
import { defaultLayerPath, defaultResourcePath, RESOURCE_DEFS } from "../lib/settingsIa";
import {
    normalizeResourceLayerQuery,
    resourceDetailRouteName,
    resourceDetailRoutePath,
} from "./resourceDetailRoutes";
import { LAYER_DOMAINS } from "../stores/config";
import { consumeRouteFocus } from "./focusTarget";
// 资源页宿主映射（PLAN-0772 M2 引入；PLAN-0773 M4-2 / task-210 搬到 `lib/resourceViews.ts`
// —— 工作区资源页要复用同一批视图组件，映射只能有一份，否则新增资源时两处必然漂）。
import { RESOURCE_VIEWS } from "../lib/resourceViews";

const RESOURCE_TOOL_FACES_ROUTE = "resources-tool-faces";

/**
 * task-1686：工具分类的唯一编辑入口搬到「资源 > 内置工具」。
 *
 * <p>旧书签有两种形态：顶级 `/settings/tool-faces`（下方 redirect）与
 * `/settings/{instance,workspace-default}/approval-policy?tab=tool-faces`（本守卫）。
 * 两者都 302 到资源页，**不保留双活页签**；否则同一张工具表仍会从审批策略进入。</p>
 */
function redirectLegacyToolFacesTab(to: RouteLocationNormalized): RouteLocationRaw | true {
    return to.query.tab === "tool-faces" ? { name: RESOURCE_TOOL_FACES_ROUTE } : true;
}

/**
 * task-96（用户裁定「智能体是组织成员，不是资源」）：资源区不再有智能体页 ⇒ 旧 URL **302** 到新家。
 *
 * <p><b>为什么 302 写在本文件、不写 `lib/legacyRoutes.ts`</b>：那个文件的自述语义是「一次性删除、
 * 不留 redirect」（决策 10，用户 2026-11-12），消费者 `router/__tests__/legacy-paths.spec.ts` 与
 * `e2e/mock/resources-ia.spec.ts` 都按「旧资源路径必须 404」断言。一个文件同时承担两种相反语义，
 * 下一个人必然挑对自己方便的那条。302 的既有先例全在本文件（`instance/agent-profile`、
 * `workspace-default/agent-config`、`tool-faces`），本条与它们同形。</p>
 *
 * <p><b>分流口径</b>（三条落点由 `task-91` 建成）：</p>
 * <ul>
 *   <li>`?layer=INSTANCE` ⇒ 组织成员页（task-1471：实例层智能体管理已并入成员详情）；</li>
 *   <li>`?layer=WORKSPACE` ⇒ 该工作区的成员页（智能体在工作区侧一直是**成员/绑定**面）。
 *       workspaceId 先取 `?workspaceId=`（历史深链可能带），再回退页签上下文
 *       （`readTabWorkspaceId()` = sessionStorage `xihe-workspace`，`lib/workspaceContext.ts:33`）；
 *       **两者都没有时不猜工作区**，回组织成员页；</li>
 *   <li>其余（缺省 / `?layer=USER` / 非法值）⇒ 组织成员页（资源侧默认层就是 `USER`，且用户
 *       2026-11-14 ④ 已裁定「智能体个人属于成员管理，并不是在设置域里面」）。</li>
 * </ul>
 *
 * <p>**不返回 404**：这些 URL 在文档、e2e 与用户书签里都存在，404 的支持成本高于一次跳转 ——
 * 与 `agent-profile` 那条（下方 `instance/agent-profile`）同一理由。</p>
 */
function agentResourceLocation(to: { query: Record<string, unknown> }): RouteLocationRaw {
    const raw = typeof to.query.layer === "string" ? to.query.layer.toUpperCase() : "";
    // 旧 query **必须显式清空**（task-97 裁定 A，2026-11-15）：vue-router 4 的
    // `handleRedirectRecord` 是 `assign({ query: to.query, hash: to.hash }, newTargetLocation)`
    // （`node_modules/vue-router/dist/vue-router.js`，`[源码]`）⇒ 返回值**不带 query 键时旧 query 会被继承**。
    // 不带的结果是 `/members?layer=USER`、`/workbench/<id>/members?workspaceId=<id>` 这类过期参数：
    // 既误导读者，落地页也可能自行解读 `?layer`（那就是另一条路径了）。所以三条出口都带 `query: {}`。
    if (raw === "INSTANCE") return { name: "org-members", query: {} };
    if (raw === "WORKSPACE") {
        const fromQuery = typeof to.query.workspaceId === "string" ? to.query.workspaceId : null;
        const workspaceId = fromQuery ?? readActiveWorkspaceId();
        return workspaceId
            ? { path: workspaceMembersPath(workspaceId), query: {} }
            : { name: "org-members", query: {} };
    }
    return { name: "org-members", query: {} };
}

const router = createRouter({
    history: createWebHistory(),
    routes: [
        {
            path: "/",
            redirect: "/workbench",
        },
        {
            // task-34 / task-1655：旧模块入口 /workspace → /workbench。工作区容器已迁到
            // `/workbench/:workspaceId/**`；这里只保留旧模块入口这一个 redirect，
            // query/hash 原样透传。
            // 路径取 `WORKSPACE_PICKER_PATH`（task-111 / H4-c）：它是「显式进 picker」的唯一锚点，
            // 与 `isExplicitPickerEntry` 的判据同源 —— 两处各写字面量时改名不会红，只会让判据静默失效。
            path: WORKSPACE_PICKER_PATH,
            redirect: (to) => ({ path: "/workbench", query: to.query, hash: to.hash }),
        },
        {
            path: "/workbench",
            component: () => import("../layouts/AppLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                {
                    path: "",
                    // task-1655：工作台详情页（含工作区选择器）。
                    name: "workbench-home",
                    // PLAN-0608 (T1.5 / P0-2): with no tab context this is the
                    // explicit workspace picker; the guard below redirects to
                    // /workbench/{id} whenever a context already exists.
                    component: () => import("../components/WorkspacePicker.vue"),
                },
            ],
        },
        {
            path: "/workbench/:workspaceId",
            component: () => import("../layouts/AppLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                {
                    // PLAN-0773 M4-4（task-190）：工作区内部二级导航的外壳。
                    // 子路由由 `meta.workspacePage` 派生
                    // （`lib/workspacePages.ts` + `features/workspace/composables/useWorkspaceNav.ts`），
                    // 本文件是**页面清单的唯一来源**：加一页 = 加一条带 meta 的记录，导航自动跟上。
                    path: "",
                    component: () => import("../features/workspace/pages/WorkspaceShell.vue"),
                    children: [
                        {
                            // 工作区根页 = 工作区壳 + 会话索引（列表），不是具体会话页。
                            path: "",
                            name: "workbench-workspace",
                            component: () =>
                                import("../features/workspace/pages/WorkbenchView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "sessions-index",
                                    labelKey: "workspaceNav.sessionsIndex",
                                    order: 20,
                                    icon: LayoutGrid,
                                    nav: false,
                                },
                            },
                        },
                        {
                            // 概览是工作区根页之外的只读页。
                            path: "overview",
                            name: "workspace-overview",
                            component: () =>
                                import("../features/workspace/pages/WorkspaceOverviewView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "overview",
                                    labelKey: "workspaceNav.overview",
                                    order: 10,
                                    icon: LayoutDashboard,
                                },
                            },
                        },
                        {
                            // task-1695：工作区级任务账本。
                            path: "tasks",
                            name: "workspace-tasks",
                            component: () =>
                                import("../features/workspace/pages/WorkspaceTasksView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "tasks",
                                    labelKey: "workspaceNav.tasks",
                                    order: 25,
                                    icon: ListChecks,
                                },
                            },
                        },
                        {
                            // task-1695：决策记录三屏视图。
                            path: "decisions",
                            name: "workspace-decisions",
                            component: () =>
                                import("../features/workspace/pages/DecisionsView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "decisions",
                                    labelKey: "workspaceNav.decisions",
                                    order: 27,
                                    icon: Gavel,
                                },
                            },
                        },
                        {
                            path: "scratchpad",
                            name: "workspace-scratchpad",
                            component: () =>
                                import("../features/scratchpad/pages/ScratchpadView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "scratchpad",
                                    labelKey: "workspaceNav.scratchpad",
                                    order: 35,
                                    icon: NotebookPen,
                                },
                            },
                        },
                        {
                            // 会话页属于工作台容器内部（不进二级导航：它没有独立入口，
                            // 入口是会话列表），所以**不带** `meta.workspacePage`。
                            // task-33（DSD-1472）：name 与路径段一并用 `session`（与页名「会话」同心），
                            // **不做**旧形态兼容（书签/深链/上一跳恢复都不认旧地址）。
                            // task-118（D-1907 rev7）：会话页连**壳层那一条工作区导航带**也不要
                            // （`workspace-nav-*` 计数必须为 0）。用 meta 表达页面语义、由壳层读，
                            // 而不是在壳里按 name 判死——这样以后加「容器内页」只加一行 meta。
                            path: "session/:sessionId",
                            name: "workbench-session",
                            component: () =>
                                import("../features/workspace/pages/SessionWorkspaceView.vue"),
                            meta: { workspaceSecondaryNav: false },
                        },
                        {
                            path: "environment",
                            name: "workspace-environment",
                            component: () =>
                                import("../features/workspace/pages/WorkspaceEnvironmentView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "environment",
                                    labelKey: "workspaceNav.environment",
                                    // task-1564 要求 6（自 task-1559 移交）：环境是低频排障面，排到设置之前。
                                    order: 60,
                                    icon: Server,
                                },
                            },
                        },
                        {
                            path: "scheduled-tasks",
                            name: "workspace-scheduled-tasks",
                            component: () =>
                                import("../features/workspace/pages/ScheduledTasksView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "scheduled-tasks",
                                    labelKey: "workspaceNav.scheduledTasks",
                                    // task-1564 要求 6：自动化任务排在资源之后。
                                    order: 50,
                                    icon: CalendarClock,
                                },
                            },
                        },
                        {
                            /**
                             * PLAN-0773 M4-2（task-210）：**本工作区**的资源页 —— 四个资源
                             * （技能 / MCP / 凭据 / 智能体），层**固定「本工作区」**，平台层与
                             * 用户层只作只读引用（链接到 `/resources/<id>?layer=`）。
                             *
                             * <p>资源清单**不在这里**：由 `RESOURCE_DEFS` 里「有 WORKSPACE 层」的资源
                             * 派生（`WorkspaceResourcesView.vue` 一个地方算），本文件只登记这一页。</p>
                             */
                            path: "resources",
                            name: "workspace-resources",
                            component: () =>
                                import("../features/workspace/pages/WorkspaceResourcesView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "resources",
                                    labelKey: "workspaceNav.resources",
                                    // task-1564 要求 6（自 task-1559 移交）：目标序
                                    // 概览 10 → 工作台 20 → 成员 30 → 资源 40 → 自动化任务 50 → 环境 60 → 设置 70。
                                    // 成员/资源是日常协作面，环境是低频排障面，设置最低频且含危险动作 ——
                                    // 旧序把低频项排在前面（用户批注「这几个标签感觉顺序需要调整」）。
                                    order: 40,
                                    icon: Boxes,
                                },
                            },
                        },
                        {
                            // task-253：工作区配置层已从 UI 移除（域段路由 /settings/:domain 随之退役）。
                            // PLAN-0773 M4-1 会把工作区层配置页加回来（本卡只做导航骨架）。
                            path: "settings",
                            name: "workspace-settings",
                            component: () =>
                                import("../features/workspace/pages/WorkspaceSettingsView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "settings",
                                    labelKey: "workspaceNav.settings",
                                    order: 70,
                                    icon: Settings,
                                },
                            },
                        },
                        {
                            // PLAN-0773 M4-3（task-236）：成员从设置页 tab 提升为一级页。
                            // task-1564 要求 6：成员升到 30（日常协作面，紧跟工作台）。
                            path: "members",
                            name: "workspace-members",
                            component: () =>
                                import("../features/workspace/pages/WorkspaceMembersView.vue"),
                            meta: {
                                workspacePage: {
                                    id: "members",
                                    labelKey: "workspaceNav.members",
                                    order: 30,
                                    icon: Users,
                                },
                            },
                        },
                    ],
                },
            ],
        },
        {
            /**
             * PLAN-0752 M1（V1/V3/V25）：设置区不再复用 AppLayout，层进 URL。
             *
             * 只注册矩阵里存在的「层×域」组合（task-1411 并域后 8 + 5）——不存在的组合根本不匹配，
             * 落到末尾的 404 兜底；这是「路由不存在」的直译，而不是渲染一个错误页假装存在。
             */
            path: "/settings",
            component: () => import("../layouts/SettingsLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                {
                    // 层默认页：实例层第一个域；非管理员由域页的 403 视图兜底（V4）
                    path: "",
                    redirect: () => defaultLayerPath("instance"),
                },
                // task-1411：组页路由已删除。`model-config` / `agent-config` 现在由下面的
                // `LAYER_DOMAINS` 循环注册成**一域一页**；旧组页/单域两套路由并成一套。
                ...LAYER_DOMAINS.instance.map((domain) => ({
                    path: `instance/${domain}`,
                    name: `settings-instance-domain-${domain}`,
                    component: () => import("../views/settings/SettingsDomainView.vue"),
                    props: { layer: "instance" as const, domain },
                    meta: { settingsLayer: "instance" as const, settingsDomain: domain },
                    beforeEnter:
                        domain === "approval-policy" ? redirectLegacyToolFacesTab : undefined,
                })),
                ...LAYER_DOMAINS.user.map((domain) => ({
                    path: `user/${domain}`,
                    name: `settings-user-domain-${domain}`,
                    component: () => import("../views/settings/SettingsDomainView.vue"),
                    props: { layer: "user" as const, domain },
                    meta: { settingsLayer: "user" as const, settingsDomain: domain },
                })),
                // PLAN-0766（task-160）：共享工作区默认层。域集来自 stores/config 的
                // WORKSPACE_WRITABLE 镜像 —— D-1122 / T2.4 后是 **4 个 UI 域**（4 个行为域；
                // service-only 的 context-templates 不在 config API 里）。模型 4 域已退出该层，
                // 所以它们的 `/settings/workspace-default/<域>` **不再注册**（不是注册了再 400）。
                ...LAYER_DOMAINS["workspace-default"].map((domain) => ({
                    path: `workspace-default/${domain}`,
                    name: `settings-workspace-default-domain-${domain}`,
                    component: () => import("../views/settings/SettingsDomainView.vue"),
                    props: { layer: "workspace-default" as const, domain },
                    meta: {
                        settingsLayer: "workspace-default" as const,
                        settingsDomain: domain,
                    },
                    beforeEnter:
                        domain === "approval-policy" ? redirectLegacyToolFacesTab : undefined,
                })),
                // 旧路径 redirect（V2）：层不进 URL 时代的入口
                {
                    path: "workspace-default",
                    redirect: () => defaultLayerPath("workspace-default"),
                },
                /**
                 * task-485 / task-226 D4（用户 2026-11-14 ④「智能体个人属于成员管理，并不是在设置域
                 * 里面」）：`agent-profile` 撤出设置区 ⇒ 旧深层链接 **302 到成员管理**，不做 404。
                 *
                 * <p>为什么必须 302：旧 URL 在文档、e2e 与用户书签里都在（`settingsIa.spec.ts` 曾断言
                 * 这条路径存在）；404 会变成「点了没反应/白屏」的支持成本。与既有先例同形
                 * （`?tab=members` → 成员页、`tool-faces` → 资源 > 内置工具）。</p>
                 */
                {
                    path: "instance/agent-profile",
                    redirect: { name: "org-members" },
                },
                {
                    path: "user/agent-profile",
                    redirect: { name: "org-members" },
                },
                {
                    path: "config",
                    redirect: () => defaultLayerPath("instance"),
                },
                {
                    path: "policy",
                    redirect: () => defaultLayerPath("instance"),
                },
                {
                    // task-1686：工具分类已归位到「资源 > 内置工具」；旧书签 302 到资源页，
                    // 不再落到实例审批策略（审批策略只保留只读摘要 + 去资源页链接）。
                    path: "tool-faces",
                    redirect: { name: RESOURCE_TOOL_FACES_ROUTE },
                },
                // 实例运维 / 安全与权限（不是配置域，路径不在层段下）
                {
                    path: "monitoring",
                    name: "settings-monitoring",
                    component: () => import("../views/settings/MonitoringView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    path: "data",
                    name: "settings-data",
                    component: () => import("../views/settings/DataControlsView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    path: "browser-tools",
                    name: "settings-browser-tools",
                    component: () => import("../views/settings/BrowserToolsSettingsView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    path: "config-locks",
                    name: "settings-config-locks",
                    component: () => import("../views/settings/ConfigLocksView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    path: "presets",
                    name: "settings-presets",
                    component: () => import("../views/settings/RolesView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    path: "audit",
                    name: "settings-audit",
                    component: () => import("../views/settings/AuditView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                /**
                 * task-8（DSD-1516 收窄后）：授权总览 = **已登录者视角**。与 `monitoring` /
                 * `data` 同形：不是配置域，路径不进 `LAYER_DOMAINS`，所以 `settingsLayer`
                 * **必须显式写**（`lib/settingsIa.ts` 的 `settingsLayerForPath` 对未知路径
                 * 一律兜底 "instance"，靠兜底写层就是 task-160 那类隐式 bug；本行由
                 * `router/__tests__/authorizationOverviewRoute.spec.ts` 钉住）。
                 */
                {
                    path: "authorization-overview",
                    name: "settings-authorization-overview",
                    component: () => import("../views/settings/AuthorizationOverviewView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    // PLAN-0610 W5c：principal-grants 已退役，旧书签落到替代页
                    path: "principal-grants",
                    redirect: { name: "settings-presets" },
                },
                {
                    // V3/V25：层×域矩阵里没有的组合（含手输 URL 与外部书签）⇒ 404 视图。
                    // 注意**不写** meta.settingsLayer：兜底路由没有层参数，写死任意一层都会让 404
                    // 页的层标题说胡话；层由 SettingsLayout 用 settingsLayerForPath(route.path) 推导。
                    path: ":pathMatch(.*)*",
                    name: "settings-not-found",
                    component: () => import("../views/settings/SettingsNotFoundView.vue"),
                },
            ],
        },
        {
            /**
             * PLAN-0773 M3（task-240，Lead 2026-11-13 裁 (a) 全局模块落点）：组织成员页。
             * 实例级面（org-units 契约明写 org 与 workspace 平行、不过滤工作区），进全局
             * rail 第 4 项；与工作区容器页 /workbench/:id/members（成员资格面，task-236）
             * 是两个面、两条入口，不互相挂载。GlobalRail 在 App.vue 全局渲染，本页不带工作区
             * 上下文。当前只读：写面（M3-3）按钮禁用 + 说明。
             */
            path: "/members",
            name: "org-members",
            component: () => import("../features/org-members/pages/OrgMembersView.vue"),
            meta: { requiresAuth: true },
        },
        // task-1579 / D-1964：全局「消息」页，与 /members 同形（无工作区上下文）。
        {
            path: "/notifications",
            name: "notifications",
            component: () => import("../features/notifications/pages/NotificationsView.vue"),
            meta: { requiresAuth: true },
        },
        {
            // task-1695：日历是实例级、跨工作区的全局一级模块。
            path: "/calendar",
            name: "calendar",
            component: () => import("../features/calendar/pages/CalendarView.vue"),
            meta: { requiresAuth: true },
        },
        {
            /**
             * task-934（R4）：全局导航「自动化任务」的**顶层落点**。
             *
             * <p>为什么此前点不动：`lib/globalModules.ts` 的 `SCHEDULED_TASKS_PATH` 一直是
             * `/scheduled-tasks`，但本文件只注册了工作区子路由 `workspace-scheduled-tasks`
             * （`/workbench/:id/scheduled-tasks`）⇒ `/scheduled-tasks` 落到文件末尾的
             * `/:pathMatch(.*)* → /workbench`，再被 tab 上下文守卫恢复回原会话页
             * （**URL 逐字不变、无报错**，入口是死的）。</p>
             *
             * <p>与 `/members` 同形（实例级面、无工作区上下文、直挂 `ModuleStage`）；
             * 页面根自己声明滚动（`check-ui-route-scroll.mjs` 的判据）。**不**复用
             * `/workbench/:id/scheduled-tasks`：那是另一个面（工作区作用域），需要 workspaceId，
             * 两个面不互相挂载（`globalModules.spec.ts` 的存在性断言）。</p>
             *
             * <p><b>为什么这里写路径字面量、不 import `SCHEDULED_TASKS_PATH`</b>：
             * `internal/A03-xihe/scripts/check-ui-route-scroll.mjs` 是**静态**扫描（它只认字面量，
             * 认不出常量引用），改成本常量会让它看不见这条顶层页（`/members` 同理）。所以
             * 「与模块表同源」不靠共享变量，而靠**程序判据**：`scripts/check-route-registry.mjs`
             * 与 `lib/__tests__/globalModules.spec.ts` 逐项 `router.resolve()`，任一侧改名而未同步
             * 另一侧即 FAIL。</p>
             */
            path: "/scheduled-tasks",
            name: "scheduled-tasks-overview",
            component: () => import("../views/scheduledTasks/ScheduledTasksOverviewView.vue"),
            meta: { requiresAuth: true },
        },
        {
            /**
             * PLAN-0772 M2（design.md 目标 1 + 决策 10）：资源面独立成**第三个顶层入口**。**
             *
             * <p>旧资源入口（原先挂在 `/settings/**` 下的凭据 / MCP / 技能 / 智能体 / 知识库）
             * **一次性删除、不留 redirect** —— 用户 2026-11-12 裁定「不用考虑旧的兼容性，要改就全改，
             * 一次性改」。留着 redirect 会留下两套路径语义，日后没人敢删；删干净则是**可判定**的
             * 完成判据（`git grep` 归 0）。</p>
             *
             * <p><b>具体是哪几条不在这里重复</b>：清单的**唯一单源**是
             * `src/lib/legacyRoutes.ts` 的 `LEGACY_RESOURCE_PATHS`（`task-315` 收口 `297` 缺口 3 ——
             * 此前这段注释与 unit 守卫、e2e 404 负断言三处手抄，任一处漏改就静默过期）。
             * 要新增"已删除路径"，改那个模块即可，两个车道的判据会同时跟上。</p>
             *
             * <p>层在 `?layer=`（大写），不在路径段：一资源一页 + 页内层 tab（决策 2）。
             * 路由只注册**真实存在的资源**（`RESOURCE_DEFS` 里没有 gaps 的），knowledge 单独一条
             * 缺口落点（左栏不链接它，但深链不该 404）。</p>
             */
            path: "/resources",
            component: () => import("../layouts/ResourcesLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                { path: "", redirect: () => defaultResourcePath() },
                {
                    /**
                     * task-1686：资源区「工具 > 内置工具」的唯一编辑入口。
                     *
                     * <p>复用既有 `ToolFacesView`（不造第二套配置页）：`scopeLock="instance"`
                     * 把视图钉在全平台层，页面自身的 `MANAGE_WORKSPACE_POLICY` 判据决定
                     * 是否显示分类按钮；读面仍对已认证调用者开放，非管理员只读。</p>
                     */
                    path: "tool-faces",
                    name: RESOURCE_TOOL_FACES_ROUTE,
                    component: RESOURCE_VIEWS["tool-faces"],
                    props: {
                        embedded: true,
                        scopeLock: "instance" as const,
                        titleKey: "resources.builtInTools.title",
                        descriptionKey: "resources.builtInTools.description",
                        readOnlyKey: "resources.builtInTools.readOnly",
                    },
                    meta: { resourceId: "tool-faces" },
                },
                ...RESOURCE_DEFS.filter((def) => (def.gaps ?? []).length === 0).map((def) => ({
                    path: def.id,
                    name: `resources-${def.id}`,
                    component: RESOURCE_VIEWS[def.id],
                    meta: { resourceId: def.id },
                })),
                /**
                 * 资源详情单页（task-228）：`/resources/<id>/:pk`，`pk` 在**资源 + 层**内唯一。
                 *
                 * <p>为什么按资源展开成 4 条而不是一条通用 `:resourceId` 路由：`ResourcesLayout`
                 * 只从**静态** `meta.resourceId` 求资源（层 tab / 面包屑 / 左栏高亮全靠它），
                 * 一条参数化路由会让布局在 meta 缺失时掉回默认资源（`credentials`），
                 * 于是 `/resources/skills/x` 的层 tab 会画成凭据的 —— 静态展开则 typecheck 可查漏项。</p>
                 */
                ...RESOURCE_DEFS.filter((def) => (def.gaps ?? []).length === 0).map((def) => ({
                    path: resourceDetailRoutePath(def.id),
                    name: resourceDetailRouteName(def.id),
                    component: () => import("../views/resources/ResourceDetailView.vue"),
                    meta: { resourceId: def.id },
                    beforeEnter: normalizeResourceLayerQuery(def.id),
                })),
                {
                    // 缺口资源（G3）的可读落点：不伪装成可管理页面，只解释缺口并给出口。
                    path: "knowledge",
                    name: "resources-knowledge",
                    component: RESOURCE_VIEWS.knowledge,
                    meta: { resourceId: "knowledge" },
                },
                {
                    /**
                     * 知识库**没有实体、没有列表行、没有详情**（G3：CP 无表、无 CRUD）。
                     *
                     * <p>仍注册一条详情落点而不是让它掉进 404：深链 `/resources/knowledge/<任意>` 要
                     * 给出**明确的"没有详情面"解释**（诚实态），而不是"这条路由不存在"的误导 ——
                     * 用户点到的明明是资源区里真实存在的资源。`beforeEnter` 与其它详情一致，
                     * 把 `?layer=` 规范化（knowledge 无层 ⇒ 恒回落 `WORKSPACE`）。</p>
                     */
                    path: resourceDetailRoutePath("knowledge"),
                    name: resourceDetailRouteName("knowledge"),
                    component: () => import("../views/resources/ResourceDetailView.vue"),
                    meta: { resourceId: "knowledge" },
                    beforeEnter: normalizeResourceLayerQuery("knowledge"),
                },
                /**
                 * task-96：资源区的智能体页已摘除（用户裁定「智能体是组织成员，不是资源」）。
                 * 旧 URL 302 到新家（分流见 `agentResourceLocation`）；**详情**也 302 到列表级落点 ——
                 * 详情页没有独立新家，让书签落到列表比 404 好。
                 *
                 * <p>两条都必须显式写在这里：列表与详情原先由 `RESOURCE_DEFS` **派生**，摘除定义后
                 * 它们会连同路由一起消失，留下的 URL 就变成 404 —— 而 404 洽洽是本卡要避免的那件事。</p>
                 */
                {
                    path: "agents",
                    redirect: (to) => agentResourceLocation(to),
                },
                {
                    path: "agents/:pk",
                    redirect: (to) => agentResourceLocation(to),
                },
                {
                    // 资源模块的 404（`/resources/<不存在>`）：不写 meta.resourceId，避免布局拿不到
                    // 资源时崩掉；兜底视图与设置区共用（同一句「这条路由不存在」）。
                    path: ":pathMatch(.*)*",
                    name: "resources-not-found",
                    component: () => import("../views/settings/SettingsNotFoundView.vue"),
                },
            ],
        },
        {
            path: "/login",
            name: "login",
            component: () => import("../views/auth/LoginView.vue"),
        },
        {
            path: "/register",
            name: "register",
            component: () => import("../views/auth/RegisterView.vue"),
        },
        {
            // PLAN-0526: first-run bootstrap when the instance has no account yet.
            path: "/onboarding",
            name: "onboarding",
            component: () => import("../views/auth/OnboardingView.vue"),
        },
        {
            // task-373 / `D-1228` + `D-1236`：独立会话（无工作区）的聊天页。
            // **不是**工作区路由的复活：没有 workspaceId 段、不写 tab 工作区上下文、
            // 不带工作区 chrome（页签栏/文件树/dock 都属于工作区）。`ChatPanel` 只吃
            // sessionId，所以这里复用它，toolMode 保持默认 none（无工作区 ⇒ 无文件上下文）。
            path: "/chat/:sessionId",
            component: () => import("../layouts/AppLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                {
                    path: "",
                    name: "standalone-chat",
                    component: () => import("../views/chat/StandaloneChatView.vue"),
                },
            ],
        },
        {
            // D-02：真正未匹配的路径必须显示 404，不能静默回到上一会话。
            // 这里不带 workspaceId，因此不会进入下方守卫的 last-location 恢复分支；
            // 既有 `/workspace`、`/chat/:sessionId` 等显式 legacy 路由仍在上方各自处理。
            path: "/:pathMatch(.*)*",
            name: "not-found",
            component: () => import("../views/NotFoundView.vue"),
            meta: { requiresAuth: true },
        },
    ],
});

/**
 * Resolved once per page load. On failure we behave exactly like the pre-local-mode
 * login wall, so an unreachable CP never changes the entry (PLAN-0758 keeps only
 * the `initialized` discriminator).
 */
interface EntryBootstrap {
    initialized: boolean;
    firstRunPending: boolean;
}

let bootstrapCache: Pick<EntryBootstrap, "initialized"> | null = null;

async function resolveBootstrap(): Promise<EntryBootstrap> {
    let initialized: boolean;
    if (bootstrapCache) {
        initialized = bootstrapCache.initialized;
    } else {
        try {
            initialized = (await api.bootstrapStatus()).initialized;
        } catch {
            initialized = true;
        }
        bootstrapCache = { initialized };
    }
    let firstRunPending = false;
    try {
        const status = await request<{ pending: boolean }>("/bootstrap/first-run-account/status", {
            cache: "no-store",
        });
        firstRunPending = status.pending === true;
    } catch {
        // A host/development launch may not install the launcher marker. That is not a
        // failure of the ordinary login path. It is deliberately not cached: acknowledging
        // the marker must be visible to the very next entry navigation.
    }
    return { initialized, firstRunPending };
}

router.beforeEach(async (to, from) => {
    migrateLegacyWorkspace();
    const token = localStorage.getItem("xihe-token"),
        requiresAuth = to.matched.some((r) => r.meta?.requiresAuth);

    const firstRunProviderSetupPending =
        Boolean(token) &&
        localStorage.getItem("xihe-user") !== null &&
        sessionStorage.getItem("xihe:first-run-provider-setup") === "1";
    if (
        firstRunProviderSetupPending &&
        !(to.name === "onboarding" && to.query.providerSetup === "1")
    ) {
        return {
            name: "onboarding",
            query: { providerSetup: "1", redirect: to.fullPath },
        };
    }

    if (!token && isEntryRouteName(to.name)) {
        const bootstrap = await resolveBootstrap();
        const asksForFirstRun = to.name === "onboarding" && to.query.firstRun === "1";
        if (bootstrap.firstRunPending && !asksForFirstRun) {
            if (to.name === "onboarding") {
                return {
                    name: "onboarding",
                    query: { ...to.query, firstRun: "1" },
                };
            }
            return {
                name: "onboarding",
                query: { firstRun: "1", redirect: to.fullPath },
            };
        }
        if (!bootstrap.firstRunPending && asksForFirstRun) {
            // task-1668 ④: `seed-admin=false` has no credential to disclose. A stale
            // `?firstRun=1` (LoginView's old fallback, a bookmark, or an acknowledged
            // first run) must render the account-creation form directly — not mount
            // FirstRunAccount and turn its expected 403 into a dead end.
            const query = { ...to.query };
            delete query.firstRun;
            return { name: "onboarding", query };
        }
        if (to.name === "login" && !bootstrap.initialized) {
            return { name: "onboarding", query: { redirect: to.fullPath } };
        }
    }

    if (requiresAuth && !token) {
        const bootstrap = await resolveBootstrap();
        // PLAN-0612 T6.3：入口判定抽成纯函数（`lib/authEntry.ts`），才能对"仍跳 /login"这类回归
        // 做单测。PLAN-0758 后只剩 onboarding / login 两态。
        const entry = resolveUnauthenticatedEntry(bootstrap);
        if (entry === "onboarding") {
            return {
                name: "onboarding",
                query: bootstrap.firstRunPending
                    ? { firstRun: "1", redirect: to.fullPath }
                    : { redirect: to.fullPath },
            };
        }
        return { name: "login", query: { redirect: to.fullPath } };
    } else if (
        isEntryRouteName(to.name) &&
        shouldBounceEntryToWorkspace(Boolean(token), localStorage.getItem("xihe-user") !== null) &&
        !(to.name === "onboarding" && to.query.providerSetup === "1")
    ) {
        // task-224 档 3（守卫语义，**行为变更**）：旧判据是"localStorage 里有 token 就弹走"，
        // 于是半个会话（token 残留、user 已没了，或 token 早已过期但没被校验）也会被当成
        // 已登录弹进 /workspace —— 那正是"12 个并发 401"的起点。新判据要求**会话材料齐备**
        // （token + 缓存 user 都在）才让路；不齐备就停在入口页，用户看见的是登录表单而不是
        // 一次进站即被踢出的闪烁。
        // 影响面（显式记录）：完整会话下"已登录误访问 /login"的体验**不变**（照旧弹 /workspace）；
        // 变的是残 token 场景 —— 现在停在登录页。登录成功仍由 `LoginView` 消费 `?redirect=`。
        return { path: "/workbench" };
    }

    if (token) {
        const routeWorkspaceId =
            typeof to.params.workspaceId === "string" ? to.params.workspaceId : "";
        if (routeWorkspaceId && !isUuid(routeWorkspaceId)) {
            // task-537：**先验形状再写上下文**。之前把非 UUID 直接写进 tab 上下文，
            // 孩子们的首个请求就带着它出去，CP 400（`X-Workspace-Id must be a UUID`），
            // 页面只剩左栏空态 —— 把「错」伪装成「空」。这里清掉上下文并回工作区列表，
            // 由列表页给出明确文案（
            // `?invalidWorkspace=1`），所以既不发明知会失败的请求，也不进死路。
            clearTabWorkspace();
            return { name: "workbench-home", query: { invalidWorkspace: "1" } };
        }
        if (routeWorkspaceId) {
            // Set the tab workspace before child components issue their first
            // request; WorkspaceView then validates access with CP.
            writeTabWorkspaceId(routeWorkspaceId);
        } else if (to.name === "workbench-home") {
            // task-111 / H4-c：**显式去 picker 的意图优先于任何 tab 上下文**。
            // `/workspace` 是旧模块入口 → 路由表 redirect → `workbench-home`；只要这次导航
            // 来自该入口，用户要的就是选择面。先读 tab 上下文会把它送进 `/workbench/<id>`，
            // picker 根本不可达 —— 这不是恢复策略的差异，而是判据被消费得太晚。
            // 判据唯一来源见 `lib/lastLocation.ts#isExplicitPickerEntry`；这里不再写路径字面量。
            if (isExplicitPickerEntry(to)) return true;
            const tabWorkspaceId = readTabWorkspaceId();
            // task-34 ④（DSD-1472 ②）：tab 上下文负责「本 tab 属于哪个工作区」，上一跳负责
            // 「停在哪一页」。两条同时成立才合成页级落点：
            //  - 上一跳**同工作区** ⇒ 按它恢复页级（会话页/环境/定时任务/资源/成员/设置）；
            //  - 上一跳**属于别的工作区** ⇒ 上下文优先，落本工作区的会话列表页
            //    —— 上一跳是跨 tab 的，拿它定位会把本 tab 拖进另一个工作区。
            const last = readLastLocation();
            if (tabWorkspaceId) {
                if (last && last.kind === "workspace" && last.workspaceId === tabWorkspaceId) {
                    const restored = resolveLastLocationTarget(last);
                    if (restored) return { path: restored, query: to.query };
                }
                return { path: workspacePath(tabWorkspaceId), query: to.query };
            }
            // task-145 ①（Lead 2026-11-17 裁定）：**站内到达 `workbench-home` 一律不恢复**。
            // 上一跳的用途只有「冷启回到停下的地方」；站内主动去 picker 的都是显式意图 —— 删工作区
            // （`WorkspaceSettingsView.vue:322-326`）、工作区不可访问（`:231`）、上下文冲突回弹
            // （`WorkspaceView.vue:368`）。判据 = `from.matched.length > 0`（非 START_LOCATION），
            // 理由与「一种入口冒充全集」的教训见 `lib/lastLocation.ts#isColdEntryNavigation`。
            if (!isColdEntryNavigation(from)) {
                // task-145 ②：站内**从某个工作区**回弹到这里 ⇒ 那个工作区刚被判不可用（已删/无权/
                // 上下文冲突）。指向它的上一跳已失效，顺手忘掉，否则下一次冷启还会被送过去。
                // 只清命中项：上一跳是跨 tab 的，别的 tab 可能正健康地停着另一个工作区。
                // 显式 picker 导航（站内 `/workspace`，带 `redirectedFrom`）不算「判死」——
                // 用户只是要选择面，不该顺手抹掉刚停下的落点记忆。
                const fromWorkspaceId =
                    typeof from.params.workspaceId === "string" ? from.params.workspaceId : "";
                if (fromWorkspaceId && !isExplicitPickerEntry(to)) {
                    forgetLastLocationForWorkspace(fromWorkspaceId);
                }
                return true;
            }
            // task-111 / H1：**tab 上下文（sessionStorage，逐 tab）优先** —— 只有本 tab
            // 没有上下文时才读跨 tab 的上一跳（localStorage）。两个 tab 各停一处时，
            // 本 tab 重载必须回本 tab 的落点，不能被另一 tab 的最后写点拖走。
            // `resolveLastLocationTarget` 对坏值 fail-closed（非 UUID 不恢复），不会把
            // 守卫弹进 invalid-workspace 反弹。
            const restored = resolveLastLocationTarget(last);
            if (restored) {
                return { path: restored, query: to.query };
            }
        }
    }

    return true;
});

/**
 * task-111 / D-1754 ①：上一跳（`xihe-last-location`）的**唯一写点**。
 *
 * 写点必须是 `afterEach`（卡面 H2）：导航被守卫 redirect 时（非 UUID 深链、入口
 * 弹走等），`afterEach` 只对**真正落地**的那次导航触发 —— redirect 目标不会被记成
 * 上一跳；写点若在 `beforeEach`，被弹走的深链目标会先被写下来，冷启恢复就会撞回
 * 那个根本到不了的目标。哨兵：`plan-0608-browser.spec.ts`（只读，不许编辑）。
 */
router.afterEach((to, _from, failure) => {
    // 取消/重复（duplicated）的导航没有「到达」新位置，不写。
    if (failure) return;
    const workspaceId = typeof to.params.workspaceId === "string" ? to.params.workspaceId : null;
    writeActiveRouteWorkspaceId(workspaceId && isUuid(workspaceId) ? workspaceId : null);
    const entry = lastLocationForRoute(to);
    if (entry) writeLastLocation(entry);
    void consumeRouteFocus(to);
});

export default router;
