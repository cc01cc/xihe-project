import { computed } from "vue";
import { defineStore } from "pinia";
import { useLocalStorage } from "@vueuse/core";
import type { Language } from "../types";
import { DEFAULT_LOCALE, applyLocale, normalizeLocale } from "../i18n/locale";

/**
 * 明暗：`xihe-theme` 的**唯一**持久化面。
 *
 * <p>为什么把它从 `useTheme` 里提出来成模块级单例：同一个键若有**两个写者、两种序列化**，
 * 就会出现"点了深色、刷新回浅色"的历史 bug。现在**只有这一处写 localStorage**，形态固定**裸值**；
 * `useColorMode` 降级为受控的应用层（见 `composables/useTheme.ts`）。
 * `index.html` 的预涂脚本与本文件**同口径**：只认裸值，读不到/认不出就按默认渲染。</p>
 *
 * <p>`xihe-color-scheme`（配色方案）是**另一条轴**，本文件不读不写。</p>
 */
export const THEME_STORAGE_KEY = "xihe-theme";

export type ThemeMode = "light" | "dark" | "system";

const THEME_MODES: readonly ThemeMode[] = ["light", "dark", "system"];

function isThemeMode(value: unknown): value is ThemeMode {
    return typeof value === "string" && (THEME_MODES as readonly string[]).includes(value);
}

const DEFAULT_THEME_MODE: ThemeMode = "system";

/**
 * 读侧白名单：磁盘/外部值只认三种裸值模式，其余（引号形态、垃圾结构、未知串）一律回落默认。
 * 不解析历史形态、不迁移、不回写旧键 —— 未知值就是没选过。
 */
export function sanitizeStoredTheme(raw: unknown): ThemeMode {
    return isThemeMode(raw) ? raw : DEFAULT_THEME_MODE;
}

/**
 * 明暗 SSOT（模块级 ref，不依赖 Pinia 实例，composable 与 store 共用同一份）。
 * 落盘形态固定为**裸值**（`dark` / `light` / `system`）—— 负断言基准：
 * 任何动作后磁盘上只允许这一种形态。
 */
export const themeStorage = useLocalStorage<ThemeMode>(THEME_STORAGE_KEY, DEFAULT_THEME_MODE);

// 读侧校验：磁盘上的坏值不进入应用层（就地改写为默认，形态仍是裸值）。
const bootTheme = sanitizeStoredTheme(themeStorage.value);
if (bootTheme !== themeStorage.value) {
    themeStorage.value = bootTheme;
}

export const useSettingsStore = defineStore("settings", () => {
    const theme = themeStorage,
        // VueUse persists a string default as a RAW string, so read and write stay raw.
        storedLanguage = useLocalStorage<Language>("xihe-language", DEFAULT_LOCALE),
        // Always a supported locale: unknown persisted values fall back on read.
        language = computed<Language>(() => normalizeLocale(storedLanguage.value));

    /** Applies a language choice to vue-i18n, `<html lang>` and the persisted key. */
    function setLanguage(next: unknown): Language {
        const resolved = normalizeLocale(next);
        storedLanguage.value = resolved;
        return applyLocale(resolved);
    }

    /** Boot hook: apply (and clean) the persisted value before the first paint. */
    function initLanguage(): Language {
        const resolved = normalizeLocale(storedLanguage.value);
        if (storedLanguage.value !== resolved) storedLanguage.value = resolved;
        return applyLocale(resolved);
    }

    return {
        theme,
        language,
        setLanguage,
        initLanguage,
    };
});
