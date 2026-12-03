import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { ref } from "vue";
import ColorSchemePanel from "../ColorSchemePanel.vue";
import { RadioGroup } from "../../ui/radio-group";
import { SelectItem } from "../../ui/select";
import {
    COLOR_SCHEMES,
    COLOR_SCHEME_ATTRIBUTE,
    COLOR_SCHEME_STORAGE_KEY,
    DEFAULT_COLOR_SCHEME,
} from "../../../lib/colorScheme";
import { __resetColorSchemeSingletonForTests } from "../../../composables/useColorScheme";
import {
    CODE_FONT_STORAGE_KEY,
    CODE_THEME_STORAGE_KEY,
    resolveCodeFont,
    useCodeTheme,
} from "../../../composables/useCodeTheme";
import { NAMED_CODE_THEMES } from "../../../composables/codeThemes";
import { findSelectRoot, openSelect } from "../../../test-utils/select";

/**
 * task-48 M2：设置区 · 外观 · 配色方案面板。
 *
 * 断言的是**契约**而不是外观：
 * 1. 5 个官方 base color + 明暗 3 档都在（少一个选项 = 用户看不到某个方案）；
 * 2. 选中即落库 + 立刻投影到 `<html data-xh-color>`（持久化反转的核心）；
 * 3. 默认方案的 DEFAULT 角标只在默认项上出现（用户圈定默认后角标跟着走）。
 *
 * 用 `RadioGroup` 的 `update:model-value` 触发选择，而不是去点 reka 的 radio 按钮：
 * 组件与库的接缝就是这条事件，点按路径属于 reka-ui 自己的测试范畴（本仓对 vendor 组件的
 * 交互一律用 Playwright 验，见 DEV-010）。
 */
const setColorMode = vi.fn<(mode: "light" | "dark" | "system") => void>();

vi.mock("../../../composables/useTheme", () => ({
    useTheme: () => ({ colorMode: ref("light"), setColorMode }),
}));

const messages = {
    "zh-CN": {
        settings: {
            colorScheme: {
                title: "配色方案",
                hint: "提示",
                previewLabel: "当前方案实样",
                modeLabel: "明暗",
                modeLight: "浅色",
                modeDark: "深色",
                modeSystem: "跟随系统",
                defaultBadge: "默认",
                options: {
                    neutral: "中性 Neutral",
                    gray: "灰 Gray",
                    slate: "石板 Slate",
                    stone: "暖石 Stone",
                    zinc: "锌 Zinc",
                },
                codeThemeLabel: "代码配色",
                codeThemeFollow: "跟随主题",
            },
            codeFont: {
                label: "代码字体",
                hint: "立即应用到所有代码编辑器，并记住到本机。",
                follow: "跟随默认",
                cascadia: "Cascadia Code",
                jetbrains: "JetBrains Mono",
                consolas: "Consolas",
            },
        },
    },
    en: {
        settings: {
            colorScheme: {
                title: "Color scheme",
                hint: "Hint",
                previewLabel: "Current sample",
                modeLabel: "Appearance",
                modeLight: "Light",
                modeDark: "Dark",
                modeSystem: "Follow system",
                defaultBadge: "Default",
                options: {
                    neutral: "Neutral",
                    gray: "Gray",
                    slate: "Slate",
                    stone: "Stone",
                    zinc: "Zinc",
                },
                codeThemeLabel: "Code theme",
                codeThemeFollow: "Follow app theme",
            },
            codeFont: {
                label: "Code font",
                hint: "Applies immediately to all code editors and is remembered on this device.",
                follow: "Follow default",
                cascadia: "Cascadia Code",
                jetbrains: "JetBrains Mono",
                consolas: "Consolas",
            },
        },
    },
};

const i18n = createI18n({ legacy: false, locale: "zh-CN", messages });

function mountPanel() {
    return mount(ColorSchemePanel, { global: { plugins: [i18n] } });
}

function cssColor(value: string): string {
    const probe = document.createElement("div");
    probe.style.color = value;
    return probe.style.color;
}

