import { expect } from "vitest";

import flatI18nKeys from "virtual:xihe-i18n-keys";

/**
 * 兜底断言：**渲染结果里不许出现裸 i18n 键**（零容忍：对任何 spec 无条件严格）。
 *
 * <p>为什么需要它：`i18n-scan` 是**静态**门，只看源码字面量；而事故形态是**测试夹具**只写了
 * 一半 `messages`，组件 `t(labelKey)` 取不到值 ⇒ vue-i18n 原样返回键名，页面上出现
 * `settings.ia.resourceSkills`，**测试照样绿**。静态门结构上看不见夹具（`*.spec.ts` 在扫描范围外），
 * 但测试跑起来时裸键就在 DOM 里 —— 这条断言就是那一刻的探针。</p>
 *
 * <p>判据刻意做成「**命中的必须是本仓真实存在的键**」：只有和 locale 里 2540 个键**逐字相同**的
 * 子串才算裸键，所以 `skills/commit-msg-review/SKILL.md`、`mcpServers`、`workspace.id` 这类正常内容
 * 不会误报。实现上是**扫 html 里的点号 token 再查集合**（不是拿 2540 个键逐个 regex 扫），
 * 所以开销随 html 长度线性增长，可以挂在每次 mount 上。</p>
 *
 * <p>没有按 spec 的豁免台账（原棘轮台账已于 2026-12-14 收账删除）：任何 spec 渲染出
 * 裸键都**当场红** —— 修法是补夹具缺的键，而不是放宽这条判据。</p>
 *
 * <p>接线点见 `src/test-utils/vueTestUtils.ts`（`.spec.ts` 的 `@vue/test-utils` 被 vite 插件改指向它）。</p>
 */

let cachedKeys: Set<string> | null = null;

/** 本仓全部 locale 键（zh-CN ∪ en-US，构建期由 `virtual:xihe-i18n-keys` 注入）。 */
export function knownI18nKeys(): Set<string> {
    cachedKeys ??= new Set(flatI18nKeys);
    return cachedKeys;
}

/** 点号 token：`a.b.c`，前后不能紧邻标识符字符或点（`x.y` 里的 `y` 不算独立 token）。 */
const DOT_TOKEN = /(?<![\w.-])([a-z][\w]*(?:\.[\w-]+)+)(?![\w.-])/g;

/** 找出 html 里**逐字等于某个真实 locale 键**的 token（去重；空数组 = 干净）。 */
export function findRawI18nKeys(html: string): string[] {
    const keys = knownI18nKeys();
    const hits = new Set<string>();
    for (const match of html.matchAll(DOT_TOKEN)) {
        const token = match[1];
        if (keys.has(token)) hits.add(token);
    }
    return [...hits];
}

/** 断言渲染结果里没有裸键；失败信息直接给出**该补哪个键**。 */
export function expectNoRawI18nKey(html: string): void {
    const raw = findRawI18nKeys(html);
    if (raw.length === 0) return;
    const message = `渲染结果里出现裸 i18n 键：${raw.join(", ")} —— 测试夹具的 messages 缺这些键（或组件用了不存在的键）`;
    expect(raw, message).toEqual([]);
}
