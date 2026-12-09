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
    ListChecks,
    Server,
    Settings,
    Users,
} from "@lucide/vue";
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
import { resolveEntryGuardRedirect } from "./entryGuard";
import {
    defaultLayerPath,
    defaultResourcePath,
    RESOURCES_ENTRY_PATH,
    RESOURCE_DEFS,
    SETTINGS_ENTRY_PATH,
} from "../lib/settingsIa";
import {
    normalizeResourceLayerQuery,
    resourceDetailRouteName,
    resourceDetailRoutePath,
} from "./resourceDetailRoutes";
import { resolveSettingsEntryRedirect } from "./settingsEntry";
import { LAYER_DOMAINS } from "../stores/config";
import { consumeRouteFocus } from "./focusTarget";
// 资源页宿主映射（PLAN-0772 M2 引入；PLAN-0773 M4-2 / task-210 搬到 `lib/resourceViews.ts`
// —— 工作区资源页要复用同一批视图组件，映射只能有一份，否则新增资源时两处必然漂）。
import { RESOURCE_VIEWS } from "../lib/resourceViews";
import { harnessHistoryRoute } from "../features/harness";
import { componentsCatalogRoute } from "./componentsCatalogRoute";
import { SETTINGS_LEGACY_INSTANCE_OPS_ROUTES } from "./settingsLegacyRedirects";

const RESOURCE_TOOL_DESCRIPTORS_ROUTE = "resources-tool-descriptors";
const RESOURCE_TOOL_FACES_ROUTE = "resources-tool-faces";

/**
 * task-1686：工具分类的唯一编辑入口搬到「资源 > 内置工具」。
 *
 * <p>旧书签有两种形态：顶级 `/settings/tool-faces`（下方 redirect）与
 * `/settings/{instance,workspace-default}/approval-policy?tab=tool-faces`（本守卫）。
 * 两者都 302 到资源区的分类页，**不保留双活页签**；否则同一张工具表仍会从审批策略进入。</p>
 */
function redirectLegacyToolFacesTab(to: RouteLocationNormalized): RouteLocationRaw | true {
    return to.query.tab === "tool-faces" ? { name: RESOURCE_TOOL_FACES_ROUTE } : true;
}

