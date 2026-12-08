import { i18n } from "../../../../../i18n";
import { presentError } from "../../../../../lib/errorMessages";
import { ApiError } from "../../../../../composables/api";
import type { SSEErrorPayload } from "./types";

export function asErrorPayload(
    cause: unknown,
    fallbackCode = "AGENT_STREAM_FAILED",
): SSEErrorPayload {
    if (cause instanceof ApiError) {
        return {
            code: cause.problem.code,
            detail: cause.problem.detail ?? cause.message,
            requestId: cause.problem.requestId,
            runId: cause.problem.runId,
            provider: cause.problem.provider,
            model: cause.problem.model,
            retryable: cause.problem.retryable,
            outcome: cause.problem.outcome,
            retryAfterSeconds:
                cause.problem.retryAfterSeconds ?? cause.retryAfterSeconds ?? undefined,
            resourceKind: cause.problem.resourceKind,
        };
    }
    return {
        code: fallbackCode,
        detail: cause instanceof Error ? cause.message : String(cause),
        retryable: true,
        outcome: "error",
    };
}

/** 4xx（429 除外）是终态；429 仍由 transport 退避重试。 */
export function isTerminalConnectionFailure(cause: unknown): boolean {
    if (!(cause instanceof ApiError)) return false;
    const status = cause.problem.status;
    return status >= 400 && status < 500 && status !== 429;
}

export function localizedErrorText(failure: SSEErrorPayload): string {
    return presentError(i18n.global.t, { code: failure.code, detail: failure.detail }).copy;
}

/** 代发/绑定被拒的业务码给本地化提示，其余走统一错误文案。 */
export function sendErrorMessage(payload: SSEErrorPayload): string {
    if (payload.code === "PARTICIPANT_CAP_DENIED") {
        return i18n.global.t("workspace.speakAsCapDenied");
    }
    if (payload.code === "PARTICIPANT_DISABLED") {
        return i18n.global.t("workspace.speakAsDisabled");
    }
    if (payload.code === "NO_RECIPIENT") {
        return i18n.global.t("chat.noRecipient");
    }
    if (payload.code === "API_TYPE_REBIND_REQUIRED") {
        return i18n.global.t("chat.rebindRequired");
    }
    return localizedErrorText(payload);
}
