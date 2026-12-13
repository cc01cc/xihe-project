import { ApiError } from "../../composables/api";

/** 审计筛选里 actorId 的合法形态：只放行 UUID，避免把邮箱/用户名当地址交给后端。 */
export const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** 403 / WORKSPACE_FORBIDDEN 视为「无权查看」而不是可重试的加载失败。 */
export function isDenied(cause: unknown): boolean {
    if (!(cause instanceof ApiError)) return false;
    return (
        cause.problem.status === 403 ||
        cause.problem.code === "FORBIDDEN" ||
        cause.problem.code === "WORKSPACE_FORBIDDEN"
    );
}

/** datetime-local 的本地时间 → 可比较的 ISO 瞬时；空串与非法输入都返回 undefined。 */
export function localInstant(value: string): string | undefined {
    if (!value) return undefined;
    const parsed = new Date(value);
    return Number.isNaN(parsed.getTime()) ? undefined : parsed.toISOString();
}
