import type { Component } from "vue";
import { Boxes, Briefcase, Inbox, ListChecks, Network, Settings } from "@lucide/vue";
import {
    defaultLayerPath,
    DOMAIN_LABEL_KEY,
    domainsForLayer,
    RESOURCE_DEFS,
    resourcePath,
    settingsDomainPath,
} from "./settingsIa";

/**
 * GlobalRail 的模块表 + 每模块的二级菜单项（`task-189` / `D-896` / `BL-578` / `BL-584`）。
 *
 * <p><b>为什么要有这一份</b>：`D-896` 把二级菜单定为折叠态的**可读性必需品**（折起来只剩 56px
 * 图标，悬浮菜单是唯一能知道「这个图标是什么」的通道），并且要求**内容由 SSOT 派生**——
 * 「手写清单 = 缺陷」。所以本文件的职责只有一处：**把已有的 SSOT 投影成菜单项**，不新增任何
 * 页面清单、不复制任何路由字面量：
 * - 模块「资源」的子项 = `RESOURCE_DEFS`（`settingsIa.ts:204-281`，PLAN-0772 M2 的唯一一份资源×层矩阵）；
 * - 模块「设置」的子项 = `domainsForLayer("instance")` + `DOMAIN_LABEL_KEY`（`settingsIa.ts:57-91`），
 *   路径由 `settingsDomainPath()` 生成（`:131`）；
 * - 模块「工作台」的子项由它自己的落地路由派生（工作台模块内部的对象不是全局导航的条目）。
 *
 * <p>判据（可复算）：本文件**不得出现** `/resources/`、`/settings/instance/` 这类路径字面量，
 * 也不得出现域/资源的名字字符串 —— 一旦出现就说明有人把清单手写回来了。
 */
export type GlobalModuleId =
    | "workbench"
    | "notifications"
    | "org-members"
    | "resources"
    | "scheduled-tasks"
    | "settings";

export interface GlobalMenuItem {
    /** 稳定 id：资源 id / 配置域 id / 工作台自身。 */
    id: string;
    /** i18n 标签 key（资源与域都直接复用 SSOT 里的那个 key）。 */
    labelKey: string;
    /** 目标路由（由 SSOT 的路径函数生成，不写死）。 */
    path: string;
}

export interface GlobalModuleDef {
    id: GlobalModuleId;
    labelKey: string;
    icon: Component;
    /** 模块的路径前缀（激活态判定用；不是落地页 —— 落地页是 `path`）。 */
    basePath: string;
    /** 点一级项时去哪（模块落地页）。 */
    path: string;
    /** 二级菜单项（悬浮/点击/键盘打开）。 */
    items: readonly GlobalMenuItem[];
}

/**
 * 工作台模块只有一条全局路由（工作台内部的对象由页签承担，不是全局导航条目），
 * 因此它的二级菜单**只有一项**：回到工作台本身。**这一项也不是手写的路径字面量**，
 * 而是与 `GlobalRail` 的落地跳转同源（见 `WORKBENCH_PATH`）。
 */
export const WORKBENCH_PATH = "/workbench";

/**
 * 全局「消息」页的落地路径。
 *
 * <p>消息是跨工作区、跨会话的实例级读面，不能挂在某个工作区的左栏里；
 * 入口由本文件投影到 GlobalRail，与工作台/资源/设置同属全局层。</p>
 */
export const NOTIFICATIONS_PATH = "/notifications";

/**
 * 工作台的**容器前缀**（`/workspace/:id/**`）：模块入口搬到 `/workbench` 后，落在容器页时
 * rail 仍应点亮「工作台」—— 容器是工作台模块的**内容面**（task-34 前单一 basePath 同时覆盖两者）。
 *
 * <p>为什么不从 `lib/workspacePages.ts` 的 `WORKSPACE_ROOT_PREFIX` 导入：那两个文件**互不 import**
 * 是既有约定（`workspacePages.ts:10-14`：全局模块清单与容器内页清单是两份清单，硬并会让「工作台」
 * 在两处各出现一次而语义不同）。所以这里只持有**容器根**这一个字面量，不持有任何页面段。</p>
 */
const WORKBENCH_CONTAINER_PREFIX = "/workspace";

/**
 * 组织成员模块的落地路径（PLAN-0773 M3 / task-240，Lead 裁 (a)：实例级面进全局模块）。
 * 与工作台同构：模块只有一条全局路由，二级菜单只有「回到本页」一项，也不是手写路径字面量
 * —— 路由表里的 `/members` 与本常量同源（判据同 WORKBENCH_PATH 注释）。
 */
export const ORG_MEMBERS_PATH = "/members";

/**
 * 自动化任务总览的落地路径（task-11 / `D-1220` ③ 回退）。
 *
 * <p>为什么要有这个**显式常量**而不是像资源/设置那样由 `settingsIa.ts` 派生：它既不是配置域
 * 也不是资源，是**实例级的读面**（列表跨工作区聚合，数据面在 CP 的 `GET /api/v1/scheduled-tasks`，
 * 来源 task-10）。所以它和工作台 / 组织成员同一类：一条全局路由、二级菜单只有「回到本页」一项。</p>
 *
 * <p><b>与 `WORKBENCH_CONTAINER_PREFIX` 同一口径</b>：本文件只持有**这一个**字面量，不持有页面段；
 * 容器内的 `/workspace/:id/scheduled-tasks` 是**另一个面**（工作区作用域，本来就有），两者
 * 不互相挂载 —— 与「组织成员 `/members` vs 容器 `/workspace/:id/members`」是同一条既有裁定。</p>
 *
 * <p><b>「路由真的存在」这件事不由本注释保证</b>（task-934 的真实事故）：注释曾声称
 * 「路由表里的 `/scheduled-tasks` 与该常量同源」，而路由表当时根本没有这条记录 ⇒ 全局导航的
 * 「自动化任务」是死链（点击后 URL 逐字不变）。能用程序约束的规范不留在注释里：现在由
 * `packages/ui/scripts/check-route-registry.mjs`（普查门，任一模块路径 resolve 不到命名路由即
 * FAIL）与 `lib/__tests__/globalModules.spec.ts`（逐项 `router.resolve()` 断言）共同钉住。</p>
 */
