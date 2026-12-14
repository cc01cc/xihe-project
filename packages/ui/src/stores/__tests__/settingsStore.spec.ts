import { describe, it, expect, beforeEach } from "vitest";
import { nextTick } from "vue";
import { setActivePinia, createPinia } from "pinia";
import { sanitizeStoredTheme, useSettingsStore } from "../settings";
import { DEFAULT_LOCALE, applyLocale } from "../../i18n/locale";
import type { Locale } from "../../i18n/locales";
import { i18n } from "../../i18n";

// `useLocalStorage` with a string default persists a RAW string and flushes on the next tick.
const persisted = () => localStorage.getItem("xihe-language");
const otherLocale: Locale = DEFAULT_LOCALE === "zh-Hans" ? "en" : "zh-Hans";

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    applyLocale(DEFAULT_LOCALE);
});

describe("useSettingsStore", () => {
    it("theme defaults to system", () => {
        const store = useSettingsStore();
        expect(store.theme).toBe("system");
    });

    it("language defaults to the canonical default locale", () => {
        const store = useSettingsStore();
        expect(store.language).toBe(DEFAULT_LOCALE);
    });

    it("boots from the persisted raw language and applies it to i18n and <html lang>", () => {
        localStorage.setItem("xihe-language", otherLocale);
        setActivePinia(createPinia());
        const store = useSettingsStore();
        expect(store.language).toBe(otherLocale);

        expect(store.initLanguage()).toBe(otherLocale);
        expect(i18n.global.locale.value).toBe(otherLocale);
        expect(document.documentElement.lang).toBe(otherLocale);
    });

    it("falls back and rewrites a JSON-quoted value instead of parsing it", async () => {
        localStorage.setItem("xihe-language", JSON.stringify(otherLocale));
        setActivePinia(createPinia());
        const store = useSettingsStore();
        // 引号形态不是合法落盘形态：读侧不猜旧形态，直接回落默认并就地改写。
        expect(store.language).toBe(DEFAULT_LOCALE);

        expect(store.initLanguage()).toBe(DEFAULT_LOCALE);
        await nextTick();
        expect(persisted()).toBe(DEFAULT_LOCALE);
    });

    it("switches i18n + <html lang> + localStorage in one call", async () => {
        const store = useSettingsStore();
        store.setLanguage(otherLocale);
        await nextTick();

        expect(store.language).toBe(otherLocale);
        expect(i18n.global.locale.value).toBe(otherLocale);
        expect(document.documentElement.lang).toBe(otherLocale);
        expect(persisted()).toBe(otherLocale);
    });

    it("accepts legacy spellings and persists the canonical locale", async () => {
        const store = useSettingsStore();
        expect(store.setLanguage("en")).toBe(otherLocale);
        await nextTick();
        expect(persisted()).toBe(otherLocale);

        expect(store.setLanguage("zh_Hans")).toBe(DEFAULT_LOCALE);
        await nextTick();
        expect(persisted()).toBe(DEFAULT_LOCALE);
    });

    it("keeps the choice across a simulated reload", async () => {
        useSettingsStore().setLanguage(otherLocale);
        await nextTick();
        // Reload: new pinia + new store instance read the same persisted key.
        setActivePinia(createPinia());
        const reloaded = useSettingsStore();
        expect(reloaded.language).toBe(otherLocale);
        expect(reloaded.initLanguage()).toBe(otherLocale);
        expect(i18n.global.locale.value).toBe(otherLocale);
        expect(document.documentElement.lang).toBe(otherLocale);
    });

    it("falls back and rewrites localStorage when the persisted value is invalid", async () => {
        localStorage.setItem("xihe-language", "fr-FR");
        setActivePinia(createPinia());
        const store = useSettingsStore();
        expect(store.language).toBe(DEFAULT_LOCALE);
        expect(store.initLanguage()).toBe(DEFAULT_LOCALE);
        await nextTick();
        expect(persisted()).toBe(DEFAULT_LOCALE);
        expect(i18n.global.locale.value).toBe(DEFAULT_LOCALE);
        expect(document.documentElement.lang).toBe(DEFAULT_LOCALE);
    });
});

describe("sanitizeStoredTheme（读侧白名单）", () => {
    it("只认三种裸值，未知/引号形态一律回落默认", () => {
        expect(sanitizeStoredTheme("dark")).toBe("dark");
        expect(sanitizeStoredTheme("light")).toBe("light");
        expect(sanitizeStoredTheme("system")).toBe("system");
        // 引号形态不是合法落盘形态：不解析，回落默认（防"旧形态悄悄复活"）
        expect(sanitizeStoredTheme('"dark"')).toBe("system");
        expect(sanitizeStoredTheme(JSON.stringify("dark"))).toBe("system");
        expect(sanitizeStoredTheme("bogus")).toBe("system");
        expect(sanitizeStoredTheme("{}")).toBe("system");
        expect(sanitizeStoredTheme("")).toBe("system");
        expect(sanitizeStoredTheme(null)).toBe("system");
        expect(sanitizeStoredTheme(undefined)).toBe("system");
        expect(sanitizeStoredTheme({ theme: "dark" })).toBe("system");
    });
});
