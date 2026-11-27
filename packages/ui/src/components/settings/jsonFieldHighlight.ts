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
 * | `string` | 是（task-1405 起 `--chart-1`） | cmTheme 赢 ⇒ 本文件**不声明** |
 * | `null` | 是（`null` 的父 tag 是 **`keyword`**，`t.null.set = [null, keyword]`） | cmTheme 赢 ⇒ 本文件**不声明** |
 * | `number` / `bool` / `propertyName` / `separator` / `brace` / `squareBracket` | 否 | 本文件负责 |
 *
 * （`t.null` 的父 tag 已用脚本核过：`null parents=[keyword]`、`string parents=[literal]`、
 * `bool parents=[literal]`、`propertyName parents=[name]`、`brace parents=[bracket, punctuation]`。）
 *
 * 与其写一条**永远不生效的声明**（读代码的人会以为它在起作用），不如显式不声明并把这件事写清楚。
 * 少一个「看着有、其实没有」的定义，比多一个更值。
 *
 * ## 视觉语法：三层，全部由既有 token 表达
 *
 * | 层 | 元素 | 取值 |
 * | --- | --- | --- |
 * | 骨架 | 键名 `propertyName` | `--chart-2` + **600** |
 * | 值 | number / bool；string、null 由 cmTheme 给 | `--chart-3` / `--chart-4` |
 * | 结构 | 标点 / 括号 / 分隔符 | `--muted-foreground` |
 * | 变量 | `${…}`（由 MatchDecorator 标出） | `--chart-5` + **600** |
 *
 * task-1405 C7：此前所有 token 都落在 `--foreground` / `--primary` / `--muted-foreground`
 * （chroma 恒为 0）⇒ 肉眼看只是深浅、没有颜色。现在键/字符串/数字/布尔/变量各用一支
 * `--chart-*`（五套配色与明暗都有彩度），既区分语义又不写死十六进制。
 *
 * 约束（沿用仓内既有先例，不发明第二套色阶）：**只用 `var(--token)`，零十六进制**
 * （与 `cmTheme.ts` / `diffTheme.css` 同一契约 ⇒ 自动跟随 `data-xh-color` 换主题、
 * 不需要任何 JS 监听）。键名加 `fontWeight: 600` 是在不新增颜色的前提下做「骨架 vs 值」
 * 的区分 —— DEV-011 §10 的注意力判据是「按用途分配权重」。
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

/**
 * JSON 专用高亮（只声明 `cmHighlight` 未覆盖的 tag）。
 *
 * 刻意**不含** `t.string` 与 `t.null`：它们分别经 `string` / `keyword` 被 `cmTheme`
 * 抢先命中，且先注册者生效。见文件头两张表。
 */
export const jsonHighlight = HighlightStyle.define([
    // task-1405 C7：键 / 数字 / 布尔各走一支 chart token（五套配色与明暗都带彩度），
    // 不再落灰阶。字符串由 cmTheme 的 `string` 走 --chart-1（本文件不声明，见上方表格）。
    { tag: t.propertyName, color: "var(--chart-2)", fontWeight: "600" },
    { tag: t.number, color: "var(--chart-3)" },
    { tag: t.bool, color: "var(--chart-4)" },
    // 结构：标点与括号不承载语义，压低一档，避免和值抢注意力。
    { tag: t.separator, color: "var(--muted-foreground)" },
    { tag: [t.squareBracket, t.brace, t.bracket], color: "var(--muted-foreground)" },
]);

/**
 * `${xh.xxx}` 变量独立着色。
 *
 * <p>JSON 语言把整个字符串当作一个 token，语法高亮无法在字符串内部再分层，所以变量不能靠
 * `HighlightStyle` 解决。这里用 CM6 官方的 `MatchDecorator` 在可见范围内标出 `${…}` 区间，
 * 再给这个 class 上色（`--chart-5` + 加粗）—— 变量是模板里最需要被看见的东西。</p>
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
    ".cm-xh-json-var": { color: "var(--chart-5)", fontWeight: "600" },
});

/** 组合成可直接塞进 `extensions` 的扩展。 */
export const jsonHighlighting = [
    syntaxHighlighting(jsonHighlight),
    jsonVariablePlugin,
    jsonVariableTheme,
];

/**
 * 供单测断言：本文件必须只写 token、不得出现十六进制色值；
 * 且必须**不得**声明 `string` / `null`（会被 cmTheme 抢先 ⇒ 死代码）。
 * 与 `cmTheme.ts` 的 `CM_THEME_CONTRACT` 同款口径。
 */
export const JSON_HIGHLIGHT_CONTRACT = {
    /** 本文件必须出现的 token。 */
    requiredTokens: [
        "var(--chart-2)",
        "var(--chart-3)",
        "var(--chart-4)",
        "var(--muted-foreground)",
    ],
    /** 变量装饰单独一层（不在 jsonHighlight 的 rules 里）。 */
    variableToken: "var(--chart-5)",
    /** 不得声明的 tag（被 cmTheme 抢先）。 */
    forbiddenTags: ["string", "null"],
} as const;
