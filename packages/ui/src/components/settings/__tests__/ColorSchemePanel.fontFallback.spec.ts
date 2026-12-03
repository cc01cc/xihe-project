import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { ref } from "vue";
import ColorSchemePanel from "../ColorSchemePanel.vue";
import { useCodeTheme } from "../../../composables/useCodeTheme";
import type * as codeThemeModule from "../../../composables/useCodeTheme";
import { setSelectValue } from "../../../test-utils/select";

vi.mock("../../../composables/useCodeTheme", async (importOriginal) => {
    const actual = await importOriginal<typeof codeThemeModule>();
    return {
        ...actual,
        resolveCodeFont: (preference: string) =>
            preference === "jetbrains"
                ? { installed: false, resolvedFamily: "Consolas" }
                : actual.resolveCodeFont(
                      preference as Parameters<typeof actual.resolveCodeFont>[0],
                  ),
    };
});

vi.mock("../../../composables/useTheme", () => ({
    useTheme: () => ({ colorMode: ref("light"), setColorMode: vi.fn<() => void>() }),
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-CN",
    messages: {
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
                    codeThemeLabel: "代码配色",
                    codeThemeFollow: "跟随主题",
                    options: {
                        neutral: "中性 Neutral",
                        gray: "灰 Gray",
                        slate: "石板 Slate",
                        stone: "暖石 Stone",
                        zinc: "锌 Zinc",
                    },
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
    },
});

beforeEach(() => {
    const codeTheme = useCodeTheme();
    codeTheme.setCodeTheme("follow");
    codeTheme.setCodeFont("system");
    localStorage.clear();
});

describe("ColorSchemePanel 字体缺失提示", () => {
    it("首选字体未安装时显示实际回落字族", async () => {
        const wrapper = mount(ColorSchemePanel, { global: { plugins: [i18n] } });
        await flushPromises();

        await setSelectValue(wrapper, '[data-testid="settings-code-font"]', "jetbrains");
        await flushPromises();

        expect(wrapper.get('[data-testid="settings-code-font-fallback"]').text()).toContain(
            "JetBrains Mono → Consolas",
        );
    });
});
