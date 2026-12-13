/**
 * 路由表的**工作台 / 工作区容器**分段。
 *
 * <p>从 `router/routes.ts` 按用途再拆一段；`routes.ts` 只做拼接，导出名不变。</p>
 */

import type { RouteRecordRaw } from "vue-router";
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

import { WORKSPACE_PICKER_PATH } from "../lib/routes";
import { harnessHistoryRoute } from "../features/harness";

export const workbenchRoutes: RouteRecordRaw[] = [
    {
        path: "/",
        redirect: "/workbench",
    },
    harnessHistoryRoute,
    {
        // 旧模块入口 /workspace → /workbench。工作区容器在
        // `/workbench/:workspaceId/**`；这里只保留旧模块入口这一个 redirect，
        // query/hash 原样透传。
        // 路径取 `WORKSPACE_PICKER_PATH`：它是「显式进 picker」的唯一锚点，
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
                // 工作台详情页（含工作区选择器）。
                name: "workbench-home",
                // With no tab context this is the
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
                // 工作区内部二级导航的外壳。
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
                        component: () => import("../features/workspace/pages/WorkbenchView.vue"),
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
                        // 工作区级任务记录。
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
                        // 决策记录三屏视图。
                        path: "decisions",
                        name: "workspace-decisions",
                        component: () => import("../features/workspace/pages/DecisionsView.vue"),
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
                                // 环境是低频排障面，排到设置之前。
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
                                // 自动化任务排在资源之后。
                                order: 60,
                                icon: CalendarClock,
                            },
                        },
                    },
                    {
                        /** 本工作区资源页；清单由 WorkspaceResourcesView 从 RESOURCE_DEFS 派生。 */
                        path: "resources",
                        name: "workspace-resources",
                        component: () =>
                            import("../features/workspace/pages/WorkspaceResourcesView.vue"),
                        meta: {
                            workspacePage: {
                                id: "resources",
                                labelKey: "workspaceNav.resources",
                                // 目标序
                                // 概览 10 → 工作台 20 → 成员 30 → 资源 40 → 自动化任务 50 → 环境 60 → 设置 70。
                                // 成员/资源是日常协作面，环境是低频排障面，设置最低频且含危险动作 ——
                                // 旧序把低频项排在前面（用户批注「这几个标签感觉顺序需要调整」）。
                                order: 50,
                                icon: Boxes,
                            },
                        },
                    },
                    {
                        // 工作区配置层不在 UI（域段路由 /settings/:domain 不存在）。
                        // 工作区层配置页由 per-workspace 层路由承担。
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
                        // 成员是一级页，不是设置页 tab。
                        // 成员排在 30（日常协作面，紧跟工作台）。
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
];
