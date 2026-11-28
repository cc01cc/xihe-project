/**
 * task-286 —— JSON 字段编辑器的语法高亮（**只补 cmTheme 没覆盖的那几个 tag**）。
 *
 * ## 为什么需要这一层（浏览器实测，不是推测）
 *
 * `cmTheme.ts` 的 `cmHighlight` 是给 **Markdown** 调的，覆盖
 * `heading/strong/emphasis/link/url/monospace/processingInstruction/comment/keyword/string/quote`。
 * 而 `@lezer/json` 的 `jsonHighlighting`（`@lezer/json/src/highlight.js`）产出的 tag 是
 * `String / Number / True False / PropertyName / Null / ", :" / "[ ]" / "{ }"`。
 * **两者交集只有 `string`（+ `null` 经 `keyword` 间接命中，见下）** ⇒ 键名、数字、布尔、括号
 * 全部吃默认前景色。实测佐证（迁移前，`probe6.mjs`）：7 行 JSON 只量到 2 个 class、
 * 且是同一个 computed color。
 *
 * 也就是说：**只装 `@codemirror/lang-json` 得不到「语法高亮」** —— 语法包只负责解析，
 * 上色是主题的责任。
 *
 * ## 哪些 tag 我不要声明（声明了也是死代码）
 *
 * `highlightingFor()`（`@codemirror/language/dist/index.js:1753-1765`）把**所有**注册的
 * Highlighter 的 class **拼在一起**返回；两个 StyleModule 的 CSS 同特异性时，谁在样式表里
 * 靠后谁赢，而那由扩展注册顺序决定 —— 实测**先注册的 `cmExtensions` 赢**。于是：
 *
 * | tag | cmTheme 覆盖 | 结果 |
 * | --- | --- | --- |
 * | `string` | 是（cmTheme 用 `--primary`） | cmTheme 赢 ⇒ 本文件**不声明** |
 * | `null` | 是（`null` 的父 tag 是 **`keyword`**，`t.null.set = [null, keyword]`） | cmTheme 赢 ⇒ 本文件**不声明** |
 * | `number` / `bool` / `propertyName` / `separator` / `brace` / `squareBracket` | 否 | 本文件负责 |
 *
 * （`t.null` 的父 tag 已用脚本核过：`null parents=[keyword]`、`string parents=[literal]`、
 * `bool parents=[literal]`、`propertyName parents=[name]`、`brace parents=[bracket, punctuation]`。）
 *
 * 与其写一条**永远不生效的声明**（读代码的人会以为它在起作用），不如显式不声明并把这件事写清楚。
 * 少一个「看着有、其实没有」的定义，比多一个更值。
 *
 * ## 视觉语法：只做语义分层，颜色交给主题
 *
 * task-1433：撤销 task-1405 的 `--chart-*` 图表色阶。图表色是为数据可视化挑的高饱和色，
 * 放进编辑器会让键名/数字/布尔呈现红橙，与产品其余灰阶界面割裂。这里只保留
 * lezer tag → 设计 token 的薄绑定；中性浅/深两档由 `@uiw/codemirror-themes` 的
 * `createTheme` 提供（见 `cmTheme.ts` 的 `neutralLight` / `neutralDark`）。
 *
 * | 层 | 元素 | 取值 |
 * | --- | --- | --- |
 * | 骨架 | 键名 `propertyName` | `--foreground` + **600** |
 * | 值 | number / bool；string、null 由 cmTheme 给 | `--primary` |
 * | 结构 | 标点 / 括号 / 分隔符 | `--muted-foreground` |
 * | 变量 | `${…}`（由 MatchDecorator 标出） | `--primary` + **600** |
 *
 * 约束：**只用 `var(--token)`，零十六进制**（与 `cmTheme.ts` 同一契约 ⇒ 自动跟随
 * `data-xh-color` 换主题、不需要任何 JS 监听）。键名加 `fontWeight: 600` 是在不新增
 * 颜色的前提下做「骨架 vs 值」的区分 —— DEV-011 §10 的注意力判据是「按用途分配权重」。
 */
