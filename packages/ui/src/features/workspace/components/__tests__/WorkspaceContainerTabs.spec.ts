import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { i18n as sourceI18n } from "../../../../i18n";
import { describe, expect, it } from "vitest";

import type { ContainerId } from "../../lib/containers";
import WorkspaceContainerTabs from "../WorkspaceContainerTabs.vue";
import { beginDockTabDrag, endDockTabDrag } from "../../composables/useDockTabDrag";
import {
    beginWorkbenchTabDragScope,
    endWorkbenchTabDragScope,
} from "../workbench/workbenchTabDragScope";

const i18n = createI18n({
    legacy: false,
    locale: "zh-CN",
    messages: {
        "zh-CN": {
            workspace: {
                containerTree: "文件树",
                containerMain: "主栏",
                // nav 的 landmark 名 = 部件名（不是容器名）。
                containerTabsLabelMain: sourceI18n.global.t("workspace.containerTabsLabelMain"),
                containerTabsLabelRight: "右栏容器页签行",
                containerRight: sourceI18n.global.t("workspace.containerRight"),
                // 溢出下拉触发器。
                containerOverflow: "更多页签",
                tabClose: "关闭页签",
            },
        },
    },
});

/** 组件 props 的字面形状（Record<string, unknown> 会被 @vue/test-utils 的 props 类型拒收）。 */
type RowProps = {
    containerId: ContainerId;
    tabs: readonly { id: string; label: string; closable: boolean; movable?: boolean }[];
    activeId: string | null;
    emptyRow?: boolean;
    maxVisibleTabs?: number;
    testidPrefix?: string;
    closeTestidPrefix?: string;
    closeActiveOnly?: boolean;
    equalWidth?: boolean;
    compact?: boolean;
    reserveClose?: boolean;
    scopeKey?: string;
};

function mountRow(props: RowProps) {
    return mount(WorkspaceContainerTabs, { props, global: { plugins: [i18n] } });
}

const TABS = [
    { id: "session:s1", label: "S1", closable: true },
    { id: "environment", label: "环境", closable: false },
];

