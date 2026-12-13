import { describe, expect, it } from "vitest";
import { i18n } from "../../i18n";
import router from "../../router";
import {
    GLOBAL_MODULES,
    CALENDAR_PATH,
    globalModule,
    isModulePathMatch,
    moduleForPath,
    NOTIFICATIONS_PATH,
    ORG_MEMBERS_PATH,
    SCHEDULED_TASKS_PATH,
    WORKBENCH_PATH,
} from "../globalModules";
import {
    defaultResourcePath,
    defaultSettingsPath,
    DOMAIN_LABEL_KEY,
    domainsForLayer,
    RESOURCES_ENTRY_PATH,
    resourceNavGroups,
    SETTINGS_ENTRY_PATH,
    settingsDomainPath,
} from "../settingsIa";

/**
 * **全局模块的每个路径都必须是「活路由」**。
 *
 * <p>**常量自洽不算判据**：模块表与常量由同一份代码写就，永远一致；路由表里没有
 * `/scheduled-tasks` 时「path 等于 `SCHEDULED_TASKS_PATH`」照样全绿，而点全局导航「自动化任务」
 * 时 URL 逐字不变（落到 `/:pathMatch(.*)* → /workbench`，再被 tab 上下文守卫恢复回原会话页，
 * 全程无报错）。判据必须是**路由表**，不是常量：把 path 交给 `router.resolve()`，
 * 命中的必须是一条**已注册的命名路由**，而不是兜底/redirect 记录。</p>
 *
 * <p>「命中兜底也算绿」是这类断言最常见的假绿形态：`/:pathMatch(.*)*` 对任意路径都会
 * `matched.length > 0`，只有断言 `name` 与 `matched` 的记录形态才能分辨。这里同时判三件：
 * ① `resolved.name` 非空；② 命中的末条记录带同名 `name`（兜底记录没有 name）；
 * ③ `resolved.path` 等于请求路径（redirect 记录会把 path 换成目标）。
 * 这就是唯一判据：原先另有一道普查门 `scripts/check-route-registry.mjs` 复刻同一判据，
 * 现已并入本文件（多一处复刻 = 多一处会漂移的实现）。</p>
 */

/**
 * 二级菜单内容**必须由 SSOT 派生**（手写清单 = 缺陷）。
 *
 * <p>这组用例就是「派生」这件事的机器判据：把模块菜单逐项与 `settingsIa.ts` 的矩阵
 * **对撞**，任何一侧手写了一份新清单（改动了域/资源但没改投影、或反过来），这里会红。</p>
 */
