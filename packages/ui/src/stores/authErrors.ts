/**
 * 认证失败 cause → 「本地化主文案 + 稳定码 + 诊断 detail」。
 *
 * <p>从 `stores/auth.ts` 抽出：只写三个错误 ref，不碰会话；码合成口径原样搬家。</p>
 */
import type { Ref } from "vue";
import { AUTH_ERROR_KEYS } from "./authAtoms";
import { i18n } from "../i18n";
import { problemDetailText } from "../lib/errorMessages";
import { logger } from "../lib/logger";

interface AuthErrorContext {
    error: Ref<string | null>;
    errorDetail: Ref<string | null>;
    lastError: Ref<{ code: string; retryAfterSeconds?: number } | null>;
}

export function useAuthErrorMapper(ctx: AuthErrorContext) {
    const { error, errorDetail, lastError } = ctx;

    /**
     * 把认证失败的 cause 拆成「本地化主文案 + 稳定码 + 诊断 detail」。
     * 无 problem.code 时合成 `AUTH_HTTP_<status>` / `AUTH_UNKNOWN`，保证码恒非空。
     */
    function applyAuthError(cause: unknown, fallbackKey: string, action: string): void {
        const problem = (
            cause as {
                problem?: { code?: unknown; status?: unknown; detail?: unknown };
            } | null
        )?.problem;
        const rawCode = typeof problem?.code === "string" ? problem.code.trim() : "";
        const status = typeof problem?.status === "number" ? problem.status : undefined;
        const code = rawCode || (status ? `AUTH_HTTP_${status}` : "AUTH_UNKNOWN");
        const key = AUTH_ERROR_KEYS[code];
        const copy = code === "API_ERROR" || !key ? i18n.global.t(fallbackKey) : i18n.global.t(key);
        const detail = problemDetailText(cause, "") || null;
        const retryAfterSeconds = (cause as { retryAfterSeconds?: number } | null)
            ?.retryAfterSeconds;
        logger.error(`${action} failed [${code}] ${detail ?? copy}`);
        error.value = copy;
        errorDetail.value = detail;
        lastError.value = retryAfterSeconds === undefined ? { code } : { code, retryAfterSeconds };
    }

    /**
     * Refresh the caller's capability projection from `GET /auth/me`.
     *
     * <p>Capabilities ride on the login/register response, so a fresh sign-in is already
     * correct. This exists for the two cases where the cached `xihe-user` is stale: a reload with a
     * user object written by a pre-upgrade build (no `capabilities` field at all), and a capability
     * change made by another administrator. Failure is soft — the cached user stays and CP remains
     * authoritative.</p>
     */

    return { applyAuthError };
}