describe("WorkspaceContainerTabs", () => {
    it("右栏声明会话作用域，选中态由 TabsTrigger 消费 selected token", () => {
        const wrapper = mountRow({
            containerId: "right",
            tabs: [{ id: "pane:right:session-config:s1", label: "配置", closable: true }],
            activeId: "pane:right:session-config:s1",
        });
        const row = wrapper.get('[data-testid="workspace-container-tabs"]');
        expect(row.attributes("data-scope")).toBe("session");

        const trigger = wrapper.get('[role="tab"]');
        expect(trigger.attributes("aria-selected")).toBe("true");
        expect(trigger.classes()).toEqual(
            expect.arrayContaining([
                "data-active:bg-selected-bg/60!",
                "data-active:text-selected-fg!",
                "after:bg-selected-indicator!",
                "after:h-px!",
            ]),
        );
        const triggerClass = trigger.attributes("class") ?? "";
        expect(triggerClass).not.toContain("data-active:text-inherit");

        const item = wrapper.get('[data-dock-tab-id="pane:right:session-config:s1"]');
        expect(item.attributes("class") ?? "").not.toMatch(/bg-(primary\/10|muted\/60)/);
    });

    it("渲染一行页签，且带上容器锚点（DOM 读数靠 data-container）", () => {
        const wrapper = mountRow({ containerId: "main", tabs: TABS, activeId: "session:s1" });
        const row = wrapper.get('[data-testid="workspace-container-tabs"]');
        expect(row.attributes("data-container")).toBe("main");
        expect(wrapper.findAll('[role="tab"]')).toHaveLength(2);
    });

    it("**没有页签时不渲染空行**（空壳行是最难查的假绿：看起来有行、其实一个 tab 都没有）", () => {
        const wrapper = mountRow({ containerId: "main", tabs: [], activeId: null });
        expect(wrapper.find('[data-testid="workspace-container-tabs"]').exists()).toBe(false);
    });

    /**
     * 「此容器暂无页签」占一整行的空壳必须消失。
     * 唯一合法的空行形态是**只承载行尾动作的窄条**（右栏 0 页签时还要靠它把面板加回来），
     * 因此 `emptyRow` 只允许调用方在确实需要行尾动作时显式打开，且行内不再有任何占位文案。
     */
    it("emptyRow 只画动作窄条，不再出现「此容器暂无页签」占位文案", () => {
        const wrapper = mountRow({
            containerId: "right",
            tabs: [],
            activeId: null,
            emptyRow: true,
        });
        expect(wrapper.find('[data-testid="workspace-container-tabs"]').exists()).toBe(true);
        expect(wrapper.findAll('[role="tab"]')).toHaveLength(0);
        expect(wrapper.text()).not.toContain("此容器暂无页签");
    });

    it("选中与关闭都只 emit，不自己改状态（布局 writer 不在这里）", async () => {
        const wrapper = mountRow({ containerId: "main", tabs: TABS, activeId: "session:s1" });
        await wrapper
            .get('[data-testid="workspace-container-tab-main-environment"]')
            .trigger("click");
        expect(wrapper.emitted("select")?.[0]).toEqual(["environment"]);
        await wrapper
            .get('[data-testid="workspace-container-tab-close-main-session:s1"]')
            .trigger("click");
        expect(wrapper.emitted("close")?.[0]).toEqual(["session:s1"]);
    });

    /**
     * （WCAG 2.2 SC 2.5.8 ≥24×24）：容器页签的关闭键 `p-0.5` + `size-3` ⇒
     * **14×14**（3.5px 栅格：1.75×2 + 10.5；4px 栅格同一组类是 2×2 + 12 = 16，两值都 <24），
     * 与左邻 `workspace-container-tab-` 本体矩形距 **7**（4px 栅格是 8）⇒ 真缺陷。
     * `min-h-7 min-w-7` = 7 × 4px = **28px**（本仓 `--spacing` = 4；3.5px 时代是 24.5px）；
     * `X` 仍 size-3（今天 12px）。
     * jsdom 不求值 Tailwind ⇒ 钉类名，真 rect 归 Playwright。
     */
    it("关闭键命中盒 ≥24×24（min-h-7 min-w-7），图标尺寸不变", () => {
        const wrapper = mountRow({ containerId: "main", tabs: TABS, activeId: "session:s1" });
        const closers = wrapper.findAll('[data-testid^="workspace-container-tab-close-"]');
        expect(closers).toHaveLength(1);
        expect(closers[0].classes()).toEqual(
            expect.arrayContaining(["min-h-7", "min-w-7", "items-center", "justify-center"]),
        );
        expect(closers[0].get("svg").classes()).toContain("size-3");
    });

    it("只读面板（closable=false）没有关闭按钮", () => {
        const wrapper = mountRow({
            containerId: "main",
            tabs: [{ id: "main", label: "主栏", closable: false }],
            activeId: "main",
        });
        expect(wrapper.find('[data-testid^="workspace-container-tab-close-"]').exists()).toBe(
            false,
        );
    });

    it("W-1：单 tab 与容器同名 ⇒ 去掉容器标签只留 tab（aria-label 保住可访问名）", () => {
        // tree 容器已退场（两容器 = main/right），
        // 同形用例改挂 main 容器 + 与容器同名的单 tab。
        const wrapper = mountRow({
            containerId: "main",
            tabs: [{ id: "main", label: "主栏", closable: false }],
            activeId: "main",
        });
        expect(wrapper.find('[data-testid="workspace-container-label"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-container-tab-main-main"]').text()).toBe(
            "主栏",
        );
        expect(
            wrapper.get('[data-testid="workspace-container-tabs"]').attributes("aria-label"),
        ).toBe("主栏容器页签行");
    });

    it("W-1 反向：单 tab 但与容器不同名 ⇒ 容器标签保留", () => {
        const wrapper = mountRow({
            containerId: "main",
            tabs: [{ id: "session:s1", label: "S1", closable: true }],
            activeId: "session:s1",
        });
        expect(wrapper.get('[data-testid="workspace-container-label"]').text()).toBe("主栏");
    });

    it("W-1 反向：多 tab ⇒ 容器标签保留", () => {
        const wrapper = mountRow({ containerId: "main", tabs: TABS, activeId: "session:s1" });
        expect(wrapper.get('[data-testid="workspace-container-label"]').text()).toBe("主栏");
    });

    /**
     * 容器名「内容」对用户没有信息量 ⇒ 改视觉隐藏。
     * 判据必须能区分「藏了」与「删了」：只断言 text() 的话 sr-only 也满足（SettingsDomainView.spec.ts:671
     * 记过同一个坑）。所以这里钉类名钩子；真机的 offsetWidth === 0 归 Playwright（jsdom 不求值布局）。
     */
    it("容器名改视觉隐藏（保留 DOM 与 testid），可访问名由 nav 的 aria-label 承担", () => {
        const wrapper = mountRow({ containerId: "main", tabs: TABS, activeId: "session:s1" });
        const label = wrapper.get('[data-testid="workspace-container-label"]');
        expect(label.classes()).toContain("sr-only");
        expect(label.classes()).not.toContain("text-xs");
        expect(label.text()).toBe("主栏");
        expect(
            wrapper.get('[data-testid="workspace-container-tabs"]').attributes("aria-label"),
        ).toBe("主栏容器页签行");
    });

    /**
     * **同名不同物**必须在视觉上分得开。
     *
     * 现象（Lead 截图 b02-10-chat-full.png）：同一个会话在侧栏是「一行会话项」、
     * 在这里是「一个页签」，两处渲染**同一个 title**，而外观要素几乎一致 ⇒ 用户点错。
     * 修法 = 给页签一个「窗口」图标（身份差异，与侧栏会话行的对话气泡相对）。
     *
     * 承重点（变异）：删掉 AppWindow 那一行 ⇒ 本用例红（找不到 workspace-tab-identity）。
     * 同时钉住「文字仍然只是标题」：图标是 aria-hidden 的装饰，不许把身份靠图标**唯一**承载 ——
     * 页签的 role="tab" 才是读屏用户的分辨手段，两条都在。
     */
    it("每个页签带身份图标（与会话行区分），且文字仍只是标题", () => {
        const wrapper = mountRow({ containerId: "main", tabs: TABS, activeId: "session:s1" });
        const triggers = wrapper.findAll('[role="tab"]');
        expect(triggers).toHaveLength(TABS.length);
        for (const trigger of triggers) {
            expect(trigger.find('[data-testid="workspace-tab-identity"]').exists()).toBe(true);
        }
        // 图标不进可见文字（text() 只有标题本身），否则可访问名会被装饰污染。
        expect(triggers[0].text()).toBe("S1");
        // 图标是装饰：不参与可访问名求值。
        expect(
            triggers[0].find('[data-testid="workspace-tab-identity"]').attributes("aria-hidden"),
        ).toBe("true");
    });
});

