import type { Component } from "vue";

/**
 * 工作区内部二级页清单（PLAN-0773 `M4-4` / `task-190`）。
 *
 * <p><b>唯一来源是路由表</b>，不是本文件：每页在 `router/index.ts` 的 `/workbench/:workspaceId`
 * 子路由上带 `meta.workspacePage = { id, labelKey, order, icon }`；本文件只提供**类型与纯函数**，
 * 不持有任何页面清单、不持有路径段。判据（可复算）：本文件里除 `/workbench` 根前缀外**不得出现
 * 第 2 个路径字面量**，也不得出现页面名字符串 —— 一旦出现，说明清单被手写回来了（同
 * `lib/globalModules.ts` 立的同一条判据，那边管全局模块，这边管工作区内页，互不 import）。</p>
 *
 * <p><b>为什么不在 `lib/globalModules.ts` 里加</b>（`task-189` / ui-2 已确认）：全局条是**跨模块**的
 * 导航（工作台 / 资源 / 设置），工作区二级页是**工作区容器内部**的导航（概览 / 环境 / 任务 /
 * 决策 / 设置等）—— 两层导航不是同一份清单，硬并成一个数组会让全局模块与工作区页面混为一谈。</p>
 */

export const WORKSPACE_PAGE_META_KEY = "workspacePage";

/** 工作区根前缀（唯一的路径字面量，供拼带 id 的地址用；页面段一律由路由生成本身）。 */
export const WORKSPACE_ROOT_PREFIX = "/workbench";

/**
 * task-2225：左栏会话栏常驻于工作台入口、工作区概览与具体会话页。
 *
 * <p>工作台 picker 与工作区概览需要直接回答“有哪些会话”，因此搜索、工作区分组与
 * 会话项必须在左栏常驻；进入具体会话后继续复用同一份列表。任务、决策、成员、资源、
 * 自动化、环境与设置页仍不常驻会话栏，避免把工作区层级和会话层级混在一起。</p>
 *
 * <p>判据按**路由 name**（路由表自己的稳定标识），不按路径前缀 —— 前缀会让
 * `/workbench/:id/*` 下所有页都被当成会话面。</p>
 */
export const SIDEBAR_SESSION_ROUTES = [
    "workbench-home",
    "workbench-workspace",
    "workbench-session",
    "standalone-chat",
] as const;

export function isSidebarSessionRoute(name: unknown): boolean {
    return SIDEBAR_SESSION_ROUTES.some((routeName) => routeName === name);
}

/** 路由 `meta.workspacePage` 的形状（挂在路由记录上，由本文件的守卫函数校验）。 */
export interface WorkspacePageMeta {
    /**
     * 稳定 id：导航锚点、图标映射与测试都用它，不用页面名。
     *
     * <p>`overview` 是工作区根地址；具体会话不进入二级导航。</p>
     */
    id:
        | "overview"
        | "environment"
        | "scheduled-tasks"
        | "tasks"
        | "decisions"
        | "settings"
        | "resources"
        | "members";
    /** i18n 标签 key（两侧 locale 必须都有 —— 缺失由 `lint:i18n` 拦）。 */
    labelKey: string;
    /** 导航顺序（与路由声明顺序解耦：改路由顺序不该改导航顺序）。 */
    order: number;
    /** 图标（`@lucide/vue` 组件）；缺省时导航用 `Circle` 兜底而不是留空。 */
    icon?: Component;
}

export interface WorkspaceNavItem {
    id: WorkspacePageMeta["id"];
    labelKey: string;
    /** 路由记录 name（激活态判定用 name 而不是字符串比路径）。 */
    name: string;
    /** 带当前工作区 id 的地址（由 `router.resolve` 生成，不是手拼）。 */
    path: string;
    icon?: Component;
}

/** 类型守卫：`RouteMeta` 是开放字典，取出来必须先验形再当结构化数据用。 */
export function isWorkspacePageMeta(value: unknown): value is WorkspacePageMeta {
    if (typeof value !== "object" || value === null) return false;
    const candidate = value as Record<string, unknown>;
    return (
        typeof candidate.id === "string" &&
        typeof candidate.labelKey === "string" &&
        typeof candidate.order === "number"
    );
}

/** 从路由 meta 里取工作区页元数据（取不到就是 `undefined`，即「这条路由不是工作区二级页」）。 */
export function workspacePageOfMeta(meta: unknown): WorkspacePageMeta | undefined {
    if (typeof meta !== "object" || meta === null) return undefined;
    const candidate = (meta as Record<string, unknown>)[WORKSPACE_PAGE_META_KEY];
    return isWorkspacePageMeta(candidate) ? candidate : undefined;
}
