import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import GlobalRail from "../sidebar/GlobalRail.vue";
import { GLOBAL_RAIL_OPEN_WIDTH_DEFAULT, useGlobalRailState } from "../sidebar/globalRailState";
import { useAuthStore } from "../../stores/auth";
import { defaultLayerPath, defaultResourcePath } from "../../lib/settingsIa";

const messages = {
    "zh-CN": {
        sidebar: {
            workbench: "工作台",
            // PLAN-0772 M2：全局条第三个入口（资源模块）。
            resources: "资源",
            settings: "设置",
            logout: "退出登录",
            admin: "管理",
            toggle: "切换导航面板",
            // task-214：footer 顺序断言要读 `global-rail-toggle` 的 aria-label（随态变化）。
            collapse: "收起导航面板",
            expand: "展开导航面板",
            logoutConfirmTitle: "退出登录？",
            logoutConfirmBody: "未保存的草稿会丢失。",
            // 夹具补齐（本条与本卡改动无关的存量缺口）：`GlobalRailModule` 用到
            // `sidebar.moduleMenu`，而本夹具的 messages 没这条 ⇒ 该文件在 HEAD 上就红
            // （"渲染结果里出现裸 i18n 键"）。补键不改判据、不放宽断言。
            moduleMenu: "打开模块页面菜单",
            // 夹具补齐（task-259 顺带；与本次回退无关的存量缺口）：`GLOBAL_MODULES` 自
            // `dc3603db6`（组织成员页）起多了一个 `org-members` 模块，其 labelKey 是
            // `sidebar.orgMembers`，而本夹具没这条 ⇒ 本文件在 HEAD 上就红（渲染结果里出现裸键）。
            // 补键不放宽任何断言。
            orgMembers: "组织成员",
        },
        // task-365 C-1：rail 的工作区面板组复用工作区页的 labelKey（路由 meta 的 SSOT），
        // 所以夹具要带 workspaceNav 分支，否则渲染出裸键。
        workspaceNav: {
            scheduledTasks: "自动化任务",
            environment: "环境",
        },
        // task-84/task-89：rail 的地标名与跳过链接文案都来自 common.*，夹具必须跟着补齐，
        // 否则新断言读到的是裸 i18n 键（本仓历史上就是靠这条红发现夹具缺口的）。
        common: {
            globalNav: "全局导航",
            skipToMain: "跳到主内容",
            messages: "消息",
        },
    },
};

const { pushSpy, routeState, mockRouteRecords } = vi.hoisted(() => ({
    mockRouteRecords: [
        {
            name: "workspace-scheduled-tasks",
            meta: {
                workspacePage: {
                    id: "scheduled-tasks",
                    labelKey: "workspaceNav.scheduledTasks",
                    order: 30,
                },
            },
        },
        {
            name: "workspace-environment",
            meta: {
                workspacePage: {
                    id: "environment",
                    labelKey: "workspaceNav.environment",
                    order: 20,
                },
            },
        },
    ],
    pushSpy: vi.fn<Router["push"]>(),
    routeState: {
        params: {} as Record<string, string>,
        name: "workbench-workspace",
        path: "/workbench/ws-1",
    },
}));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRouter: () => ({
        push: pushSpy,
        // task-11：rail 不再派生工作区面板项（`useWorkspaceNav` 已从 GlobalRail 摘除），
        // 这两条记录只剩「不用的桩也不许留下假证据」意义 —— 保留 `getRoutes` / `resolve`
        // 是因为同一份 mock 也被其它 spec 复用（vue-router 的模块级 mock 是文件级的）。
        getRoutes: () => mockRouteRecords,
        resolve: (target: { name: string; params: Record<string, string> }) => ({
            href:
                "/workbench/" +
                (target.params.workspaceId ?? "") +
                (target.name === "workspace-scheduled-tasks"
                    ? "/scheduled-tasks"
                    : target.name === "workspace-environment"
                      ? "/environment"
                      : ""),
        }),
    }),
    useRoute: () => routeState,
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-CN",
    fallbackLocale: "zh-CN",
    messages,
});