/**
 * task-96：旧智能体资源 URL 302 到成员页（INSTANCE → 组织成员，WORKSPACE → 工作区成员）。
 * 不返回 404；302 语义留在本文件，legacyRoutes 仍只负责「已删除路径必须 404」。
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
        harnessHistoryRoute,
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
                            // 工作区根页 = 概览；会话从侧栏或概览的最近会话进入。
                            path: "",
                            name: "workbench-workspace",
                            component: () =>
                                import("../features/workspace/pages/WorkbenchView.vue"),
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
                                    order: 20,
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
                                    order: 30,
                                    icon: Gavel,
                                },
                            },
                        },
                        {
                            // 会话页在容器内部：不带 workspacePage / 工作区导航带；name 统一用 session。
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
                                    order: 70,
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
                                    order: 60,
                                    icon: CalendarClock,
                                },
                            },
                        },
                        {
                            /** PLAN-0773 M4-2：本工作区资源页；清单由 WorkspaceResourcesView 从 RESOURCE_DEFS 派生。 */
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
                                    order: 50,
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
                                    order: 80,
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
                                    order: 40,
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
            path: SETTINGS_ENTRY_PATH,
            component: () => import("../layouts/SettingsLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                {
                    // 默认层按权限投影选择：实例内容可读才进实例层，否则直接进个人层。
                    path: "",
                    component: () => import("../views/settings/SettingsEntryView.vue"),
                    meta: { entryFromHome: "settings" as const },
                    beforeEnter: async () => resolveSettingsEntryRedirect(),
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
                /** task-485：agent-profile 撤出设置区，旧深层链接 302 到成员管理，不做 404。 */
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
                    // task-1686：工具分类已归位到「资源 > 内置工具 > 分类」；旧书签 302 到分类页，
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
                    path: "file-storage",
                    name: "settings-file-storage",
                    component: () => import("../views/settings/FileStorageSettingsView.vue"),
                    meta: { settingsLayer: "instance" },
                },
                {
                    /**
                     * WUI-006（方案 A）：网络代理只读入口。
                     *
                     * 与 monitoring/data 同形：不是配置域，路径不进 LAYER_DOMAINS，因此
                     * settingsLayer 必须显式写。页面只复用既有
                     * GET /instance/mcp/runtimes/node/proxy 与 GET /provider-connections，
                     * 不新增实例级代理写 API。
                     */
                    path: "network-proxy",
                    name: "settings-network-proxy",
                    component: () => import("../views/settings/NetworkProxyView.vue"),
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
                /**
                 * Settings IA canonical scheme:
                 * - config domains: `/settings/{layer}/{domain}`
                 * - instance operations/security: flat `/settings/{name}`
                 *
                 * Old `/settings/instance/{name}` bookmarks redirect to the flat route.
                 * These are redirect records only; no second page component is registered here.
                 */
                ...SETTINGS_LEGACY_INSTANCE_OPS_ROUTES,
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
             * task-934：/scheduled-tasks 是全局顶层落点，与工作区子路由是两个面。
             * 路径必须写字面量（静态滚动门只认字面量）；同源性由 route-registry 与单测逐项解析保证。
             */
            path: "/scheduled-tasks",
            name: "scheduled-tasks-overview",
            component: () => import("../views/scheduledTasks/ScheduledTasksOverviewView.vue"),
            meta: { requiresAuth: true },
        },
        {
            /**
             * PLAN-0772 M2：资源面独立顶层入口；旧 /settings 资源路径一次性删除、不留 redirect。
             * 已删除路径清单唯一单源是 lib/legacyRoutes.ts；层走 ?layer=，knowledge 单独缺口落点。
             */
            path: RESOURCES_ENTRY_PATH,
            component: () => import("../layouts/ResourcesLayout.vue"),
            meta: { requiresAuth: true },
            children: [
                {
                    path: "",
                    meta: { entryFromHome: "resources" as const },
                    redirect: () => defaultResourcePath(),
                },
                {
                    /**
                     * task-1857 / D-2003：资源区「工具 > 内置工具」主入口。
                     *
                     * <p>schema-driven descriptors：instance sets defaults/hard bounds, workspace
                     * narrows, session sets actual values. `ToolFacesView` remains a secondary
                     * classification surface; it is not folded into this page.</p>
                     */
                    path: "tool-descriptors",
                    name: RESOURCE_TOOL_DESCRIPTORS_ROUTE,
                    component: RESOURCE_VIEWS["tool-descriptors"],
                    meta: { resourceId: "tool-descriptors" },
                },
                {
                    path: "tool-faces",
                    name: RESOURCE_TOOL_FACES_ROUTE,
                    component: RESOURCE_VIEWS["tool-faces"],
                    props: {
                        embedded: true,
                        scopeLock: "instance" as const,
                        titleKey: "settings.builtInToolsClassificationTitle",
                        descriptionKey: "settings.builtInToolsClassificationDescription",
                        readOnlyKey: "settings.builtInToolsClassificationReadOnly",
                    },
                    meta: { resourceId: "tool-faces" },
                },
                {
                    path: "model-templates",
                    name: "resources-model-templates",
                    component: RESOURCE_VIEWS["model-templates"],
                    meta: { resourceId: "model-templates" },
                },
                {
                    path: "agent-templates",
                    name: "resources-agent-templates",
                    component: RESOURCE_VIEWS["agent-templates"],
                    meta: { resourceId: "agent-templates" },
                },
                ...RESOURCE_DEFS.filter((def) => (def.gaps ?? []).length === 0).map((def) => ({
                    path: def.id,
                    name: `resources-${def.id}`,
                    component: RESOURCE_VIEWS[def.id],
                    meta: { resourceId: def.id },
                })),
                /** task-228：按资源静态展开详情路由，保证 meta.resourceId 可查、层 tab 不回落。 */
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
                    /** 知识库无实体（G3）；仍注册详情落点以呈现「没有详情面」诚实态，而非 404。 */
                    path: resourceDetailRoutePath("knowledge"),
                    name: resourceDetailRouteName("knowledge"),
                    component: () => import("../views/resources/ResourceDetailView.vue"),
                    meta: { resourceId: "knowledge" },
                    beforeEnter: normalizeResourceLayerQuery("knowledge"),
                },
                /** task-96：智能体资源页已摘除，列表与详情旧 URL 都 302 到成员页。 */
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
        componentsCatalogRoute,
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

router.beforeEach(async (to, from) => {
    migrateLegacyWorkspace();
    const token = localStorage.getItem("xihe-token"),
        requiresAuth = to.matched.some((r) => r.meta?.requiresAuth);

    const entryRedirect = await resolveEntryGuardRedirect({ to, token, requiresAuth });
    if (entryRedirect) return entryRedirect;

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

/** task-111：上一跳唯一写点必须在 afterEach，只记录真正落地的导航。 */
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
