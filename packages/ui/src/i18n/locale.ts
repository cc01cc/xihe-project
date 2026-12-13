import { i18n } from "./index";
import { DEFAULT_LOCALE, type Locale } from "./locales.ts";

export { DEFAULT_LOCALE, SUPPORTED_LOCALES } from "./locales.ts";
export type { Locale } from "./locales.ts";

/**
 * Single place that resolves and applies the runtime locale.
 *
 * <p>规范值与输入别名表都在 `./locales.ts`（SSOT），本文件只负责把它们接到
 * vue-i18n 与 `<html lang>`，不自持任何 locale 字面量。</p>
 *
 * VueUse's `useLocalStorage` persists a string default as a RAW string (`xihe-language` = `en`),
 * but hand-edited or JSON-written files may hold the JSON-quoted form. Callers pass the
 * deserialized value here; `normalizeLocale` accepts either shape plus the alias table.
 */
/** Accepts the JSON-quoted form (`"en"`) that hand-edited values use. */
function stripJsonQuotes(value: string): string {
    if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
        try {
            const parsed: unknown = JSON.parse(value);
            if (typeof parsed === "string") return parsed;
        } catch {
            // fall through: keep raw value and let the alias switch / default decide
        }
    }
    return value;
}

/**
 * 持久化值或外部输入 → 规范 locale。
 *
 * <p><b>这是全仓唯一允许输入别名出现的位置</b>（`check-i18n-key-invariant` 的 locale 段据此豁免本文件）：
 * 比较前一律小写、`_` 视作 `-`，未知输入回落 {@link DEFAULT_LOCALE}。
 * 首屏脚本 `packages/ui/index.html` 另有一份同形别名表（在模块加载前设置 `lang`），
 * 两处必须逐条对应，改一处要同批改另一处。</p>
 */
export function normalizeLocale(raw: unknown): Locale {
    if (typeof raw !== "string") return DEFAULT_LOCALE;
    switch (stripJsonQuotes(raw).trim().toLowerCase().replace(/_/g, "-")) {
        case "zh":
        case "zh-cn":
        case "zh-hans":
        case "zh-hans-cn":
        case "zh-chs":
            return DEFAULT_LOCALE;
        case "en":
        case "en-us":
        case "en-gb":
        case "en-lang":
            return "en";
        default:
            return DEFAULT_LOCALE;
    }
}

/** Applies the locale to vue-i18n and to `<html lang>`; returns the resolved locale. */
export function applyLocale(raw: unknown): Locale {
    const resolved = normalizeLocale(raw);
    i18n.global.locale.value = resolved;
    if (typeof document !== "undefined") {
        document.documentElement.lang = resolved;
    }
    return resolved;
}
