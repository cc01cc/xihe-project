export const messages = {
    "zh-Hans": {
        workspaceNav: {
            // PLAN-0773 M4-4（task-190）：工作区内部二级导航与面包屑的文案。
            // 页面清单不在这里 —— 标签 key 挂在路由 `meta.workspacePage.labelKey` 上。
            ariaLabel: "工作区导航",
            breadcrumbLabel: "工作区导航位置",
            workspaceContainer: "工作区",
            // task-1564 / D-1963：工作区**根页**是只读「概览」（`/workspace/:id`）。
            overview: "概览",
            // task-1753：工作区首页表达的是「这个工作区里的会话面」，不再重复全局模块名。
            // 路由 meta 仍用 `workspaceNav.workbench` 这个 key（改 key 要动路由表，且会与
            // 全局模块的 `sidebar.workbench` 混淆）。
            // 旧 `sessions` 键随 task-1564 删除（导航项从路由表派生，页面清单不在本文件）。
            workbench: "会话",
            environment: "环境",
            scheduledTasks: "自动化任务",
            tasks: "任务",
            decisions: "决策",
            calendar: "日历",
            // PLAN-0773 M4-2（task-210）：本工作区资源页（`/workspace/:id/resources`）。
            resources: "资源",
            settings: "设置",
            // PLAN-0773 M4-3（task-236）：成员提升为一级页（order 45），导航标签同派生。
            members: "成员",
        },
    },
    en: {
        workspaceNav: {
            ariaLabel: "Workspace navigation",
            breadcrumbLabel: "Workspace location",
            workspaceContainer: "Workspace",
            overview: "Overview",
            workbench: "Sessions",
            environment: "Environment",
            scheduledTasks: "Automations",
            tasks: "Tasks",
            decisions: "Decisions",
            calendar: "Calendar",
            resources: "Resources",
            settings: "Settings",
            members: "Members",
        },
    },
};
