import { describe, it, expect, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import SessionItem from "../components/SessionItem.vue";

// 夹具文案取自 `src/i18n/messages/` 的真实 zh-Hans 值：mock 的 `t` 若原样回显键名，
// 渲染结果里就会出现裸键（护栏判红）。
const copy = vi.hoisted(() => ({
    "sidebar.moreActions": "更多操作",
    "sidebar.pendingApprovalBadge": "待审批",
}));

vi.mock("vue-i18n", () => ({
    useI18n: () => ({
        t: (key: string) => (copy as Record<string, string>)[key] ?? key,
    }),
}));

describe("SessionItem", () => {
    it("renders title and time", () => {
        const session = {
            id: "s1",
            title: "My Chat",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false },
        });
        expect(wrapper.text()).toContain("My Chat");
    });

    it("uses the shared selected token and exposes the active state", () => {
        const session = {
            id: "s1",
            title: "Active",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: true },
        });
        const row = wrapper.get('[data-testid="session-item"]');
        expect(row.classes()).toContain("bg-selected-bg");
        expect(row.classes()).toContain("text-selected-fg");
        expect(row.classes()).not.toContain("bg-accent");
        expect(row.classes()).not.toContain("text-accent-foreground");
        expect(row.attributes("data-active")).toBe("true");
        expect(row.attributes("aria-current")).toBe("page");
        expect(row.find("[data-selected-indicator]").exists()).toBe(true);
    });

    it("renders clickable session", () => {
        const session = {
            id: "s1",
            title: "Clickable",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false },
        });
        expect(wrapper.text()).toContain("Clickable");
        expect(wrapper.find("div").exists()).toBe(true);
    });

    it("renders a non-interactive pending approval badge with its count", () => {
        const session = {
            id: "s1",
            title: "Pending",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false, pendingCount: 2 },
        });

        const badge = wrapper.find('[data-testid="session-pending-badge"]');
        expect(badge.exists()).toBe(true);
        expect(badge.text()).toContain("待审批");
        expect(badge.text()).toContain("2");
        expect(badge.element.tagName).toBe("SPAN");
    });

    it("supports keyboard selection without adding a nested button", async () => {
        const session = {
            id: "s1",
            title: "Keyboard",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false },
        });

        await wrapper.find('[data-testid="session-item"]').trigger("keydown", { key: "Enter" });
        expect(wrapper.emitted("select")).toEqual([["s1"]]);
        expect(wrapper.find('[data-testid="session-pending-badge"]').exists()).toBe(false);
    });

    it("offers fork from the active session context menu only", async () => {
        const session = {
            id: "s1",
            title: "Current",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const active = mount(SessionItem, {
            props: { session, isActive: true },
            global: { stubs: { Teleport: true } },
        });
        await active.get('[data-testid="session-item"]').trigger("contextmenu");
        await active.get('[data-testid="session-item-fork"]').trigger("click");
        expect(active.emitted("fork")).toEqual([["s1"]]);

        const inactive = mount(SessionItem, {
            props: { session, isActive: false },
            global: { stubs: { Teleport: true } },
        });
        await inactive.get('[data-testid="session-item"]').trigger("contextmenu");
        expect(inactive.find('[data-testid="session-item-fork"]').exists()).toBe(false);
        active.unmount();
        inactive.unmount();
    });

    /**
     * （条目 57B）：移动态会话行恢复**可见**标题（用户裁 B；行高增加/条数下降为已接受代价）。
     *
     * <p>背景取证：batch-4 的「21px 纯图标仅靠 aria-label 可辨」读数出自**关态**抽屉探针，
     * 开态复测 247.6px 行宽、标题可见 —— 本用例是把「标题必须在可见文本里」这一裁定的
     * **负例锁**：若哪天行退回纯图标（标题只进 aria-label），text 立即丢标题 ⇒ 红。</p>
     */
    it("renders the title as a visible truncated span, not only aria-label (mobile ruling)", () => {
        const session = {
            id: "s1",
            title: "移动态可见标题",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false },
        });

        const row = wrapper.get('[data-testid="session-item"]');
        // 可见文本（不是可访问名）：标题在 textContent 里。
        expect(row.text()).toContain("移动态可见标题");
        // 呈现形式：截断样式的标题 span（移动态侧栏靠它在 220–360px 里截断）。
        const titleSpan = row.find("span.truncate");
        expect(titleSpan.exists()).toBe(true);
        expect(titleSpan.text()).toBe("移动态可见标题");
        // aria-label 保留（读屏双保险），但**不能是唯一的标题载体**。
        // 落点从「行容器」搬到「行内唯一的可交互元素（原生 button）」：行容器已经不再是
        // role="button"（那会把行内 ⋯ 与重命名输入框一起吞进去，触发 axe `nested-interactive`），
        // 因此可访问名必须挂在真正的按钮上。
        const titleButton = row.find("button");
        expect(titleButton.exists()).toBe(true);
        expect(titleButton.attributes("aria-label")).toBe("移动态可见标题");
    });

    /**
     * 结构锁：行容器不得再冒充按钮（a11y 回归哨兵）。
     *
     * <p>`role="button"` + 行内 ⋯ 按钮 + 重命名输入框 = axe `nested-interactive`（serious，
     * a11y-axe 基线 01-session-list 记的就是这一条）。现在「打开会话」由行内原生 button 承担，
     * 行容器只保留 `aria-current` 这个状态。若有人把 role 加回去，本用例立即红。</p>
     */
    it("keeps the row container non-interactive so no control is nested in a fake button", () => {
        const session = {
            id: "s1",
            title: "结构锁",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: true },
        });

        const row = wrapper.get('[data-testid="session-item"]');
        expect(row.attributes("role")).toBeUndefined();
        expect(row.attributes("tabindex")).toBeUndefined();
        // 行内一定有且只有一个「打开会话」的原生按钮（⋯ 是另一个原生按钮，单独计数）。
        const openButtons = row
            .findAll("button")
            .filter((item) => item.attributes("aria-label") === "结构锁");
        expect(openButtons).toHaveLength(1);
    });
});

