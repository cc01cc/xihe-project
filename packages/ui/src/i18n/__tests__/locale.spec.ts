import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { applyLocale, DEFAULT_LOCALE, normalizeLocale, SUPPORTED_LOCALES } from "../locale";
import { i18n } from "../index";

beforeEach(() => {
    applyLocale(DEFAULT_LOCALE);
});

afterEach(() => {
    applyLocale(DEFAULT_LOCALE);
});

describe("i18n locale resolution (PLAN-0602)", () => {
    it("ships exactly the two supported locales", () => {
        expect([...SUPPORTED_LOCALES]).toEqual(["zh-Hans", "en"]);
        expect(i18n.global.availableLocales).toEqual(expect.arrayContaining(["zh-Hans", "en"]));
    });

    it("normalizes supported spellings and falls back for unknown input", () => {
        expect(normalizeLocale("zh-CN")).toBe("zh-Hans");
        expect(normalizeLocale("zh_Hans")).toBe("zh-Hans");
        expect(normalizeLocale("zh")).toBe("zh-Hans");
        expect(normalizeLocale("en-US")).toBe("en");
        expect(normalizeLocale("EN_us")).toBe("en");
        expect(normalizeLocale("en")).toBe("en");
        expect(normalizeLocale("fr-FR")).toBe("zh-Hans");
        expect(normalizeLocale("")).toBe("zh-Hans");
        expect(normalizeLocale(null)).toBe("zh-Hans");
        expect(normalizeLocale(undefined)).toBe("zh-Hans");
        expect(normalizeLocale({ locale: "en-US" })).toBe("zh-Hans");
        // 落盘契约只有裸值：JSON 引号形态（`"en"`）不再被容忍，未知形态回落默认。
        expect(normalizeLocale(JSON.stringify("en-US"))).toBe("zh-Hans");
        expect(normalizeLocale('"en"')).toBe("zh-Hans");
    });

    it("applies the locale to vue-i18n and <html lang> together", () => {
        expect(applyLocale("en-US")).toBe("en");
        expect(i18n.global.locale.value).toBe("en");
        expect(document.documentElement.lang).toBe("en");
        expect(i18n.global.t("settings.language")).toBe("Language");

        expect(applyLocale("zh-CN")).toBe("zh-Hans");
        expect(i18n.global.locale.value).toBe("zh-Hans");
        expect(document.documentElement.lang).toBe("zh-Hans");
        expect(i18n.global.t("settings.language")).toBe("语言");
    });

    it("cleans an invalid value back to the default in every sink", () => {
        expect(applyLocale("klingon")).toBe("zh-Hans");
        expect(i18n.global.locale.value).toBe("zh-Hans");
        expect(document.documentElement.lang).toBe("zh-Hans");
    });
});
