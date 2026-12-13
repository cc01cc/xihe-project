/**
 * 静态门脚本（`scripts/*.mjs`）没有 `.d.ts`，spec 直接消费它们时 TS 报 TS7016。
 *
 * <p>这里只给**被测试消费的那几个导出**声明最小形状；脚本改了签名这里会红，
 * 正是要的效果。ambient 声明不能写相对模块名（TS2436），所以用通配 `*.mjs`。</p>
 */
declare module "*.mjs" {
    /** 去掉 CSS/模板注释后的源码，供「注释里的字符串不算命中」这类判据使用。 */
    export function stripComments(source: string): string;
    /** 触发器宽度判据：缺可收缩/省略约束即 `ok: false`。 */
    export function triggerWidthVerdict(chunk: string): { ok: boolean; reason?: string };
    /** 互斥单选组误用（Checkbox/aria-pressed 当单选）的命中列表。 */
    export function exclusiveToggleGroups(source: string): { key: string }[];
}