/**
 * ③ / WUI-039：行内次级动作静息隐藏，hover/focus 显示；键盘可聚焦，
 * 触摸设备用媒体查询兜底；右键菜单仍是等价入口。h-7 w-7 命中区不变。
 */
describe("SessionItem 行内 ⋯", () => {
    it("静息隐藏 ⋯，hover/focus/触屏显示，菜单提供重命名/删除/工作区设置", async () => {
        const session = {
            id: "s1",
            title: "More",
            workspaceId: "w1",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false },
            // 菜单在 Teleport 里 —— `stubs: { Teleport: true }` 会把 slot 丢掉，
            // 于是菜单永远找不到（实测 0 个 [role=menu]）；必须用渲染 slot 的桩。
            global: { stubs: { Teleport: { template: "<div><slot /></div>" } } },
        });
        const more = wrapper.get('[data-testid="session-item-more"]');
        expect(more.classes()).toContain("h-7");
        expect(more.classes()).toContain("w-7");
        expect(more.classes()).toContain("opacity-0");
        expect(more.classes()).toContain("group-hover:opacity-100");
        expect(more.classes()).toContain("group-focus-within:opacity-100");
        expect(more.classes()).toContain("focus-visible:opacity-100");
        expect(more.classes()).toContain("[@media(hover:none)]:opacity-100");
        expect(more.attributes("aria-label")).toBe("更多操作");
        expect(more.attributes("type")).toBe("button");

        await more.trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="session-item-more-rename"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-item-more-delete"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-item-more-session-settings"]').exists()).toBe(
            true,
        );
        // 打开菜单不得顺带选中会话（@click.stop 的判别力）。
        expect(wrapper.emitted("select")).toBeUndefined();
        wrapper.unmount();
    });

    it("canMutate=false 时，工作区会话不渲染 ⋯", () => {
        const session = {
            id: "s1",
            title: "RO",
            workspaceId: "w1",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false, canMutate: false },
        });
        expect(wrapper.find('[data-testid="session-item-more"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("键盘可聚焦 ⋯ 并用 Enter/Space 打开同一菜单", async () => {
        const session = {
            id: "s1",
            title: "Keyboard more",
            workspaceId: "w1",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
        const wrapper = mount(SessionItem, {
            props: { session, isActive: false },
            global: { stubs: { Teleport: { template: "<div><slot /></div>" } } },
        });
        const more = wrapper.get('[data-testid="session-item-more"]');
        expect(more.attributes("tabindex")).toBeUndefined();
        expect((more.element as HTMLButtonElement).tabIndex).toBe(0);
        expect(
            wrapper.find('[data-testid="session-item-more-rename"]').exists(),
            "前置：菜单默认关闭",
        ).toBe(false);

        await more.trigger("keydown", { key: "Enter" });
        await flushPromises();
        expect(wrapper.find('[data-testid="session-item-more-rename"]').exists()).toBe(true);
        expect(wrapper.emitted("select")).toBeUndefined();

        wrapper.unmount();

        const spaceWrapper = mount(SessionItem, {
            props: { session, isActive: false },
            global: { stubs: { Teleport: { template: "<div><slot /></div>" } } },
        });
        await spaceWrapper
            .get('[data-testid="session-item-more"]')
            .trigger("keydown", { key: " " });
        await flushPromises();
        expect(spaceWrapper.find('[data-testid="session-item-more-rename"]').exists()).toBe(true);
        expect(spaceWrapper.emitted("select")).toBeUndefined();
        spaceWrapper.unmount();
    });
});