function patchAuth(isInstanceAdmin = false) {
    const auth = useAuthStore();
    auth.$patch({
        token: "token",
        user: {
            id: "u-1",
            email: "tester@xihe.local",
            capabilities: {
                isInstanceAdmin,
                isInstanceSuper: false,
                workspaceAdminOf: [],
            },
        },
    });
    return auth;
}

async function mountRail(): Promise<ReturnType<typeof mount>> {
    const wrapper = mount(GlobalRail, { global: { plugins: [i18n] } });
    await flushPromises();
    return wrapper;
}

/**
 * 双态在 vendored Sidebar 里由**外层**记（[data-slot=sidebar] 的 data-state）；
 * data-testid 通过 $attrs 落在外层里面的 sidebar-container 上。所以要从 testid 元素
 * 向祖先方向取状态，而不是直接取属性。
 */
function railState(wrapper: ReturnType<typeof mount>): string | null {
    const rail = wrapper.get('[data-testid="global-rail"]').element as HTMLElement;
    return rail.closest('[data-slot="sidebar"]')?.getAttribute("data-state") ?? null;
}

/**
 * footer 里**三个相关控件**的 DOM 顺序（task-214）。只取这三个 id 而不是整个
 * `[data-testid]` 列表：`GlobalRailModule` 内部还渲染了自己的 testid
 * （`global-rail-menu-settings`），把它算进来会让断言在「模块内部结构变了」时假红 ——
 * 本卡要证明的是**这三者的先后**，不是 footer 里恰好只有三项。
 */
const FOOTER_ACTION_IDS = [
    "global-rail-module-settings",
    "global-rail-logout",
    "global-rail-toggle",
] as const;

function footerActionOrder(wrapper: ReturnType<typeof mount>): string[] {
    const footer = wrapper.get('[data-testid="global-rail"] [data-slot="sidebar-footer"]');
    const ids = footer.findAll("[data-testid]").map((node) => node.attributes("data-testid") ?? "");
    return ids.filter((id) => (FOOTER_ACTION_IDS as readonly string[]).includes(id));
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    useGlobalRailState().value = {
        open: false,
        width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT,
    };
    pushSpy.mockClear();
    routeState.name = "workbench-workspace";
    routeState.path = "/workbench/ws-1";
});