describe("globalModules：菜单内容由 SSOT 派生", () => {
    it("七个模块，顺序与 id 固定", () => {
        // 组织成员是实例级面，进全局 rail 第 2 位（工作台之后）——入口按作用域归位：
        // 实例级面进全局模块，工作区作用域面进容器页。
        // 自动化任务是实例级模块，落**末位**（settings 之后）——同一条归位判据，
        // 不随工作区上下文出现/消失。
        expect(GLOBAL_MODULES.map((module) => module.id)).toEqual([
            "workbench",
            "calendar",
            "notifications",
            "org-members",
            "resources",
            "settings",
            "scheduled-tasks",
        ]);
    });

    it("日历模块：单一路由 + 单一项 + 指向 CALENDAR_PATH", () => {
        const calendar = globalModule("calendar");
        expect(calendar.path).toBe(CALENDAR_PATH);
        expect(calendar.basePath).toBe(CALENDAR_PATH);
        expect(calendar.items).toEqual([
            {
                id: "calendar",
                labelKey: "workspaceNav.calendar",
                path: CALENDAR_PATH,
            },
        ]);
    });

    it("消息模块：单一路由 + 单一项 + 指向 NOTIFICATIONS_PATH", () => {
        const notifications = globalModule("notifications");
        expect(notifications.path).toBe(NOTIFICATIONS_PATH);
        expect(notifications.basePath).toBe(NOTIFICATIONS_PATH);
        expect(notifications.labelKey).toBe("common.messages");
        expect(notifications.items).toEqual([
            {
                id: "notifications",
                labelKey: "common.messages",
                path: NOTIFICATIONS_PATH,
            },
        ]);
    });

    it("组织成员模块：单一路由 + 单一项 + 指向 ORG_MEMBERS_PATH（与工作台同构）", () => {
        const orgMembers = globalModule("org-members");
        expect(orgMembers.path).toBe(ORG_MEMBERS_PATH);
        expect(orgMembers.basePath).toBe(ORG_MEMBERS_PATH);
        expect(orgMembers.items).toEqual([
            { id: "org-members", labelKey: "sidebar.orgMembers", path: ORG_MEMBERS_PATH },
        ]);
    });

    it("资源模块的子项 == resourceNavGroups()（实体资源 + 工具面，路径同源）", () => {
        const resources = globalModule("resources");
        expect(resources.path).toBe(RESOURCES_ENTRY_PATH);
        expect(resources.entryFromHome).toEqual({
            root: RESOURCES_ENTRY_PATH,
            targets: [defaultResourcePath()],
        });
        const expected = resourceNavGroups().map((item) => ({
            id: item.id,
            labelKey: item.labelKey,
            path: item.path!,
        }));
        expect(resources.items).toEqual(expected);
    });

    it("资源模块包含工具页与配置承载的模型请求模板页", () => {
        const items = globalModule("resources").items;
        const ids = items.map((item) => item.id);

        expect(ids.filter((id) => id === "tool-descriptors")).toHaveLength(1);
        expect(ids.filter((id) => id === "tool-faces")).toHaveLength(1);
        expect(ids.filter((id) => id === "model-templates")).toHaveLength(1);
        expect(ids.filter((id) => id === "agent-templates")).toHaveLength(1);
        expect(ids.filter((id) => id === "context-templates")).toHaveLength(0);
        expect(new Set(ids).size).toBe(ids.length);
        expect(new Set(items.map((item) => item.path)).size).toBe(items.length);

        expect(items.find((item) => item.id === "tool-descriptors")).toEqual({
            id: "tool-descriptors",
            labelKey: "settings.builtInTools",
            path: "/resources/tool-descriptors",
        });
        expect(items.find((item) => item.id === "tool-faces")).toEqual({
            id: "tool-faces",
            labelKey: "settings.builtInToolsClassification",
            path: "/resources/tool-faces",
        });
        expect(items.find((item) => item.id === "model-templates")).toEqual({
            id: "model-templates",
            labelKey: "resources.modelTemplates.navLabel",
            path: "/resources/model-templates",
        });
        expect(items.find((item) => item.id === "agent-templates")).toEqual({
            id: "agent-templates",
            labelKey: "resources.agentTemplates.navLabel",
            path: "/resources/agent-templates",
        });
    });

    it("设置模块的子项 == 实例层域清单（路径由 settingsDomainPath 生成）", () => {
        const settings = globalModule("settings");
        const expected = domainsForLayer("instance").map((domain) => ({
            id: domain,
            labelKey: DOMAIN_LABEL_KEY[domain],
            path: settingsDomainPath("instance", domain),
        }));
        expect(settings.items).toEqual(expected);
    });

    it("设置模块落到稳定根，候选落点由读权限投影派生", () => {
        const settings = globalModule("settings");
        expect(settings.path).toBe(SETTINGS_ENTRY_PATH);
        expect(settings.entryFromHome).toEqual({
            root: SETTINGS_ENTRY_PATH,
            targets: [
                defaultSettingsPath({ canReadInstanceContent: true }),
                defaultSettingsPath({ canReadInstanceContent: false }),
            ],
        });
    });

    it("自动化任务模块：单一路由 + 单一项 + 指向 SCHEDULED_TASKS_PATH", () => {
        const scheduledTasks = globalModule("scheduled-tasks");
        expect(scheduledTasks.path).toBe(SCHEDULED_TASKS_PATH);
        expect(scheduledTasks.basePath).toBe(SCHEDULED_TASKS_PATH);
        // 单一项 = 「回到本页」；与工作台/组织成员同构（不做二级菜单，避免同一面两种入口形态）。
        expect(scheduledTasks.items).toHaveLength(1);
        expect(scheduledTasks.items[0].path).toBe(SCHEDULED_TASKS_PATH);
        // 标签**复用**既有工作区页的键（DSD-1490 只冻结值、不禁复用）：不为一个 labelKey 新增 i18n 键。
        expect(scheduledTasks.labelKey).toBe("workspaceNav.scheduledTasks");
    });

    it("工作台模块子项只有一项且指向 /workbench", () => {
        expect(globalModule("workbench").items).toHaveLength(1);
        expect(globalModule("workbench").items[0].path).toBe(WORKBENCH_PATH);
    });

    it("每个标签 key 在 zh-CN 与 en-US 两侧都能解析（不出现裸 key）", () => {
        const keys = GLOBAL_MODULES.flatMap((module) => [
            module.labelKey,
            ...module.items.map((item) => item.labelKey),
        ]);
        for (const key of keys) {
            for (const locale of ["zh-Hans", "en"] as const) {
                const translated = i18n.global.t(key, {}, { locale });
                expect(translated, `${locale} 缺 ${key}`).not.toBe(key);
            }
        }
    });
});

