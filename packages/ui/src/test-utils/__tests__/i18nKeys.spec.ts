import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { defineComponent, h } from "vue";

import { expectNoRawI18nKey, findRawI18nKeys, knownI18nKeys } from "../i18nKeys";
import { i18n } from "../../i18n";
import { DEFAULT_LOCALE, SUPPORTED_LOCALES } from "../../i18n/locales";

/**
 * 裸 i18n 键护栏的自测（正负例）。
 *
 * 护栏有两半：
 *  ① `findRawI18nKeys(html)` —— 判据本体（只认逐字等于真实 locale 键的 token）；
 *  ② **接线**：`.spec.ts` 里的 `@vue/test-utils` 被 vite 插件改指向 `../vueTestUtils.ts`，
 *     `mount()` 返回前自动跑断言 —— 所以这里的"负例"就是**调 mount 应该抛**，
 *     这是"helper 真的生效"的唯一硬证据（不是靠人记得加一行）。
 *
 * **判据是零容忍的**：旧的按 spec 路径放宽的待办台账已收账删除（各 spec 的夹具全部补齐），
 * 结构上不存在"列出的 spec 只警告"的分支 —— 下面专门钉住这一点（任何调用方、任何路径都失败）。
 */
function viewOf(plugin: { global: { t: (key: string) => unknown } }, key: string) {
    return defineComponent({
        setup() {
            return () => h("p", { "data-testid": "t" }, String(plugin.global.t(key)));
        },
    });
}

describe("i18nKeys 裸键护栏", () => {
    it("知道本仓的真实键集合（非空，且含已知键）", () => {
        const keys = knownI18nKeys();
        expect(keys.size).toBeGreaterThan(2000);
        expect(keys.has("settings.skills.title")).toBe(true);
    });

    it("负例：夹具缺键 ⇒ 挂载即抛，且点名缺的是哪个键", () => {
        // 事故形态：夹具只给了别处的键，组件要的键不在里面。
        const partial = createI18n({
            legacy: false,
            locale: DEFAULT_LOCALE,
            messages: {
                [DEFAULT_LOCALE]: { common: { ok: "好" } },
                [SUPPORTED_LOCALES[1]]: { common: { ok: "OK" } },
            },
        });
        const View = viewOf(partial, "settings.skills.title");

        expect(() => mount(View, { global: { plugins: [partial] } })).toThrowError(
            /settings\.skills\.title/,
        );
    });

    it("零容忍：断言本体对裸键无条件失败（没有按 spec 放宽的豁免入口）", () => {
        // 同一条判据，直接以旧台账里出现过的键当输入 ⇒ 必须失败、并点名键。
        expect(() => expectNoRawI18nKey("<div>sidebar.moreActions</div>")).toThrowError(
            /sidebar\.moreActions/,
        );
        expect(() => expectNoRawI18nKey("<div>settings.configCardFieldCount</div>")).toThrowError(
            /settings\.configCardFieldCount/,
        );
        // 干净输入不抛。
        expect(() => expectNoRawI18nKey("<div>更多操作</div>")).not.toThrow();
    });

    it("正例：用真 locale 渲染 ⇒ 挂载成功、断言干净", () => {
        const View = viewOf(i18n, "settings.skills.title");
        const wrapper = mount(View, { global: { plugins: [i18n] } });
        expect(wrapper.text()).not.toBe("settings.skills.title");
        expect(wrapper.text().trim().length).toBeGreaterThan(0);
        expect(findRawI18nKeys(wrapper.html())).toEqual([]);
    });

    it("假阳性守卫：路径与字段名不是键", () => {
        const html = [
            "<li>skills/commit-msg-review/SKILL.md</li>",
            "<code>mcpServers</code>",
            "<span>workspace.id</span>",
            "<span>settings.skillsXtitle</span>",
        ].join("");
        expect(findRawI18nKeys(html)).toEqual([]);
        // 边界判据：真键 + 标识符字符相邻时不算命中
        expect(findRawI18nKeys("<i>settings.skills.titleExtra</i>")).toEqual([]);
        // 对照：逐字命中必须报
        expect(findRawI18nKeys("<i>settings.skills.title</i>")).toEqual(["settings.skills.title"]);
    });
});