describe("GlobalRail (PLAN-0762 T2.1/T2.3/T2.4)", () => {
    it("主区 = 工作台 → 资源；footer = 设置 → 登出（D-933 + PLAN-0772 第三入口）", async () => {
        patchAuth(true); // 即便管理员：D-933 —— 管理按钮已直接移除，不设替代入口。
        const wrapper = await mountRail();
        expect(wrapper.find('[data-testid="global-rail"]').exists()).toBe(true);
        // PLAN-0772 M2 起主区**不再只有工作台**：资源是第三个顶层入口。
        // （本用例原名为 "workbench only in the main area"，PLAN-0772 之后那句话已是假话 ⇒ task-293 改掉。）
        // `dc3603db6`（组织成员页）又加了 `org-members` 模块，但本断言没跟着改 ⇒ 本文件在 HEAD 上
        // 就红（"主区只有两项"是过期事实）。task-259 同批修正：顺序 = GLOBAL_MODULES 的声明序。
        const main = wrapper.get('[data-testid="global-rail"] [data-slot="sidebar-content"]');
        expect(
            main
                .findAll('[data-testid^="global-rail-module-"]')
                .map((n) => n.attributes("data-testid")),
        ).toEqual([
            "global-rail-module-workbench",
            "global-rail-module-notifications",
            "global-rail-module-org-members",
            "global-rail-module-resources",
            // task-11（D-1220 ③ 回退）：自动化任务从工作区面板项回退成实例级模块，落 content 区末位。
            "global-rail-module-scheduled-tasks",
        ]);
        expect(wrapper.get('[data-testid="global-rail-module-workbench"]').text()).toContain(
            "工作台",
        );
        expect(wrapper.get('[data-testid="global-rail-module-resources"]').text()).toContain(
            "资源",
        );
        // 设置与登出一起收在 footer，设置居登出上方（D-933）。
        const footer = wrapper.get('[data-testid="global-rail"] [data-slot="sidebar-footer"]');
        expect(
            footer
                .findAll('[data-testid^="global-rail-module-"]')
                .map((n) => n.attributes("data-testid")),
        ).toEqual(["global-rail-module-settings"]);
        expect(wrapper.get('[data-testid="global-rail-module-settings"]').text()).toContain("设置");
        const footerOrder = footer
            .findAll("[data-testid]")
            .map((node) => node.attributes("data-testid"));
        expect(footerOrder.indexOf("global-rail-module-settings")).toBeLessThan(
            footerOrder.indexOf("global-rail-logout"),
        );
        // 管理入口对任何角色都不再渲染（含管理员）。
        expect(wrapper.find('[data-testid="global-rail-admin"]').exists()).toBe(false);
        // SidebarRail = 悬停双态入口（shadcn-vue collapsible="icon"）。
        expect(wrapper.find('[data-sidebar="rail"]').exists()).toBe(true);
    });

    /**
     * task-214（Lead 裁定）：footer 里**动作项**（设置 / 退出登录）与**框架控件**（收起/展开）
     * 不许混排 —— 收起属于「栏的边界」，必须贴最底。
     *
     * <p>判据用 **DOM 顺序**（`[data-testid]` 序列）而不是坐标：jsdom 没有布局，坐标只会
     * 变成 0 ⇒ 断言恒真。这条断言是**唯一**能证明"位置"的东西 —— 本文件此前只断言了
     * aria 属性（`aria-label`/`aria-expanded`），那种断言在控件被挪到中间时照样绿。</p>
     */
    it("footer 顺序：动作组（设置 → 登出）在上，收起控件贴最底（折起/展开两态同构）", async () => {
        patchAuth();
        const wrapper = await mountRail();
        // 折起态（默认 56px 图标栏）
        expect(railState(wrapper)).toBe("collapsed");
        expect(footerActionOrder(wrapper)).toEqual([
            "global-rail-module-settings",
            "global-rail-logout",
            "global-rail-toggle",
        ]);
        // 框架控件与动作组之间有 vendored 分隔件（`SidebarSeparator`），只用既有 token。
        const footer = wrapper.get('[data-testid="global-rail"] [data-slot="sidebar-footer"]');
        expect(footer.findAll('[data-sidebar="separator"]')).toHaveLength(1);

        const toggle = wrapper.get('[data-testid="global-rail-toggle"]');
        // 折起态仍可见：DOM 里存在且是**原生 button**（Enter/Space 可切由它保证，不靠额外 keydown 绑定）。
        expect(toggle.element.tagName).toBe("BUTTON");
        expect(toggle.attributes("aria-expanded")).toBe("false");
        expect(toggle.attributes("aria-label")).toBe("展开导航面板");

        // 点一下换态：aria 三件（expanded / label / 文案）一起跟，顺序不受影响。
        await toggle.trigger("click");
        await flushPromises();
        expect(railState(wrapper)).toBe("expanded");
        expect(wrapper.get('[data-testid="global-rail-toggle"]').attributes("aria-expanded")).toBe(
            "true",
        );
        expect(wrapper.get('[data-testid="global-rail-toggle"]').attributes("aria-label")).toBe(
            "收起导航面板",
        );
        expect(footerActionOrder(wrapper)).toEqual([
            "global-rail-module-settings",
            "global-rail-logout",
            "global-rail-toggle",
        ]);
    });

    /**
     * task-224（用户 2026-11-13 直述「展开全局导航栏后，左上角的 LOGO 不用移动位置」）：
     * logo 槽位原来写 `self-center` —— 那句「天然居中 (56 − 28) / 2 = 14」只对**折起态**成立；
     * 展开态栏宽 192px，`self-center` 是「居中于当前宽度」⇒ logo 右移 (192 − 56) / 2 = 68px。
     * 改成固定左内距 `ml-3.5`（= 3.5 个单位 × `--spacing`；4px 栅格起为 14px）+ `self-start`。
     * 判据是「两态同 x」，不依赖 `--spacing` 的具体值 —— D-1842 改栅格后同一类名仍满足判据。
     *
     * <p>为什么断言落在 class 而不落在坐标：jsdom 没有布局，`getBoundingClientRect()` 恒 0
     * ⇒ 坐标断言恒真（假绿）。这里只证明**决定位置的类被换掉了**，真实 x 由 task-224 卡面的
     * 1920 双态截图读数承担：两态 x 相同；反证 = 换回 `self-center` ⇒ 展开态右移 68px。</p>
     */
    it("logo 用固定左内距（两态同 x），不用 self-center（task-224）", async () => {
        patchAuth();
        const wrapper = await mountRail();
        const logo = wrapper.get('[data-testid="global-rail-logo"]');
        const classes = logo.classes();
        expect(classes).not.toContain("self-center");
        expect(classes).toContain("self-start");
        expect(classes).toContain("ml-3.5");
        // 本卡不改这些（`size-8` = 32px、`my-2` = 上下各 8px，4px 栅格）：写进断言是为了
        // 让「顺手改样式」当场红。D-1842 前这两者是 28px / 7px，值随栅格变、类名不变。
        expect(classes).toContain("size-8");
        expect(classes).toContain("my-2");
        // 两态都只有这一个 logo 槽位（展开态不渲染第二份）。
        expect(wrapper.findAll('[data-testid="global-rail-logo"]')).toHaveLength(1);
    });

    it("is icon-only by default and expands to icon+text via the rail handle (dual state)", async () => {
        patchAuth();
        const wrapper = await mountRail();
        expect(railState(wrapper)).toBe("collapsed");

        await wrapper.get('[data-sidebar="rail"]').trigger("click");
        await flushPromises();

        expect(railState(wrapper)).toBe("expanded");
        // 双态持久化口径随 task-189（0126ef771，2026-11-13）改成状态对象 `xihe-global-rail`
        // = `{ open, width }`；旧布尔键 `xihe-global-rail-open` 只作一次性迁移输入、随后清除。
        // （本条与 task-214 的 footer 移位无关：旧断言写的是**迁移前**的键 ⇒ 自 task-189 起一直红。）
        expect(JSON.parse(localStorage.getItem("xihe-global-rail") ?? "{}").open).toBe(true);
        expect(localStorage.getItem("xihe-global-rail-open")).toBeNull();
        // 独立 key；绝不写全局布局键 xihe-layout-global（T2.4 防串味）。
        expect(localStorage.getItem("xihe-layout-global")).toBeNull();
    });

    it("restores the persisted expanded state on the next mount", async () => {
        patchAuth();
        // 同 task-189 口径：新键是 `{ open, width }`。种子必须写新键 —— 写旧布尔键时
        // `useStorage` 会先落默认值、迁移逻辑随即因「新键已存在」放弃迁移 ⇒ 永远读不到。
        localStorage.setItem("xihe-global-rail", JSON.stringify({ open: true, width: 288 }));
        useGlobalRailState().value = { open: true, width: 288 };
        const wrapper = await mountRail();
        expect(railState(wrapper)).toBe("expanded");
    });

    it("switches modules: workbench -> /workspace, resources -> defaultResourcePath(), settings -> default layer path", async () => {
        patchAuth();
        const wrapper = await mountRail();
        await wrapper.get('[data-testid="global-rail-module-settings"]').trigger("click");
        expect(pushSpy).toHaveBeenLastCalledWith(defaultLayerPath("instance"));

        await wrapper.get('[data-testid="global-rail-module-workbench"]').trigger("click");
        expect(pushSpy).toHaveBeenLastCalledWith("/workbench");

        await wrapper.get('[data-testid="global-rail-module-notifications"]').trigger("click");
        expect(pushSpy).toHaveBeenLastCalledWith("/notifications");

        // PLAN-0772 M2：第三入口点下去要落到**默认资源子页**。
        // 组件侧落地 = `resourcePath(RESOURCE_DEFS[0].id)`（`globalModules.ts:100`，**不带层**）；
        // `defaultResourcePath()` 额外带 `?layer=`，层由 `/resources/<id>` 的 `beforeEnter`
        // 规范化写回 ⇒ 判据是「落到同一页」，故这里比**路径部分**而不是整串。
        await wrapper.get('[data-testid="global-rail-module-resources"]').trigger("click");
        expect(String(pushSpy.mock.lastCall?.[0])).toBe(defaultResourcePath().split("?")[0]);
        expect(defaultResourcePath()).toBe("/resources/credentials?layer=USER");
    });

    it("资源入口在 /resources/** 上保持激活（前缀判定，含详情深链）", async () => {
        patchAuth();
        for (const path of [
            "/resources/credentials?layer=USER",
            "/resources/skills/x?layer=USER",
        ]) {
            routeState.path = path;
            const wrapper = await mountRail();
            expect(
                wrapper
                    .get('[data-testid="global-rail-module-resources"]')
                    .attributes("data-active"),
            ).toBe("true");
            // 同一时刻工作台不得同时激活（两个入口都是 `startsWith` 前缀判定，写错会两个都亮）。
            expect(
                wrapper
                    .get('[data-testid="global-rail-module-workbench"]')
                    .attributes("data-active"),
            ).not.toBe("true");
            wrapper.unmount();
        }
    });

    it("logs out and returns to the login route", async () => {
        const auth = patchAuth();
        const wrapper = await mountRail();
        await wrapper.get('[data-testid="global-rail-logout"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="global-rail-logout-confirm-action"]').trigger("click");
        await flushPromises();
        expect(auth.token).toBeFalsy();
        expect(pushSpy).toHaveBeenLastCalledWith("/login");
    });

    it("marks the active module; config-locks/presets count as settings after D-933", async () => {
        patchAuth(true);
        routeState.path = "/settings/instance/logging";
        const wrapper = await mountRail();
        expect(
            wrapper.get('[data-testid="global-rail-module-settings"]').attributes("data-active"),
        ).toBe("true");
        // D-933 回归守卫：config-locks 不再有独立 admin 态，归设置模块激活。
        routeState.path = "/settings/config-locks";
        const wrapperLocks = await mountRail();
        expect(
            wrapperLocks
                .get('[data-testid="global-rail-module-settings"]')
                .attributes("data-active"),
        ).toBe("true");
        expect(wrapperLocks.find('[data-testid="global-rail-admin"]').exists()).toBe(false);

        routeState.path = "/workbench/ws-1";
        const wrapper2 = await mountRail();
        expect(
            wrapper2.get('[data-testid="global-rail-module-workbench"]').attributes("data-active"),
        ).toBe("true");
        // 非激活项不写 data-active（vendored 组件用 isActive || undefined）。
        expect(
            wrapper2.get('[data-testid="global-rail-module-settings"]').attributes("data-active"),
        ).toBeUndefined();
    });

    /**
     * task-30（ui-2 自审 batch-1 的 S/D 维，四页复现的 P0）：折叠态（`collapsible=icon`）下
     * 模块标签的 `<span>` 是 `display:none` ⇒ 这一排 icon-only 按钮**没有可访问名**
     * （`readings/verify.json` 里 `ariaSnapshot` 五个全是 `- button`），违反 WCAG 4.1.2。
     *
     * <p>判据落在 **DOM 属性**上（不是 class、不是截图）：`aria-label` 必须等于该控件可见文本
     * 的 i18n 值，且**折叠/展开两态同值**。两态都要测的理由：折叠态是唯一"需要它"的态，
     * 而展开态若写成别的值就会和可见文本打架（读屏念两遍/念错）。`tooltip` 不算名字 ——
     * 退出登录按钮在改前一直带 `tooltip`，`ariaSnapshot` 仍是 `- button`，这就是反例。</p>
     */
    it("折叠态 icon-only 按钮都有可访问名，展开态不变（task-30 / WCAG 4.1.2）", async () => {
        patchAuth();
        const wrapper = await mountRail();
        expect(railState(wrapper)).toBe("collapsed");
        // 名字与可见标签同源（`module.labelKey` / `sidebar.logout`），不新增 i18n 裸键。
        const expected: Record<string, string> = {
            "global-rail-module-workbench": "工作台",
            "global-rail-module-notifications": "消息",
            "global-rail-module-org-members": "组织成员",
            "global-rail-module-resources": "资源",
            "global-rail-module-scheduled-tasks": "自动化任务",
            "global-rail-module-settings": "设置",
            "global-rail-logout": "退出登录",
        };
        const labels = () =>
            Object.fromEntries(
                Object.keys(expected).map((testid) => [
                    testid,
                    wrapper.get('[data-testid="' + testid + '"]').attributes("aria-label"),
                ]),
            );
        expect(labels()).toEqual(expected);

        // 展开态：标签 `<span>` 重新可见，名字**仍是同一个**（不会变成"两个名字"或空）。
        await wrapper.get('[data-testid="global-rail-toggle"]').trigger("click");
        await flushPromises();
        expect(railState(wrapper)).toBe("expanded");
        expect(labels()).toEqual(expected);
        wrapper.unmount();
    });
});