describe("globalModules：每个可点击路径都在路由表里", () => {
    /** 全局导航真正会 `router.push()` 的路径：模块落地页 + 每个二级项。 */
    function clickablePaths(): readonly { module: string; path: string }[] {
        return GLOBAL_MODULES.flatMap((module) => [
            ...(module.entryFromHome ? [] : [{ module: module.id, path: module.path }]),
            ...(module.entryFromHome?.targets ?? []).map((path) => ({
                module: module.id,
                path,
            })),
            ...module.items.map((item) => ({ module: module.id, path: item.path })),
        ]);
    }

    /**
     * 判「死链」的四条：① 没有 name；② 命中命名 catch-all `not-found`；③ 命中的末条记录
     * 不是命名记录（兜底 `/:pathMatch(.*)*` 就是这种）；④ 打开会 redirect 到别处
     * （`resolved.path` 被换成目标）。任一成立即视为「不在路由表」。
     */
    function isDeadLink(requestPath: string): boolean {
        const resolved = router.resolve(requestPath);
        const last = resolved.matched.at(-1);
        return (
            !resolved.name ||
            resolved.name === "not-found" ||
            last?.name !== resolved.name ||
            last?.redirect !== undefined ||
            resolved.path !== requestPath.split(/[?#]/, 1)[0]
        );
    }

    it("逐项 resolve 到已注册的命名路由（不是兜底/redirect 记录）", () => {
        const dead = clickablePaths()
            .filter((entry) => isDeadLink(entry.path))
            .map((entry) => `${entry.module}: ${entry.path}`);
        expect(dead).toEqual([]);
    });

    it("内置工具 descriptor 与次级分类页都可从全局资源清单直达", () => {
        expect(isDeadLink("/resources/tool-descriptors")).toBe(false);
        expect(isDeadLink("/resources/tool-faces")).toBe(false);
    });

    it("entryFromHome 根必须是 redirect，候选落点必须全部命中命名路由", () => {
        for (const module of GLOBAL_MODULES) {
            if (!module.entryFromHome) continue;
            const resolved = router.resolve(module.path);
            const landing = resolved.matched.at(-1);
            expect(landing?.meta?.entryFromHome, module.id).toBe(module.id);
            expect(
                typeof landing?.redirect === "function" ||
                    typeof landing?.beforeEnter === "function",
                module.id,
            ).toBe(true);
            for (const target of module.entryFromHome.targets) {
                expect(isDeadLink(target), `${module.id}: ${target}`).toBe(false);
            }
        }
    });

    it("反向自检：未注册的路径必须被判死（否则上一条判据可能恒真）", () => {
        expect(isDeadLink("/__task-934-unregistered-probe__")).toBe(true);
        // 正向对照：同一判据对真实存在的项必须判活。
        expect(isDeadLink(WORKBENCH_PATH)).toBe(false);
        expect(isDeadLink(ORG_MEMBERS_PATH)).toBe(false);
        expect(isDeadLink(SCHEDULED_TASKS_PATH)).toBe(false);
    });
});

describe("globalModules：模块路径判定", () => {
    it("basePath 前缀判定不吞掉同前缀的另一条路由", () => {
        expect(isModulePathMatch("/workbench", "/workbench")).toBe(true);
        expect(isModulePathMatch("/workbench", "/workbench/ws-1")).toBe(true);
        expect(isModulePathMatch("/workbench", "/workbenches")).toBe(false);
        expect(isModulePathMatch("/settings", "/settings/user/model-config")).toBe(true);
    });

    /**
     * basePath **不按「可导航」判**（它的语义是激活态前缀，不是落地页），但前缀写错时全局导航的
     * 激活态会静默失灵 —— 所以它至少要**被某条已注册路由的 path 前缀覆盖**。前缀写错时没有
     * 任何其它判据会发现（这条是原先只由普查门看守的那一条）。
     */
    it("每个模块的 basePath 都被至少一条已注册路由的 path 前缀覆盖", () => {
        const registered = router.getRoutes().map((route) => route.path);
        for (const module of GLOBAL_MODULES) {
            const covered = registered.some((path) => path.startsWith(module.basePath));
            expect(
                covered,
                `${module.id} 的 basePath=${module.basePath} 没有被任何已注册路由覆盖`,
            ).toBe(true);
        }
    });

    it("moduleForPath 按 basePath 归属模块（设置的用户层也归「设置」）", () => {
        expect(moduleForPath("/settings/user/model-config")?.id).toBe("settings");
        // 模块入口 /workbench 与容器页 /workbench/:id/** 都归「工作台」。
        expect(moduleForPath("/workbench")?.id).toBe("workbench");
        expect(moduleForPath("/workbench/ws-1")?.id).toBe("workbench");
        // `/workspace/ws-1` 不是任何模块的容器前缀，不归任何模块。
        expect(moduleForPath("/workspace/ws-1")?.id).toBeUndefined();
        expect(moduleForPath("/resources/credentials")?.id).toBe("resources");
        // 实例级自动化任务总览归自己的模块，**不**被 /workbench 容器前缀吞成工作台。
        expect(moduleForPath("/scheduled-tasks")?.id).toBe("scheduled-tasks");
        // 容器内的同名子页仍归工作台 —— 两个面不互相挂载（判据写在 SCHEDULED_TASKS_PATH 注释里）。
        expect(moduleForPath("/workbench/ws-1/scheduled-tasks")?.id).toBe("workbench");
        expect(moduleForPath("/chat/abc")?.id).toBeUndefined();
    });

    /**
     * 「悬停打开延迟」常量的**存在性反向断言**：常量必须消失。
     * 组件级「指针停住不出现」由 `components/__tests__/GlobalRail.spec.ts` 与 e2e
     * `global-rail-dual-state.spec.ts` 各自钉住；本条只保证没有人把这条通道的**脚手架**留在
     * lib 层（留常量 = 下一个人重新接线只差两行）。
     */
    it("lib 里没有「悬停打开延迟」常量", async () => {
        // 不用 import * as globalModuleExports（值命名空间，被 check-value-namespace 拦）。
        // 断言对象不变 —— 动态 import 取到的是同一个模块命名空间对象，键集完全相同；
        // 改成具名导入会**摧毁**这条反向存在性断言（无法枚举导出面），故用动态导入而非削弱断言。
        const globalModuleExports = await import("../globalModules");
        expect(Object.keys(globalModuleExports)).not.toContain("RAIL_HOVER_OPEN_DELAY_MS");
    });
});
