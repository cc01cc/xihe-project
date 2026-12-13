import type { AuditEntry, AuditEntryType } from "@/types";
import type { I18nKey } from "@/i18n/generated/I18nKey";

/**
 *  · 就近审计入口共用的**呈现纯函数**。
 *
 * <p>两个面板（会话 / MCP）必须用同一套状态判定与文案键，否则「空列表」与「无权限」
 * 会在一处正确、另一处又混为一谈。这里只做纯派生，不碰 store 与请求。</p>
 */
export type AuditLoadState = "loading" | "ready" | "empty" | "denied" | "failed";

/** 只读审计面上真正表示「没有权限」的 Problem 码；其余 403 也按无权限呈现。 */
const DENIED_CODES = new Set(["FORBIDDEN", "AUTHORIZATION_REQUIRED"]);

/**
 * 复核：CP `GET /audit/entries` 只有 `isAuthenticated + owner 过滤`，
 * 正常的无记录响应是 `200 + entries: []`，**不是** 403。
 * 因此这里刻意先判 loading → error → empty，绝不把空列表说成无权限。
 */
export function isAuditDenied(cause: unknown): boolean {
    const problem = (cause as { problem?: { status?: unknown; code?: unknown } } | null)?.problem;
    if (!problem) return false;
    if (typeof problem.status === "number" && problem.status === 403) return true;
    return typeof problem.code === "string" && DENIED_CODES.has(problem.code.trim());
}

export function auditLoadState(input: {
    loading: boolean;
    error: unknown;
    entryCount: number;
}): AuditLoadState {
    if (input.loading) return "loading";
    if (input.error) return isAuditDenied(input.error) ? "denied" : "failed";
    return input.entryCount === 0 ? "empty" : "ready";
}

/** 会话面板默认展示的三类；workspace_job 归工作区任务页，不在本面板冒充。 */
export const SESSION_AUDIT_TYPES: readonly AuditEntryType[] = [
    "chat_run",
    "mcp_invocation",
    "approval",
];

export function countByType(entries: readonly AuditEntry[]): Record<AuditEntryType, number> {
    const counts: Record<AuditEntryType, number> = {
        chat_run: 0,
        workspace_job: 0,
        mcp_invocation: 0,
        approval: 0,
        tool_bridge: 0,
    };
    for (const entry of entries) counts[entry.type] += 1;
    return counts;
}

export function auditTypeLabelKey(type: AuditEntryType): I18nKey {
    switch (type) {
        case "chat_run":
            return "auditPanels.typeChatRun";
        case "mcp_invocation":
            return "auditPanels.typeMcpInvocation";
        case "approval":
            return "auditPanels.typeApproval";
        case "workspace_job":
            return "settings.auditTypeWorkspaceJob";
        case "tool_bridge":
            return "auditPanels.typeToolBridge";
    }
}

/** 单条记录的可读标题：优先历史表的安全摘要，缺省按类型回退，绝不渲染空串。 */
export function auditEntryTitle(entry: AuditEntry, fallback: string): string {
    const summary = entry.summary?.trim();
    return summary && summary.length > 0 ? summary : fallback;
}

/** 失败/中止类状态：这些行即使没有 errorCode 也要露出原因与下钻入口。 */
const FAILURE_STATUSES = new Set([
    "failed",
    "error",
    "cancelled",
    "canceled",
    "denied",
    "rejected",
    "expired",
    "timeout",
    "dispatch_failed",
    "ambiguous",
]);

export function isAuditFailure(entry: AuditEntry): boolean {
    if (entry.errorCode?.trim()) return true;
    return FAILURE_STATUSES.has((entry.status ?? "").trim().toLowerCase());
}
