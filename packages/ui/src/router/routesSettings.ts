/**
 * 路由表的**设置 / 资源 / 成员 / 定时任务**分段。
 *
 * <p>从 `router/routes.ts` 按用途再拆一段；`routes.ts` 只做拼接，导出名不变。</p>
 */

import type { RouteRecordRaw } from "vue-router";
import { defaultLayerPath, SETTINGS_ENTRY_PATH } from "../lib/settingsIa";
import { resolveSettingsEntryRedirect } from "./settingsEntry";
import { LAYER_DOMAINS } from "../stores/config";
import { redirectLegacyToolFacesTab, RESOURCE_TOOL_FACES_ROUTE } from "./routeHelpers";

export const settingsRoutes: RouteRecordRaw[] = [
    {
        /**
         * 设置区不复用 AppLayout，层进 URL。
         *
         * 只注册矩阵里存在的「层×域」组合（并域后 8 + 5）——不存在的组合根本不匹配，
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
            // 组页路由不存在。`model-config` / `agent-config` 由下面的
            // `LAYER_DOMAINS` 循环注册成**一域一页**；旧组页/单域两套路由并成一套。
            ...LAYER_DOMAINS.instance.map((domain) => ({
                path: `instance/${domain}`,
                name: `settings-instance-domain-${domain}`,
                component: () => import("../views/settings/SettingsDomainView.vue"),
                props: { layer: "instance" as const, domain },
                meta: { settingsLayer: "instance" as const, settingsDomain: domain },
                beforeEnter: domain === "approval-policy" ? redirectLegacyToolFacesTab : undefined,
            })),
            ...LAYER_DOMAINS.user.map((domain) => ({
                path: `user/${domain}`,
                name: `settings-user-domain-${domain}`,
                component: () => import("../views/settings/SettingsDomainView.vue"),
                props: { layer: "user" as const, domain },
                meta: { settingsLayer: "user" as const, settingsDomain: domain },
            })),
            // 共享工作区默认层。域集来自 stores/config 的
            // WORKSPACE_WRITABLE 镜像 —— 是 **4 个 UI 域**（4 个行为域；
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
                beforeEnter: domain === "approval-policy" ? redirectLegacyToolFacesTab : undefined,
            })),
            // 旧路径 redirect：层不进 URL 时代的入口
            {
                path: "workspace-default",
                redirect: () => defaultLayerPath("workspace-default"),
            },
            /** agent-profile 撤出设置区，旧深层链接 302 到成员管理，不做 404。 */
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
                // 工具分类在「资源 > 内置工具 > 分类」；旧书签 302 到分类页，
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
                 * 网络代理只读入口。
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
             * 授权总览 = **已登录者视角**。与 `monitoring` /
             * `data` 同形：不是配置域，路径不进 `LAYER_DOMAINS`，所以 `settingsLayer`
             * **必须显式写**（`lib/settingsIa.ts` 的 `settingsLayerForPath` 对未知路径
             * 一律兜底 "instance"，靠兜底写层就是隐式 bug；本行由
             * `router/__tests__/authorizationOverviewRoute.spec.ts` 钉住）。
             */
            {
                path: "authorization-overview",
                name: "settings-authorization-overview",
                component: () => import("../views/settings/AuthorizationOverviewView.vue"),
                meta: { settingsLayer: "instance" },
            },
            {
                // principal-grants 不存在；旧书签落到替代页
                path: "principal-grants",
                redirect: { name: "settings-presets" },
            },
            {
                // 层×域矩阵里没有的组合（含手输 URL 与外部书签）⇒ 404 视图。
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
         * 组织成员页。
         * 实例级面（org-units 契约明写 org 与 workspace 平行、不过滤工作区），进全局
         * rail 第 4 项；与工作区容器页 /workbench/:id/members（成员资格面）
         * 是两个面、两条入口，不互相挂载。GlobalRail 在 App.vue 全局渲染，本页不带工作区
         * 上下文。当前只读：写面按钮禁用 + 说明。
         */
        path: "/members",
        name: "org-members",
        component: () => import("../features/org-members/pages/OrgMembersView.vue"),
        meta: { requiresAuth: true },
    },
    // 全局「消息」页，与 /members 同形（无工作区上下文）。
    {
        path: "/notifications",
        name: "notifications",
        component: () => import("../features/notifications/pages/NotificationsView.vue"),
        meta: { requiresAuth: true },
    },
    {
        // 日历是实例级、跨工作区的全局一级模块。
        path: "/calendar",
        name: "calendar",
        component: () => import("../features/calendar/pages/CalendarView.vue"),
        meta: { requiresAuth: true },
    },
    {
        /**
         * /scheduled-tasks 是全局顶层落点，与工作区子路由是两个面。
         * 路径必须写字面量（静态滚动门只认字面量）；同源性由 route-registry 与单测逐项解析保证。
         */
        path: "/scheduled-tasks",
        name: "scheduled-tasks-overview",
        component: () => import("../views/scheduledTasks/ScheduledTasksOverviewView.vue"),
        meta: { requiresAuth: true },
    },
];
