/** 工具错误归一化（`tool_result` 的 error 字段与 result 文本两条来源共用这一份）。 */
export function normalizeToolError(value: unknown): {
    error?: string;
    errorCode?: string;
    retryable?: boolean;
} {
    if (typeof value === "string") {
        const error = value.trim();
        return error ? { error } : {};
    }
    if (typeof value !== "object" || value === null || Array.isArray(value)) return {};
    const record = value as Record<string, unknown>;
    const message = [record.message, record.detail, record.error].find(
        (candidate): candidate is string =>
            typeof candidate === "string" && candidate.trim() !== "",
    );
    const code = [record.errorCode, record.code, record.reasonCode].find(
        (candidate): candidate is string =>
            typeof candidate === "string" && candidate.trim() !== "",
    );
    return {
        ...(message ? { error: message.trim() } : {}),
        ...(code ? { errorCode: code.trim() } : {}),
        ...(typeof record.retryable === "boolean" ? { retryable: record.retryable } : {}),
    };
}

export function toolErrorFromResult(result: string): ReturnType<typeof normalizeToolError> {
    try {
        const parsed: unknown = JSON.parse(result);
        if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) return {};
        const record = parsed as Record<string, unknown>;
        return normalizeToolError(record.error ?? record);
    } catch {
        return {};
    }
}