const FOUR_TABS = [
    { id: "session:s1", label: "S1", closable: true },
    { id: "session:s2", label: "S2", closable: true },
    { id: "session:s3", label: "S3", closable: true },
    { id: "session:s4", label: "S4", closable: true },
];

describe("WorkspaceContainerTabs", () => {
    it("不传上限 = 全部渲染、无溢出触发器（右栏/树行既有行为不变）", () => {
        const wrapper = mountRow({ containerId: "main", tabs: FOUR_TABS, activeId: "session:s1" });
        expect(wrapper.findAll('[role="tab"]')).toHaveLength(4);
        expect(wrapper.find('[data-testid="workspace-container-overflow-main"]').exists()).toBe(
            false,
        );
    });

    it("传上限 = 只渲染前 N 个，触发器计数 = 溢出数，菜单列出溢出页签", async () => {
        const wrapper = mountRow({
            containerId: "main",
            tabs: FOUR_TABS,
            activeId: "session:s1",
            maxVisibleTabs: 2,
        });
        expect(wrapper.findAll('[role="tab"]')).toHaveLength(2);
        const trigger = wrapper.get('[data-testid="workspace-container-overflow-main"]');
        expect(trigger.text()).toContain("2");
        expect(
            wrapper.find('[data-testid="workspace-container-overflow-main-menu"]').exists(),
        ).toBe(false);
        await trigger.trigger("click");
        const menu = wrapper.get('[data-testid="workspace-container-overflow-main-menu"]');
        expect(
            menu.findAll('[data-testid^="workspace-container-overflow-main-item-"]'),
        ).toHaveLength(2);
        // 溢出项的 close 与行内页签同门槛（closable），testid 带容器段。
        expect(
            menu
                .find('[data-testid="workspace-container-overflow-main-close-session:s3"]')
                .exists(),
        ).toBe(true);
    });

    it("溢出项的选中与关闭只 emit，不自己改状态（与行内页签同一纪律）", async () => {
        const wrapper = mountRow({
            containerId: "main",
            tabs: FOUR_TABS,
            activeId: "session:s1",
            maxVisibleTabs: 1,
        });
        await wrapper.get('[data-testid="workspace-container-overflow-main"]').trigger("click");
        await wrapper
            .get('[data-testid="workspace-container-overflow-main-item-session:s4"]')
            .trigger("click");
        expect(wrapper.emitted("select")?.[0]).toEqual(["session:s4"]);
        await wrapper
            .get('[data-testid="workspace-container-overflow-main-close-session:s2"]')
            .trigger("click");
        expect(wrapper.emitted("close")?.[0]).toEqual(["session:s2"]);
    });
});

describe("WorkspaceContainerTabs · 拖拽会话边界", () => {
    it("同 scope 的跨容器拖拽正常 emit", async () => {
        const wrapper = mountRow({
            containerId: "right",
            tabs: [{ id: "files", label: "Files", closable: true }],
            activeId: "files",
            scopeKey: "workspace-1:session-a",
        });
        beginDockTabDrag({
            id: "pane:main:code",
            container: "main",
            label: "Code",
        });
        beginWorkbenchTabDragScope("workspace-1:session-a");

        await wrapper.get('[data-testid="workspace-container-tabs"]').trigger("drop");

        expect(wrapper.emitted("tab-drop")?.[0]).toEqual([
            {
                id: "pane:main:code",
                targetContainer: "right",
                targetId: null,
                before: false,
            },
        ]);
        endWorkbenchTabDragScope();
        endDockTabDrag();
    });

    it("不同会话 scope 的拖拽拒绝落下且不 emit", async () => {
        const wrapper = mountRow({
            containerId: "right",
            tabs: [{ id: "files", label: "Files", closable: true }],
            activeId: "files",
            scopeKey: "workspace-1:session-b",
        });
        beginDockTabDrag({
            id: "pane:main:code",
            container: "main",
            label: "Code",
        });
        beginWorkbenchTabDragScope("workspace-1:session-a");

        await wrapper.get('[data-testid="workspace-container-tabs"]').trigger("drop");

        expect(wrapper.emitted("tab-drop")).toBeUndefined();
        endWorkbenchTabDragScope();
        endDockTabDrag();
    });
});
