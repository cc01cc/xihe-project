import type { TypedTranslate } from "@/i18n/useT";

import { ApiError } from "../../../composables/api";

type Translate = TypedTranslate;

/** 预检失败的可读原因：先按稳定错误码映射，再回落到 CP detail / 客户端兜底文案。 */
export function preflightReason(t: Translate, cause: unknown): string {
    if (cause instanceof ApiError) {
        if (cause.problem.code === "RUNTIME_UNAVAILABLE") return t("workspace.runtimeUnavailable");
        if (cause.problem.code === "INVALID_EXECUTION_MODE")
            return t("workspace.preflightInvalidMode");
        if (cause.problem.code === "INVALID_HOST_PATH")
            return t("workspace.preflightInvalidHostPath");
        return cause.problem.detail || cause.message;
    }
    return cause instanceof Error ? cause.message : t("workspace.preflightFailed");
}

/** 创建工作区失败的可读原因（与预检是同族但错误码集合不同）。 */
export function createReason(t: Translate, cause: unknown): string {
    if (cause instanceof ApiError) {
        if (cause.problem.code === "RUNTIME_UNAVAILABLE") return t("workspace.runtimeUnavailable");
        if (cause.problem.code === "DIRECT_ATTACH_UNAVAILABLE")
            return t("workspace.directAttachUnavailable");
        if (cause.problem.code === "IDEMPOTENCY_KEY_REUSE")
            return t("workspace.idempotencyConflict");
        return cause.problem.detail || cause.message;
    }
    return cause instanceof Error ? cause.message : t("workspace.createFailed");
}

/** MXC 安装快照读取失败只影响 CTA，原因按 CP detail 原文呈现。 */
export function mxcInstallReason(cause: unknown): string {
    if (cause instanceof ApiError) {
        return cause.problem.detail || cause.problem.code;
    }
    return String(cause);
}
