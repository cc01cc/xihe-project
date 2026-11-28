import { i18n } from "./index";
import { DEFAULT_LOCALE, type Locale } from "./locales.ts";

export { DEFAULT_LOCALE, SUPPORTED_LOCALES } from "./locales.ts";
export type { Locale } from "./locales.ts";

/**
 * PLAN-0602: single place that resolves and applies the runtime locale.
 *
 * <p>task-1440：规范值与回归别名表都在 `./locales.ts`（SSOT），本文件只负责把它们接到
 * vue-i18n 与 `<html lang>`，不再自持任何 locale 字面量。</p>
 *
 * VueUse's `useLocalStorage` persists a string default as a RAW string (`xihe-language` = `en`),
 * but hand-edited or JSON-written files may hold the JSON-quoted form. Callers pass the
 * deserialized value here; `normalizeLocale` accepts either shape plus legacy aliases.
 */
/** Accepts the legacy JSON-quoted form (`"en"`) that hand-edited values use. */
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
 * 历史 / 外部输入 → 规范值（task-1440）。
 *
 * <p><b>这是全仓唯一允许旧 locale 字面量出现的位置</b>（防复发门据此豁免本文件）：旧值一律小写，
 * `_` 视作 `-`，未知输入回落 {@link DEFAULT_LOCALE}。`check-locale-entry` 从本函数体抽取
 * `case "…"` 自动扩展输入域，别名一改判据自动跟随。</p>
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
