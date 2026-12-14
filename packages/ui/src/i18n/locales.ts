/**
 * UI locale 的**单一真源**（SSOT）常量。
 *
 * <p>规范值一律用**书写系统标签**：简体中文 = `zh-Hans`（地域中立，与 `docs/i18n/zh-Hans`
 * 对齐）、英文 = `en`。全仓 UI 运行层（`i18n/index.ts` 的 message 根键、`Locale` 类型、
 * `SUPPORTED_LOCALES`、`DEFAULT_LOCALE`、`<html lang>`）都从这里派生，禁止再各写一份。</p>
 *
 * <p>输入别名（region-based 小写形式）只在 `locale.ts#normalizeLocale` 的别名 switch 里出现，
 * 读取时归一到规范值；未知输入（含 JSON 引号形态等非裸值落盘形态）一律回落 `DEFAULT_LOCALE` ——
 * 不解析、不迁移旧形态。</p>
 *
 * <p>CP 的 `?locale=` wire 契约仍是 region-based（openapi 枚举），那属于传输层
 * `composables/api/_normalize.ts`，与 UI locale 是两套，本模块不参与、也不混改。</p>
 */
export type Locale = "zh-Hans" | "en";

export const DEFAULT_LOCALE: Locale = "zh-Hans";
export const SUPPORTED_LOCALES: readonly Locale[] = ["zh-Hans", "en"];