/**
 * task-1400 M4：图标列纵向间距实测为 0（pitch 32 = 高 32 + gap 0）⇒ 命中区相贴。
 * 这里钉住的是一条**结构契约**：每个 `SidebarMenu` 带纵向 gap；同时横向的 56px 等式由
 * `SidebarGroup` 的 `p-3` 保证，任何把左右内距改小的"修间距"都会先在这里红。
 */
describe("GlobalRail — 图标列纵向间距（task-1400 M4）", () => {
    it("每个顶层 SidebarMenu 有 gap-2（不再是 gap-0），SidebarGroup 仍保留 p-3", async () => {
        const wrapper = await mountRail();
        const menus = wrapper.findAll('[data-slot="sidebar-menu"]');
        // 只钉图标列的两组菜单（内容组 + footer）：模块子菜单是另一层，不在这条判据里。
        const topLevel = menus.filter(
            (menu) => !menu.element.parentElement?.closest('[data-slot="sidebar-menu"]'),
        );
        expect(topLevel.length).toBeGreaterThanOrEqual(2);
        for (const menu of topLevel) {
            expect(menu.classes()).toContain("gap-2");
            expect(menu.classes()).not.toContain("gap-0");
        }
        const groups = wrapper.findAll('[data-slot="sidebar-group"]');
        expect(groups.length).toBeGreaterThan(0);
        for (const group of groups) {
            // 折起态的内距仍是 p-3（56px 等式 `2×12 + 32`）；扩展态沿用 vendored 的 p-2。
            // 这里只钉「没有把横向内距改掉」：不出现任何 px-* 覆盖。
            expect(group.classes()).toContain("group-data-[collapsible=icon]:p-3");
            expect(group.classes().some((name) => name.startsWith("px-"))).toBe(false);
        }
        wrapper.unmount();
    });
});

