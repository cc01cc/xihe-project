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
            sessionsIndex: "会话索引",
            environment: "环境",
            scheduledTasks: "自动化任务",
            tasks: "任务",
            decisions: "决策",
            calendar: "日历",
            calendarSidebar: {
                newEvent: "新建日程",
                sourcesTitle: "日历",
                personal: "我的日程",
                team: "团队忙闲",
                teamHint: "只显示时间块、归属与忙闲，不显示标题或参与者。",
                teamLoading: "团队忙闲加载中…",
                today: "今天",
                todayLabel: "{date}，今天",
                localTime: "本地",
            },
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
            sessionsIndex: "Session index",
            environment: "Environment",
            scheduledTasks: "Automations",
            tasks: "Tasks",
            decisions: "Decisions",
            calendar: "Calendar",
            calendarSidebar: {
                newEvent: "New event",
                sourcesTitle: "Calendars",
                personal: "My calendar",
                team: "Team availability",
                teamHint: "Shows time blocks and status only, never titles or participants.",
                teamLoading: "Loading team availability…",
                today: "Today",
                todayLabel: "{date}, today",
                localTime: "Local",
            },
            resources: "Resources",
            settings: "Settings",
            members: "Members",
        },
    },
};