beforeEach(() => {
    setColorMode.mockClear();
    const codeTheme = useCodeTheme();
    codeTheme.setCodeTheme("follow");
    codeTheme.setCodeFont("system");
    localStorage.clear();
    document.documentElement.removeAttribute(COLOR_SCHEME_ATTRIBUTE);
    __resetColorSchemeSingletonForTests();
});

afterEach(() => {
    localStorage.clear();
    document.documentElement.removeAttribute(COLOR_SCHEME_ATTRIBUTE);
});

describe("ColorSchemePanel", () => {
    it("渲染 5 个官方 base color 选项", () => {
        const wrapper = mountPanel();
        for (const scheme of COLOR_SCHEMES) {
            expect(
                wrapper.find(`[data-testid="settings-color-scheme-${scheme}"]`).exists(),
                `${scheme} 选项缺失`,
            ).toBe(true);
        }
        expect(
            wrapper.findAll('[data-testid^="settings-color-scheme-"] input, [role="radio"]').length,
        ).toBeGreaterThanOrEqual(COLOR_SCHEMES.length);
    });

    it("渲染明暗三档（light/dark/system）", () => {
        const wrapper = mountPanel();
        for (const mode of ["light", "dark", "system"]) {
            expect(
                wrapper.find(`[data-testid="settings-color-mode-${mode}"]`).exists(),
                `${mode} 档缺失`,
            ).toBe(true);
        }
    });

    it("选中方案 ⇒ 写 localStorage 并投影到 <html data-xh-color>", async () => {
        const wrapper = mountPanel();
        const groups = wrapper.findAllComponents(RadioGroup);
        // 第一个 RadioGroup = 配色方案；第二个 = 明暗
        await groups[0].vm.$emit("update:model-value", "slate");

        expect(localStorage.getItem(COLOR_SCHEME_STORAGE_KEY)).toBe("slate");
        expect(document.documentElement.getAttribute(COLOR_SCHEME_ATTRIBUTE)).toBe("slate");
    });

    it("切明暗走 useTheme.setColorMode（不自己写 localStorage）", async () => {
        const wrapper = mountPanel();
        const groups = wrapper.findAllComponents(RadioGroup);
        await groups[1].vm.$emit("update:model-value", "dark");

        expect(setColorMode).toHaveBeenCalledWith("dark");
        expect(localStorage.getItem("xihe-theme")).toBeNull();
    });

    it("默认角标只在默认方案项上出现，且随界面语言本地化", () => {
        const wrapper = mountPanel();
        const marker = `[data-testid="settings-color-scheme-${DEFAULT_COLOR_SCHEME}"]`;
        const badge = wrapper.find('[data-testid="settings-color-scheme-default-badge"]');
        expect(badge.exists()).toBe(true);
        expect(badge.text()).toBe("默认");
        expect(wrapper.find(marker).text()).toContain("默认");
        const other = COLOR_SCHEMES.find((scheme) => scheme !== DEFAULT_COLOR_SCHEME)!;
        expect(
            wrapper.find(`[data-testid="settings-color-scheme-${other}"]`).text(),
            "非默认项不该带默认角标",
        ).not.toContain("默认");
    });

    /**
     * task-48 P2 残项（`task-65` 补钉）：整行都是可点区域。
     *
     * 修前只有行内的 radio 与 label 绑定了切换，而行容器有边框 + 内距 ⇒ 看起来整行可点、
     * 实际只有 14px 圆点响应 —— M3 第一版截图脚本正是"点行中央"拿到 10 张全 neutral，
     * 才暴露出这个不一致。这里直接点**行容器本身**（不碰 radio/label），断言切换生效。
     */
    it("点方案行内空白（行容器）也切换，不只是圆点", async () => {
        const wrapper = mountPanel();

        await wrapper.find('[data-testid="settings-color-scheme-zinc"]').trigger("click");

        expect(localStorage.getItem(COLOR_SCHEME_STORAGE_KEY)).toBe("zinc");
        expect(document.documentElement.getAttribute(COLOR_SCHEME_ATTRIBUTE)).toBe("zinc");
    });

    it("点明暗行内空白（行容器）也切换", async () => {
        const wrapper = mountPanel();

        await wrapper.find('[data-testid="settings-color-mode-dark"]').trigger("click");

        expect(setColorMode).toHaveBeenCalledWith("dark");
    });

    it("主题 hover/focus 只预览，关闭列表恢复已提交值", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const sample = wrapper.get('[data-testid="settings-code-theme-sample"]')
            .element as HTMLElement;
        expect(sample.style.backgroundColor).toBe("var(--background)");

        await openSelect(wrapper, '[data-testid="settings-code-theme"]');
        const darkItem = wrapper
            .findAllComponents(SelectItem)
            .find((item) => item.text().includes("GitHub Dark"));
        expect(darkItem, "GitHub Dark option must be mounted").toBeTruthy();
        await darkItem!.trigger("focus");
        await flushPromises();

        expect(sample.style.backgroundColor).toBe(
            cssColor(NAMED_CODE_THEMES.githubDark.preview.background),
        );
        expect(localStorage.getItem(CODE_THEME_STORAGE_KEY)).toBeNull();

        await findSelectRoot(wrapper, '[data-testid="settings-code-theme"]')!.vm.$emit(
            "update:open",
            false,
        );
        await flushPromises();
        expect(sample.style.backgroundColor).toBe("var(--background)");
    });

    it("主题点击才提交，预览值落库并保持", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await openSelect(wrapper, '[data-testid="settings-code-theme"]');
        const darkItem = wrapper
            .findAllComponents(SelectItem)
            .find((item) => item.text().includes("GitHub Dark"));
        await darkItem!.trigger("focus");
        await darkItem!.trigger("pointerup");
        await flushPromises();

        expect(localStorage.getItem(CODE_THEME_STORAGE_KEY)).toBe("githubDark");
        const sample = wrapper.get('[data-testid="settings-code-theme-sample"]')
            .element as HTMLElement;
        expect(sample.style.backgroundColor).toBe(
            cssColor(NAMED_CODE_THEMES.githubDark.preview.background),
        );
    });

    it("字体 hover 只改预览区，关闭后恢复已提交字体栈", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const sample = wrapper.get('[data-testid="settings-code-theme-sample"]')
            .element as HTMLElement;
        const committedFamily = sample.style.fontFamily;

        await openSelect(wrapper, '[data-testid="settings-code-font"]');
        const jetbrainsItem = wrapper
            .findAllComponents(SelectItem)
            .find((item) => item.text().includes("JetBrains Mono"));
        await jetbrainsItem!.trigger("focus");
        await flushPromises();

        expect(sample.style.fontFamily).toContain("JetBrains Mono");
        expect(localStorage.getItem(CODE_FONT_STORAGE_KEY)).toBeNull();

        await findSelectRoot(wrapper, '[data-testid="settings-code-font"]')!.vm.$emit(
            "update:open",
            false,
        );
        await flushPromises();
        expect(sample.style.fontFamily).toBe(committedFamily);
    });

    it("界面语言切换后，两个 Select 的选中值同步刷新", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        const themeTrigger = wrapper.get('[data-testid="settings-code-theme"]');
        const fontTrigger = wrapper.get('[data-testid="settings-code-font"]');
        expect(themeTrigger.text()).toContain("跟随主题");
        expect(fontTrigger.text()).toContain("跟随默认");

        i18n.global.locale.value = "en";
        await flushPromises();

        expect(themeTrigger.text()).toContain("Follow app theme");
        expect(fontTrigger.text()).toContain("Follow default");
    });

    it("首选字体缺失时解析到第一个已安装回落字体", () => {
        expect(resolveCodeFont("jetbrains", (family) => family === "Consolas")).toEqual({
            installed: false,
            resolvedFamily: "Consolas",
        });
    });
});