/**
 * task-11（`D-1220` ③ **部分回退**）：rail 不再渲染工作区面板组。自动化任务改成**实例级模块**
 * （`lib/globalModules.ts` 第五项 + 顶层 `/scheduled-tasks` 页），入口不再随工作区上下文
 * 出现/消失 —— 旧形态在无工作区时整组消失，等于同一功能有两种可见性。
 *
 * 三条判据（正向断言，不是「找不到就算过」）：
 * ① 模块行是 rail **唯一**的入口族，且行数/顺序/标签名逐条对齐（数字基线带名字，
 *    加一个模块或改一个标签都会红，而不是只比个数）；
 * ② 面板组 testid 族（`global-rail-panels` / `global-rail-panel-*`）在任何上下文都不存在；
 * ③ 有工作区上下文也不还原面板项（否则「回退」只回退了一半）。
 */
describe("GlobalRail renders modules only (task-11 / D-1220 ③ 回退)", () => {
    /** 模块行的带名基线：testid → 收起态 aria-label（名来自 i18n，不是硬编码中文）。 */
    const MODULE_ROW_BASELINE: ReadonlyArray<readonly [string, string]> = [
        ["global-rail-module-workbench", "工作台"],
        ["global-rail-module-notifications", "消息"],
        ["global-rail-module-org-members", "组织成员"],
        ["global-rail-module-resources", "资源"],
        // task-11：第五个模块的标签复用 `workspaceNav.scheduledTasks`（值「自动化任务」未动）。
        ["global-rail-module-scheduled-tasks", "自动化任务"],
        ["global-rail-module-settings", "设置"],
    ];

    function moduleRows(wrapper: Awaited<ReturnType<typeof mountRail>>) {
        return wrapper
            .findAll('[data-testid^="global-rail-module-"]')
            .map((row) => [row.attributes("data-testid"), row.attributes("aria-label")] as const);
    }

    it("keeps module rows as the only rail entry family, with a named baseline", async () => {
        patchAuth();
        const wrapper = await mountRail();
        // ① 数字与名字一起对：只比个数的话，多一个模块或换一个标签都不会红。
        expect(moduleRows(wrapper)).toEqual(MODULE_ROW_BASELINE);
        // ② 面板族整族不存在（前缀形态，防止换个 id 又溜回来）。
        expect(wrapper.find('[data-testid="global-rail-panels"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid^="global-rail-panel-"]')).toHaveLength(0);
        wrapper.unmount();
    });

    it("does not resurrect panel entries when a workspace context is present", async () => {
        const auth = patchAuth();
        auth.$patch({ workspace: { id: "ws-1", name: "WS One" } });
        routeState.params = {};
        routeState.name = "workbench-workspace";
        routeState.path = "/workbench/ws-1";
        const wrapper = await mountRail();
        // ③ 带上下文时模块基线不变，且面板族仍然一个都没有。
        expect(moduleRows(wrapper)).toEqual(MODULE_ROW_BASELINE);
        expect(wrapper.find('[data-testid="global-rail-panels"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid^="global-rail-panel-"]')).toHaveLength(0);
        wrapper.unmount();
    });
});