export const SCHEDULED_TASKS_PATH = "/scheduled-tasks";

function resourceItems(): GlobalMenuItem[] {
    return RESOURCE_DEFS.map((def) => ({
        id: def.id,
        labelKey: def.labelKey,
        path: resourcePath(def.id),
    }));
}

function settingsItems(): GlobalMenuItem[] {
    return domainsForLayer("instance").map((domain) => ({
        id: domain,
        labelKey: DOMAIN_LABEL_KEY[domain],
        path: settingsDomainPath("instance", domain),
    }));
}

function workbenchItems(): GlobalMenuItem[] {
    return [{ id: "workbench", labelKey: "sidebar.workbench", path: WORKBENCH_PATH }];
}

export const GLOBAL_MODULES: readonly GlobalModuleDef[] = [
    {
        id: "workbench",
        labelKey: "sidebar.workbench",
        icon: Briefcase,
        basePath: WORKBENCH_PATH,
        path: WORKBENCH_PATH,
        items: workbenchItems(),
    },
    {
        id: "notifications",
        labelKey: "common.messages",
        icon: Inbox,
        basePath: NOTIFICATIONS_PATH,
        path: NOTIFICATIONS_PATH,
        items: [
            {
                id: "notifications",
                labelKey: "common.messages",
                path: NOTIFICATIONS_PATH,
            },
        ],
    },
    {
        id: "org-members",
        labelKey: "sidebar.orgMembers",
        // Lead 2026-11-13 裁：图标 Network（与成员页已用的 Users 区分，两个 Users 并列会点错）。
        icon: Network,
        basePath: ORG_MEMBERS_PATH,
        path: ORG_MEMBERS_PATH,
        items: [{ id: "org-members", labelKey: "sidebar.orgMembers", path: ORG_MEMBERS_PATH }],
    },
    {
        id: "resources",
        labelKey: "sidebar.resources",
        icon: Boxes,
        basePath: "/resources",
        path: resourcePath(RESOURCE_DEFS[0].id),
        items: resourceItems(),
    },
    {
        id: "settings",
        labelKey: "sidebar.settings",
        icon: Settings,
        basePath: "/settings",
        // 落地页与 `GlobalRail` 的「设置」跳转同一个派生函数（`settingsIa.ts:136`）。
        path: defaultLayerPath("instance"),
        items: settingsItems(),
    },
    {
        /**
         * task-11：原先是 rail 里的**工作区面板项**（`D-1220` ③ / task-365 C-1），随工作区上下文
         * 出现或消失 —— 同一个功能两种可见性。回退成**实例级模块**：入口恒在，作用域由数据面决定。
         *
         * <p>labelKey 复用 `workspaceNav.scheduledTasks`（zh「自动化任务」/ en「Automations」）——
         * 该键在两侧 locale 都已存在且值未被改动（`DSD-1490` 只冻结值，不禁复用为 labelKey），
         * 所以本模块**不需要新增 i18n 键**就能通过「两侧都能解析」的判据。</p>
         */
        id: "scheduled-tasks",
        labelKey: "workspaceNav.scheduledTasks",
        icon: ListChecks,
        basePath: SCHEDULED_TASKS_PATH,
        path: SCHEDULED_TASKS_PATH,
        items: [
            {
                id: "scheduled-tasks",
                labelKey: "workspaceNav.scheduledTasks",
                path: SCHEDULED_TASKS_PATH,
            },
        ],
    },
];

export function globalModule(id: GlobalModuleId): GlobalModuleDef {
    const def = GLOBAL_MODULES.find((candidate) => candidate.id === id);
    if (!def) throw new Error(`unknown global module: ${id}`);
    return def;
}

/**
 * 「当前路由是否落在该模块」。传给 `isActive`；也用于二级菜单项的选中态。
 * 前缀判定用 `/` 边界，避免 `/workspaces` 之类同前缀路径被误命中。
 */
export function isModulePathMatch(modulePath: string, routePath: string): boolean {
    if (routePath === modulePath) return true;
    return routePath.startsWith(`${modulePath}/`);
}

export function moduleForPath(routePath: string): GlobalModuleDef | undefined {
    const byBasePath = GLOBAL_MODULES.find((def) => isModulePathMatch(def.basePath, routePath));
    if (byBasePath) return byBasePath;
    // task-34：容器页（`/workspace/:id/**`）归「工作台」模块 —— 该模块的入口是 `/workbench`，
    // 但内容面仍是工作区容器；不补这条，进工作区后 rail 一个模块都不亮（回归）。
    return isModulePathMatch(WORKBENCH_CONTAINER_PREFIX, routePath)
        ? globalModule("workbench")
        : undefined;
}
