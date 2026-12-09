/**
 * SSE **载荷解析**（task-1584 从 useSSE.ts 拆出）：把 wire JSON 归一化成内部形状的纯函数。
 *
 * 全部是纯函数，不碰 store / ref / 连接状态 ⇒ 与事件分发和状态归并解耦。
 */
import type { Diagnostic, DiagnosticsBundle, ToolCall } from "../../../../../types";

import type { AgentContextTruncation } from "./types";

/**
 * BL-306: per-tab SSE connection instance (in-memory **only** — never sessionStorage:
 * a duplicated tab copies sessionStorage and would then share one server-side entry).
 * Stable across reconnects within this tab so the server replaces the same entry instead of
 * leaking a new one on every retry.
 */
export const SSE_CONNECTION_ID = (() => {
    const cryptoObject = globalThis.crypto;
    if (cryptoObject && typeof cryptoObject.randomUUID === "function") {
        return cryptoObject.randomUUID();
    }
    return `sse-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
})();

export interface LangChainTextBlock {
    type: string;
    text?: string;
}

/**
 * PLAN-0631 D31-08: read the responder attribution off the SSE envelope.
 *
 * Three outcomes, deliberately distinct:
 *  - a string ⇒ that session participant produced this event;
 *  - `null` ⇒ the event is explicitly producer-less (CP writes `participantId: null`);
 *  - `undefined` ⇒ the key is absent (older CP / non-object payload) ⇒ **unknown**.
 * Unknown must never be turned into a default responder (DEV-032), so callers only stamp on a string.
 *
 * The `includes` fast path keeps this off the hot path: token payloads usually have no
 * attribution key, so the common case costs one scan instead of a second `JSON.parse`
 * per token (D31-12: no new per-token work).
 */
export function parseParticipantEnvelope(raw: string): string | null | undefined {
    if (!raw.includes('"participantId"')) return undefined;
    try {
        const data = JSON.parse(raw) as { participantId?: unknown } | null;
        if (!data || typeof data !== "object") return undefined;
        return typeof data.participantId === "string" ? data.participantId : null;
    } catch {
        return undefined;
    }
}

export function normalizeTokenContent(content: unknown): string {
    if (typeof content === "string") {
        return content;
    }
    if (Array.isArray(content)) {
        return content
            .map((block: unknown) => {
                if (typeof block === "string") return block;
                const b = block as LangChainTextBlock;
                if (b.type === "text" && typeof b.text === "string") return b.text;
                return "";
            })
            .join("");
    }
    return "";
}

/**
 * 解析 `done.agentContextTruncation`：**键缺席 = 未截断**（不是全 0）；形状不合法或
 * `droppedMessages <= 0` 同样视为未截断，避免把噪音渲染成提示。
 * 形状来自 Agent `Truncation.to_wire()`（见 agent/context/inbound_limits.py），
 * 不是手造：`droppedMessages/droppedBytes/keptMessages/keptBytes/limitMessages/limitBytes/strategy`。
 */
export function parseAgentContextTruncation(value: unknown): AgentContextTruncation | undefined {
    if (!value || typeof value !== "object") return undefined;
    const record = value as Record<string, unknown>;
    if (typeof record.droppedMessages !== "number" || typeof record.keptMessages !== "number") {
        return undefined;
    }
    if (record.droppedMessages <= 0 || record.keptMessages < 0) return undefined;
    const numberOrUndefined = (key: string): number | undefined =>
        typeof record[key] === "number" ? (record[key] as number) : undefined;
    return {
        droppedMessages: record.droppedMessages,
        droppedBytes: numberOrUndefined("droppedBytes"),
        keptMessages: record.keptMessages,
        keptBytes: numberOrUndefined("keptBytes"),
        limitMessages: numberOrUndefined("limitMessages"),
        limitBytes: numberOrUndefined("limitBytes"),
        strategy: typeof record.strategy === "string" ? record.strategy : undefined,
    };
}

export const STREAM_TIMEOUT_MS = 30000;

/**
 * PLAN-0342 T1.5: defensive normalization of the optional `diagnostics` bundle
 * on `tool_result`. Unknown/malformed entries are dropped; an empty item list
 * counts as "no diagnostics" so the card keeps its legacy collapsed shape.
 */
export function normalizeDiagnostics(value: unknown): DiagnosticsBundle | undefined {
    if (!value || typeof value !== "object") return undefined;
    const raw = value as { items?: unknown; total?: unknown; confidence?: unknown };
    if (!Array.isArray(raw.items)) return undefined;

    const items: Diagnostic[] = [];
    for (const entry of raw.items) {
        if (!entry || typeof entry !== "object") continue;
        const item = entry as Record<string, unknown>;
        if (typeof item.message !== "string" || item.message.length === 0) continue;
        items.push({
            file: typeof item.file === "string" && item.file.length > 0 ? item.file : null,
            line: typeof item.line === "number" ? item.line : null,
            column: typeof item.column === "number" ? item.column : null,
            severity:
                item.severity === "warning" || item.severity === "note" ? item.severity : "error",
            kind: typeof item.kind === "string" ? item.kind : null,
            message: item.message,
            confidence: item.confidence === "low" ? "low" : "high",
        });
    }
    if (items.length === 0) return undefined;

    const total = typeof raw.total === "number" ? Math.max(raw.total, items.length) : items.length;
    return {
        items,
        total,
        confidence: raw.confidence === "low" ? "low" : "high",
    };
}

export const UNTRUSTED_ENVELOPE_RE = /^<untrusted-tool-output>\n[^\n]*\n/;

/**
 * PLAN-0342 review fix: the MCP client prefixes failures with `Tool error:`
 * *inside* the untrusted envelope, so match after stripping the wrapper.
 */
export function stripUntrustedEnvelope(result: string): string {
    return result.startsWith("<untrusted-tool-output>")
        ? result.replace(UNTRUSTED_ENVELOPE_RE, "").replace(/\n?<\/untrusted-tool-output>\s*$/, "")
        : result;
}

export const TOOL_CALL_STATUSES: ReadonlySet<ToolCall["status"]> = new Set([
    "running",
    "completed",
    "failed",
    "pending",
    "cancelled",
]);

/**
 * PLAN-0649 M3: the Agent now publishes an authoritative `status` on `tool_result`
 * (spec §1), so the event wins over any text inference.
 *
 * The legacy text sniff stays as the fallback for an older Agent — and it is
 * exactly why it must not be the primary source any more: the tool result body is
 * withheld on every surface, so a placeholder could only ever read as "completed".
 */
export function toolResultStatus(result: unknown, status?: unknown): ToolCall["status"] {
    if (typeof status === "string" && TOOL_CALL_STATUSES.has(status as ToolCall["status"])) {
        return status as ToolCall["status"];
    }
    if (typeof result !== "string") return "completed";
    return stripUntrustedEnvelope(result).startsWith("Tool error:") ? "failed" : "completed";
}