import { HighlightStyle, syntaxHighlighting } from "@codemirror/language";
import { tags as t } from "@lezer/highlight";
import {
    Decoration,
    EditorView,
    MatchDecorator,
    ViewPlugin,
    type DecorationSet,
    type ViewUpdate,
} from "@codemirror/view";
import { readCodeThemePreference } from "../../composables/useCodeTheme";

/**
 * JSON 专用高亮（只声明 `cmHighlight` 未覆盖的 tag）。
 *
 * 刻意**不含** `t.string` 与 `t.null`：它们分别经 `string` / `keyword` 被 `cmTheme`
 * 抢先命中，且先注册者生效。见文件头两张表。
 */
export const jsonHighlight = HighlightStyle.define([
    // 颜色只用语义 token：键名靠字重做骨架，值走主色，字符串由 cmTheme 的 `string` 命中。
    { tag: t.propertyName, color: "var(--foreground)", fontWeight: "600" },
    { tag: t.number, color: "var(--primary)" },
    { tag: t.bool, color: "var(--primary)" },
    // 结构：标点与括号不承载语义，压低一档，避免和值抢注意力。
    { tag: t.separator, color: "var(--muted-foreground)" },
    { tag: [t.squareBracket, t.brace, t.bracket], color: "var(--muted-foreground)" },
]);

/**
 * `${xh.xxx}` 变量独立着色。
 *
 * <p>JSON 语言把整个字符串当作一个 token，语法高亮无法在字符串内部再分层，所以变量不能靠
 * `HighlightStyle` 解决。这里用 CM6 官方的 `MatchDecorator` 在可见范围内标出 `${…}` 区间，
 * 再给这个 class 上色（`--primary` + 加粗）—— 变量是模板里最需要被看见的东西。</p>
 */
const variableMatcher = new MatchDecorator({
    regexp: /\$\{[^}\n]*\}/g,
    decoration: Decoration.mark({ class: "cm-xh-json-var" }),
});

const jsonVariablePlugin = ViewPlugin.fromClass(
    class {
        decorations: DecorationSet;
        constructor(view: EditorView) {
            this.decorations = variableMatcher.createDeco(view);
        }
        update(update: ViewUpdate) {
            this.decorations = variableMatcher.updateDeco(update, this.decorations);
        }
    },
    { decorations: (value) => value.decorations },
);

const jsonVariableTheme = EditorView.theme({
    ".cm-xh-json-var": { color: "var(--primary)", fontWeight: "600" },
});

/** 组合成可直接塞进 `extensions` 的扩展。 */
export const jsonHighlighting = [
    syntaxHighlighting(jsonHighlight),
    jsonVariablePlugin,
    jsonVariableTheme,
];

/**
 * task-1433：中性浅/深主题自带完整的 JSON 高亮；此时必须让出 token 版高亮，
 * 否则 `var(--foreground)` / `var(--primary)` 会在固定浅底/深底上变成反色文字。
 */
export function buildJsonHighlighting() {
    return readCodeThemePreference() === "follow" ? jsonHighlighting : [];
}

/**
 * 供单测断言：本文件必须只写 token、不得出现十六进制色值；
 * 且必须**不得**声明 `string` / `null`（会被 cmTheme 抢先 ⇒ 死代码）。
 * 与 `cmTheme.ts` 的 `CM_THEME_CONTRACT` 同款口径。
 */
export const JSON_HIGHLIGHT_CONTRACT = {
    /** 本文件必须出现的 token。 */
    requiredTokens: ["var(--foreground)", "var(--primary)", "var(--muted-foreground)"],
    /** 变量装饰单独一层（不在 jsonHighlight 的 rules 里）。 */
    variableToken: "var(--primary)",
    /** 不得声明的 tag（被 cmTheme 抢先）。 */
    forbiddenTags: ["string", "null"],
} as const;
