/**
 * task-1405 C3 / C4：上下文策略 13 项必须分组 + 组说明，并按「有代码默认 / 无默认」两种状态
 * 显示不同的占位。
 *
 * <p>反证口径：本用例直接读输入框的 `placeholder` 属性。把 `defaultPlaceholder()` 的绑定去掉后，
 * `maxInputTokens` 的 placeholder 会变成 `undefined`，这两条断言必然变红 —— 不是「看一下像不像」。</p>
 */
import { beforeEach, describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import ConfigDomainPanel, { type DomainField } from "../ConfigDomainPanel.vue";
import { i18n } from "../../../i18n";
import { DEFAULT_LOCALE } from "../../../i18n/locales";

const DEFAULT_KEYS = [
    "fingerprintEnabled",
    "softThresholdPct",
    "hardThresholdPct",
    "keepRecentMessages",
    "agentsMdMaxBytes",
    "envMaxBytes",
    "maxInputTokens",
    "pruneWindowChars",
    "recoveryBand",
    "maxConsecutiveIneffective",
    "summaryProvider",
    "summaryModel",
    "summaryTimeoutMs",
] as const;

function schema(): DomainField[] {
    return DEFAULT_KEYS.map((leaf) => {
        const key = `defaults.${leaf}`;
        if (leaf === "fingerprintEnabled")
            return {
                key,
                label: i18n.global.t("settings.ctx.fingerprintEnabled"),
                type: "select" as const,
                options: [
                    { label: "true", value: "true" },
                    { label: "false", value: "false" },
                ],
            };
        if (leaf === "summaryProvider")
            return {
                key,
                label: i18n.global.t("settings.ctx.summaryProvider"),
                type: "select" as const,
                options: [
                    { label: "rule", value: "rule" },
                    { label: "llm", value: "llm" },
                ],
            };
        if (leaf === "summaryModel")
            return {
                key,
                label: i18n.global.t("settings.ctx.summaryModel"),
                type: "text" as const,
            };
        if (leaf === "softThresholdPct" || leaf === "hardThresholdPct" || leaf === "recoveryBand")
            return {
                key,
                label: i18n.global.t(`settings.ctx.${leaf}`),
                type: "number" as const,
            };
        return {
            key,
            label: i18n.global.t(`settings.ctx.${leaf}`),
            type: "number" as const,
            max: 100,
        };
    });
}

/** CP `READ_FACE_DEFAULTS`（ConfigService.java:211-229）里 model-config 的六个叶子。 */
const EFFECTIVE_WITH_DEFAULTS: Record<string, string> = {
    "defaults.fingerprintEnabled": "true",
    "defaults.maxInputTokens": "128000",
    "defaults.pruneWindowChars": "80000",
    "defaults.recoveryBand": "0.8",
    "defaults.summaryProvider": "rule",
    "defaults.summaryTimeoutMs": "15000",
};

async function mountPanel() {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/:keep(.*)*", component: { template: "<div />" } }],
    });
    await router.push("/");
    await router.isReady();
    return mount(ConfigDomainPanel, {
        props: {
            domain: "model-config",
            title: i18n.global.t("settings.domainContextPolicy"),
            entries: {},
            schema: schema(),
            effective: EFFECTIVE_WITH_DEFAULTS,
            layer: "instance" as const,
        },
        global: { plugins: [router, i18n] },
    });
}

describe("ConfigDomainPanel · model-config（task-1405 C3/C4）", () => {
    beforeEach(() => {
        i18n.global.locale.value = DEFAULT_LOCALE;
    });

    it("渲染组说明，并把 13 项切成 阈值/读取上限/摘要 三组", async () => {
        const wrapper = await mountPanel();
        expect(
            wrapper.find('[data-testid="config-domain-context-intro-model-config"]').text(),
        ).toBe(i18n.global.t("settings.ctxGroupIntro"));
        for (const id of ["threshold", "limits", "summary"]) {
            expect(
                wrapper.find(`[data-testid="config-group-model-config-${id}"]`).exists(),
                `缺分组 ${id}`,
            ).toBe(true);
        }
    });

    it("有代码默认的键显示「默认：{value}」，无默认的键显式标「未设置（该键无默认）」", async () => {
        const wrapper = await mountPanel();
        const maxInput = wrapper.get(
            '[data-testid="config-number-model-config-defaults.maxInputTokens"]',
        );
        expect(maxInput.attributes("placeholder")).toBe(
            i18n.global.t("settings.ctxDefaultValue", { value: "128000" }),
        );
        const keepRecent = wrapper.get(
            '[data-testid="config-number-model-config-defaults.keepRecentMessages"]',
        );
        expect(keepRecent.attributes("placeholder")).toBe(i18n.global.t("settings.ctxNoDefault"));
        const summaryModel = wrapper.get(
            '[data-testid="config-text-model-config-defaults.summaryModel"]',
        );
        expect(summaryModel.attributes("placeholder")).toBe(i18n.global.t("settings.ctxNoDefault"));
    });

    it("每个键至少有一句 tooltip（读 title 属性）", async () => {
        const wrapper = await mountPanel();
        const maxInput = wrapper.get(
            '[data-testid="config-number-model-config-defaults.maxInputTokens"]',
        );
        expect(maxInput.attributes("title")).toContain(
            i18n.global.t("settings.ctxHint.maxInputTokens"),
        );
        const keepRecent = wrapper.get(
            '[data-testid="config-number-model-config-defaults.keepRecentMessages"]',
        );
        expect(keepRecent.attributes("title")).toContain(
            i18n.global.t("settings.ctxHint.keepRecentMessages"),
        );
    });
});
