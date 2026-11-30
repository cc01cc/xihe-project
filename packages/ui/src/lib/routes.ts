import type { WorkspacePageMeta } from "./workspacePages";

/**
 * 工作台模块的**旧模块入口** `/workspace`：路由表把它声明成 redirect 记录
 * （⇒ `/workbench` 的 `workbench-home`，无 tab 上下文时渲染 `WorkspacePicker`）。
 *
 * <p><b>为什么是一处定义</b>：这个路径有两个互不相邻的消费者 —— ① 路由表的 redirect 记录；
 * ② `lib/lastLocation.ts#isExplicitPickerEntry`（task-111 / H4-c：**冷启显式进 picker 不是
 * 恢复入口**，否则上一跳会劫持用户「我要选择面」的显式意图；站内到达已由 task-145 ① 的冷启
 * 判据整体挡住）。两处各写一个字面量时，改名不会有任何红点，只会让 H4-c 判据静默失效
 * （`redirectedFrom.path` 再也对不上）。</p>
 */
export const WORKSPACE_PICKER_PATH = "/workspace";

/**
 * 工作区**根地址**（task-1655）：Workbench > Workspace 后，根地址就是工作台页。
 *
 * <p>凡是「进入工作区」而不指定页的地方（建工作区成功后、返回工作区、面包屑根段）都用它，
 * 语义是「带我到这个工作区的工作台」。概览是二级页 `/overview`，不再占根地址。</p>
 */
export function workspacePath(workspaceId: string): string {
    return `/workbench/${encodeURIComponent(workspaceId)}`;
}

/**
 * 工作区**工作台**地址（task-1655）：与工作区根地址同址。
 *
 * <p>高频动作（新建会话、导入源、关闭末页签回落）一律落这里；落根地址只会让概览页原地
 * 消费不到它们的 query（task-147 / DSD-1514「点了没反应」的回归形态）。</p>
 */
export function workspaceSessionsPath(workspaceId: string): string {
    return workspacePath(workspaceId);
}

/** 工作区**概览**地址（task-1655）：工作台内的只读概览，不再是工作区根地址。 */
export function workspaceOverviewPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/overview`;
}

export function workspaceSessionPath(workspaceId: string, sessionId: string): string {
    return `${workspacePath(workspaceId)}/session/${encodeURIComponent(sessionId)}`;
}

export function workspaceScheduledTasksPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/scheduled-tasks`;
}

export function workspaceSettingsPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/settings`;
}

export function workspaceEnvironmentPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/environment`;
}

export function workspaceResourcesPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/resources`;
}

export function workspaceMembersPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/members`;
}

export function workspaceTasksPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/tasks`;
}

export function workspaceDecisionsPath(workspaceId: string): string {
    return `${workspacePath(workspaceId)}/decisions`;
}

/**
 * task-34 / DSD-1472 ②：工作区**页级**地址（页 id 取自路由 `meta.workspacePage.id`）。
 *
 * <p><b>为什么这里要有一份页 id 清单</b>：上一跳（`lib/lastLocation.ts`）必须能把「停在哪一页」
 * 复原成地址，而它跑在 router 之外（router 反过来 import 它）⇒ 不能读 `router.resolve`。
 * 清单与路由表的一致性由**机器判据**兜底，不靠人记：`src/router/__tests__/lastLocationRestore.spec.ts`
 * 遍历 `router.getRoutes()` 的 `meta.workspacePage`，断言每页的
 * `router.resolve({ name, params }).path` 与本函数的输出逐字节相同 —— 改路径段或加页漏登记都会红。</p>
 *
 * <p>会话页（`/session/:id`）**不是**二级页：它的位置由 sessionId 表达，不进这份清单。</p>
 */
export const WORKSPACE_PAGE_IDS = [
    "overview",
    "workbench",
    "environment",
    "scheduled-tasks",
    "tasks",
    "decisions",
    "resources",
    "members",
    "settings",
] as const satisfies readonly WorkspacePageId[];

export type WorkspacePageId = WorkspacePageMeta["id"];

export function isWorkspacePageId(value: unknown): value is WorkspacePageId {
    return typeof value === "string" && (WORKSPACE_PAGE_IDS as readonly string[]).includes(value);
}

/** 页 id → 地址（`workbench` 是工作区根地址；`overview` 是其下的二级页）。 */
export function workspacePagePath(workspaceId: string, page: WorkspacePageId): string {
    switch (page) {
        case "overview":
            return workspaceOverviewPath(workspaceId);
        case "workbench":
            return workspaceSessionsPath(workspaceId);
        case "environment":
            return workspaceEnvironmentPath(workspaceId);
        case "scheduled-tasks":
            return workspaceScheduledTasksPath(workspaceId);
        case "tasks":
            return workspaceTasksPath(workspaceId);
        case "decisions":
            return workspaceDecisionsPath(workspaceId);
        case "resources":
            return workspaceResourcesPath(workspaceId);
        case "members":
            return workspaceMembersPath(workspaceId);
        case "settings":
            return workspaceSettingsPath(workspaceId);
    }
}

/**
 * task-373 / `D-1228`：独立会话（无工作区）的聊天地址。
 * 与 `workspaceSessionPath` 并列而不是复用 —— 独立会话没有 workspace 段，也不写 tab 工作区上下文。
 */
export function standaloneChatPath(sessionId: string): string {
    return `/chat/${encodeURIComponent(sessionId)}`;
}