/**
 * task-84（rail 可寻址 + 可跳过）与 task-89（标签唯一性）：HEAD 里这两段挂在「工作区面板组」
 * describe 之下，但它们与面板项无关；task-11 回退会把面板组整段删掉，所以单独起一个 describe，
 * 免得删那一段时顺带把这两段带走（也就不会再出现「删功能顺手删掉别的守卫」）。
 */
describe("GlobalRail landmarks and label uniqueness (task-84 / task-89)", () => {
    // task-84（rail 可寻址 + 可跳过）与 task-89（标签唯一性）的行为断言。
    // monitor 报的是「源码变更未伴配对测试」：本文件在 HEAD 里有，但一条也没测这两件事。
    it("rail 是可寻址的 navigation 地标，且 skip-link 是第一个可交互元素", async () => {
        patchAuth(true);
        const wrapper = await mountRail();
        const rail = wrapper.get('[data-testid="global-rail"]');
        // ① 地标语义：role 与**可访问名**（名必须来自 i18n 解析结果，不是裸键、不是硬编码中文）。
        expect(rail.attributes("role")).toBe("navigation");
        expect(rail.attributes("aria-label")).toBe("全局导航");
        // ② 只挂一个角色：rail 自己不得同时是第二个地标，也不许出现第二个 navigation。
        expect(wrapper.findAll('[role="navigation"]')).toHaveLength(1);
        expect(wrapper.findAll('[role="complementary"]')).toHaveLength(0);
        expect(wrapper.findAll("aside")).toHaveLength(0);
        // ③ 可跳过：DOM 序里第一个可聚焦元素就是 skip-link，且指向 main 的锚点。
        //    「Enter 后焦点真的落进 main」jsdom 证不了（不实现 fragment 导航）——
        //    那一半由真栈探针承担：evidence/…-task84…/landmarks 的 焦点是main 读数。
        const focusable = wrapper.findAll(
            "a[href], button:not([disabled]), input:not([disabled]), [tabindex]:not([tabindex='-1'])",
        );
        expect(focusable.length).toBeGreaterThan(0);
        expect(focusable[0].attributes("data-testid")).toBe("skip-to-main");
        expect(focusable[0].attributes("href")).toBe("#main-content");
        expect(focusable[0].text()).toBe("跳到主内容");
        wrapper.unmount();
    });
});
