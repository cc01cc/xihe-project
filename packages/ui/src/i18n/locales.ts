/**
 * task-1440：UI locale 的**单一真源**（SSOT）常量。
 *
 * <p>规范值一律用**书写系统标签**：简体中文 = `zh-Hans`（地域中立，与 `docs/i18n/zh-Hans`
 * 对齐）、英文 = `en`。全仓 UI 运行层（`i18n/index.ts` 的 message 根键、`Locale`/`Language`
 * 类型、`SUPPORTED_LOCALES`、`DEFAULT_LOCALE`、`<html lang>`）都从这里派生，禁止再各写一份。</p>
 *
 * <p>历史值（region-based 小写别名）只在 `locale.ts#normalizeLocale` 的别名 switch 里
 * 出现（读取用、一律小写），读取时归一到规范值，保证已持久化的 `xihe-language` 不丢偏好。</p>
 *
 * <p>注意：CP 的 `?locale=` wire 契约仍是 region-based（openapi 枚举未变），那属于传输层
 * `composables/api/_normalize.ts`，与 UI locale 是两套，本模块不参与、也不混改。</p>
 */
export type Locale = "zh-Hans" | "en";

export const DEFAULT_LOCALE: Locale = "zh-Hans";
export const SUPPORTED_LOCALES: readonly Locale[] = ["zh-Hans", "en"];
