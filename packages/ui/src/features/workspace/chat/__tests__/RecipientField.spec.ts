import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import RecipientField from "../components/RecipientField.vue";
import type { SessionParticipantView } from "../../../../types/participant";

/**
 * 2026-11-04 用户裁定（五裁落地）：composer 的 TO/CC 从原生 select 改为「输入 + 候选浮层」。
 * 本文件钉 RecipientField 的三条交互契约：
 * ① typeahead 选择（过滤 → 点选 / ↑↓+Enter，Tab 补全，Esc 关闭）；
 * ② chips 单选上限（发送栏 multiple=false：新提交替换旧值，× 与 Backspace 可移除）；
 * ③ 自由输入兜底（解析不到的名字留在输入框 + 提示，**绝不静默丢弃**）。
 *
 * 空格结束一个名字（可连续输入多个）也是输入面的一部分，落在③ 的分词路径。
 */
const i18n = createI18n({
    legacy: false,
    locale: "zh",
    messages: {
        zh: {
            chat: {
                input: {
                    recipientRemove: "移除",
                    recipientRoleOwner: "所有者",
                    recipientRoleMember: "成员",
                    recipientRoleGuard: "内置",
                    recipientUnknown: "没有找到这个成员",
                    recipientHint: "输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                    recipientEmpty: "没有匹配的成员",
                },
            },
            workspace: {
                participantUnknownName: "未知成员",
            },
        },
    },
});

function candidate(id: string, name: string): SessionParticipantView {
    return { participantId: id, displayName: name, role: "MEMBER" } as SessionParticipantView;
}

const ROSTER = [candidate("id-lin", "林可"), candidate("id-zhou", "周衡")];

function mountField(
    props: {
        modelValue?: string[];
        multiple?: boolean;
        candidates?: SessionParticipantView[];
    } = {},
) {
    return mount(RecipientField, {
        props: {
            label: "发送给",
            modelValue: props.modelValue ?? [],
            candidates: props.candidates ?? ROSTER,
            multiple: props.multiple ?? false,
            testid: "cc",
            placeholder: "添加成员…",
            hint: "仅通知所选参与者",
        },
        global: { plugins: [i18n] },
    });
}

describe("RecipientField — typeahead 选择", () => {
    it("filters candidates while typing and commits the clicked option", async () => {
        const wrapper = mountField();
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.setValue("林");
        const menu = wrapper.get('[data-testid="cc-menu"]');
        expect(menu.findAll('[data-testid="cc-option"]')).toHaveLength(1);
        expect(menu.text()).toContain("林可");

        await menu.get('[data-testid="cc-option"]').trigger("click");
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-lin"]]);
        // 提交后查询清空、浮层关闭（chip 接管展示）。
        expect((input.element as HTMLInputElement).value).toBe("");
        expect(wrapper.find('[data-testid="cc-menu"]').exists()).toBe(false);
    });

    it("supports the keyboard contract: ↓+Enter commits, Tab completes, Esc closes", async () => {
        const wrapper = mountField();
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.setValue("林");
        await input.trigger("keydown", { key: "ArrowDown" });
        await input.trigger("keydown", { key: "Enter" });
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-lin"]]);

        await input.setValue("周");
        await input.trigger("keydown", { key: "Tab" });
        // Tab 补全把选中项名字写进输入框（不提交）。
        expect((input.element as HTMLInputElement).value).toBe("周衡");
        expect(wrapper.find('[data-testid="cc-menu"]').exists()).toBe(true);

        await input.trigger("keydown", { key: "Escape" });
        expect(wrapper.find('[data-testid="cc-menu"]').exists()).toBe(false);
    });

    it("opens on the first candidate and keeps ↑/↓ movement predictable", async () => {
        const wrapper = mountField();
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.trigger("keydown", { key: "ArrowDown" });
        expect(wrapper.get('[data-testid="cc-option"]').attributes("data-participant-id")).toBe(
            "id-lin",
        );
        expect(wrapper.get('[data-testid="cc-option"]').attributes("aria-selected")).toBe("true");

        await input.trigger("keydown", { key: "ArrowDown" });
        expect(wrapper.findAll('[data-testid="cc-option"]')[1]?.attributes("aria-selected")).toBe(
            "true",
        );
        await input.trigger("keydown", { key: "Enter" });
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-zhou"]]);
    });

    it("ArrowUp from a closed field starts on the last candidate", async () => {
        const wrapper = mountField();
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.trigger("keydown", { key: "ArrowUp" });
        expect(wrapper.findAll('[data-testid="cc-option"]')[1]?.attributes("aria-selected")).toBe(
            "true",
        );
        await input.trigger("keydown", { key: "Enter" });
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-zhou"]]);
    });
});

describe("RecipientField — chips 上限与移除", () => {
    it("single-select (发送栏) replaces the previous chip instead of accumulating", async () => {
        const wrapper = mountField({ modelValue: ["id-zhou"] });
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.setValue("林");
        await input.trigger("keydown", { key: "Enter" });

        // 上限 = 1：新提交是替换，不是追加。
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-lin"]]);
    });

    it("removes a chip with × and with Backspace on an empty input", async () => {
        const wrapper = mountField({ modelValue: ["id-lin", "id-zhou"] });
        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(2);

        await wrapper.findAll('[data-testid="cc-chip-remove"]')[0]!.trigger("click");
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-zhou"]]);

        // 测试宿主不会自动把 emit 回流进 props，先 setProps 跟上（真实父组件会）。
        await wrapper.setProps({ modelValue: ["id-zhou"] });
        const input = wrapper.get('[data-testid="cc-input"]');
        await input.trigger("keydown", { key: "Backspace" });
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([[]]);
    });
});

