import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { apiAuthHeaders, apiGet } from "../../composables/api";
import { applyLocale } from "../../i18n/locale";

/**
 * P1-04：CP 的 seed 名只认 `?locale=` 或 `Accept-Language`，缺省回退 zh-CN。
 * 统一请求头是 UI→CP 的语言边界；页面不得各自拼 locale 参数。
 */
describe("apiAuthHeaders Accept-Language", () => {
    beforeEach(() => {
        applyLocale("zh-Hans");
    });

    afterEach(() => {
        applyLocale("zh-Hans");
        vi.restoreAllMocks();
    });

    it("UI zh-Hans 发送 CP wire locale zh-CN", () => {
        expect(apiAuthHeaders()["Accept-Language"]).toBe("zh-CN");
    });

    it("UI en 发送 CP wire locale en-US", () => {
        applyLocale("en");
        expect(apiAuthHeaders()["Accept-Language"]).toBe("en-US");
    });

    it("调用方显式 Accept-Language 优先，不做二次改写", () => {
        applyLocale("en");
        expect(apiAuthHeaders({ "accept-language": "zh-CN" })["accept-language"]).toBe("zh-CN");
        expect(apiAuthHeaders({ "accept-language": "zh-CN" })["Accept-Language"]).toBeUndefined();
    });

    it("实际 GET 请求携带派生后的 Accept-Language", async () => {
        applyLocale("en");
        const fetchSpy = vi.spyOn(globalThis, "fetch").mockResolvedValueOnce({
            ok: true,
            status: 200,
            json: () => Promise.resolve({}),
        } as Response);
        await apiGet("/org-units");
        const headers = (fetchSpy.mock.calls[0][1] as RequestInit).headers as Record<
            string,
            string
        >;
        expect(headers["Accept-Language"]).toBe("en-US");
    });
});