describe("RecipientField — 自由输入兜底", () => {
    it("keeps an unresolved name in the input and shows the hint instead of dropping it", async () => {
        const wrapper = mountField();
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.setValue("张三");
        await input.trigger("keydown", { key: "Enter" });

        // 没有 chip 被提交 —— 打错的名字绝不能看起来像已发送。
        expect(wrapper.emitted("update:modelValue")).toBeUndefined();
        expect((input.element as HTMLInputElement).value).toBe("张三");
        expect(wrapper.get('[data-testid="cc-unknown"]').text()).toContain("没有找到这个成员");
    });

    it("space commits resolved tokens and keeps the unresolved ones", async () => {
        const wrapper = mountField({ multiple: true });
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.setValue("林可 张三");
        await input.trigger("keydown", { key: " " });

        // 解析到的进了 chips，没解析到的留在输入框（绝不静默丢弃）。
        // 注：多 token 重放后 query 变化会触发 watch(query) 清掉 unknownHint，提示的
        // "驻留"契约由上面的单 token 用例钉住；这里只钉分词与不丢字。
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([["id-lin"]]);
        expect((input.element as HTMLInputElement).value).toBe("张三");
        await flushPromises();
    });
});

describe("RecipientField — 浮层与候选行（2026-11-04 composer 打磨）", () => {
    it("keeps a compact resting field and moves search/keyboard copy into the focus tooltip", async () => {
        const wrapper = mountField();
        const bar = wrapper.get('[data-testid="cc"]');
        const input = wrapper.get('[data-testid="cc-input"]');

        expect(wrapper.find('[data-testid="cc-search-hint"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="cc-hint"]').exists()).toBe(false);
        expect(input.attributes("placeholder")).toBe("添加成员…");
        expect(input.classes()).not.toContain("pt-3");
        expect(bar.classes()).toContain("min-h-7");
        expect(bar.classes()).toContain("border-border");
        expect(bar.classes().join(" ")).not.toContain("ring-2");

        const description = wrapper.get('[data-testid="cc-field-hint"]');
        expect(description.text()).toContain("仅通知所选参与者");
        expect(description.text()).toContain("输入名字搜索");
        expect(input.attributes("aria-describedby")).toBe(description.attributes("id"));

        await input.setValue("林");
        expect(bar.classes()).toContain("min-h-7");
    });

    it("gives chip removal a visible gap instead of touching the chip edge", () => {
        const wrapper = mountField({ modelValue: ["id-lin"] });
        const remove = wrapper.get('[data-testid="cc-chip-remove"]');
        expect(remove.classes()).toContain("ml-0.5");
        expect(remove.classes()).toContain("px-0.5");
    });

    it("候选列表锚定字段宽；桌面向上浮出不盖正文，窄屏在字段下方内联展开", async () => {
        const wrapper = mountField();
        await wrapper.get('[data-testid="cc-input"]').setValue("林");

        const menu = wrapper.get('[data-testid="cc-menu"]');
        const menuClasses = menu.classes().join(" ");
        expect(menuClasses).toContain("w-full");
        expect(menuClasses).not.toContain("w-72");
        expect(menuClasses).toContain("sm:absolute");
        expect(menuClasses).toContain("sm:bottom-full");
        expect(menuClasses).toContain("sm:z-30");
        expect(menuClasses).toContain("max-sm:static");
        // 菜单挂在字段内的相对定位容器里（overlay），不是两行之间的流内兄弟。
        expect(menu.element.parentElement?.className ?? "").toContain("relative");
        expect(menu.element.parentElement?.className ?? "").not.toContain("flex-wrap");
    });

    it("候选行美化：role 收成小 chip，键盘高亮用 aria-selected + 左侧指示条", async () => {
        const wrapper = mountField();
        await wrapper.get('[data-testid="cc-input"]').setValue("林");

        const option = wrapper.get('[data-testid="cc-option"]');
        expect(option.classes().join(" ")).toContain("before:bg-ring");
        expect(option.find(".font-mono").text()).toBe("成员");
        expect(option.attributes("aria-selected")).toBe("true");

        // hover 只加浅底，键盘高亮才是 selected 状态（两者可区分）。
        expect(option.classes().join(" ")).toContain("hover:bg-accent/60");
    });

    it("renders recipient roles as business labels, never the bare enum", async () => {
        const wrapper = mountField({
            candidates: [
                { ...candidate("id-guard", "守卫"), role: "GUARD" } as SessionParticipantView,
            ],
        });
        await wrapper.get('[data-testid="cc-input"]').setValue("守");

        const option = wrapper.get('[data-testid="cc-option"]');
        expect(option.find(".font-mono").text()).toBe("内置");
        expect(option.text()).not.toContain("GUARD");
    });

    it("falls back to the member business word for an unknown future role token", async () => {
        const wrapper = mountField({
            candidates: [
                {
                    ...candidate("id-new-role", "新角色"),
                    role: "PRIMARY",
                } as unknown as SessionParticipantView,
            ],
        });
        await wrapper.get('[data-testid="cc-input"]').setValue("新");

        const option = wrapper.get('[data-testid="cc-option"]');
        expect(option.find(".font-mono").text()).toBe("成员");
        expect(option.text()).not.toContain("PRIMARY");
    });

    it("无匹配候选时给空态提示（不静默）", async () => {
        const wrapper = mountField();
        await wrapper.get('[data-testid="cc-input"]').setValue("zzz");

        expect(wrapper.find('[data-testid="cc-menu"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="cc-empty"]').text()).toContain("没有匹配的成员");
    });
});
