import type { JobSummary, MessagePart, ToolCall } from "../../../../types";
import { normalizeToolEntityRefs, type WireToolEntityRef } from "../../../../lib/toolEntityRefs";

/**
 * messages DTO 的 `jobSummary` → tool 卡片。
 *
 * tool_result 不持久化，刷新后 job 卡片只能从 `workspace_jobs` 投影重建
 *（唯一消费方是 ChatPanel 的加载链路）。
 */
export function jobStatusToToolStatus(status: string): ToolCall["status"] {
    if (status === "running") return "running";
    if (status === "succeeded") return "completed";
    return "failed";
}

/**
 * 历史 reasoning 字段 → 消息 parts 的唯一装配点。
 *
 * reasoning 是 assistant Message 上的独立 durable 字段，正文里没有对应文本，所以刷新后必须由它
 * 重建 thinking part；顺序与直播一致（思考在前、正文在后）。缺失或空白时不加 part ——
 * 保持「无 reasoning ⇒ 无思考块」这一条路径。
 */
export function mergeHistoryReasoning(
    parts: MessagePart[],
    reasoning?: string | null,
): MessagePart[] {
    if (!reasoning?.trim()) return parts;
    return [{ type: "reasoning", content: reasoning }, ...parts];
}

export interface HistoryToolCall {
    id: string;
    name: string;
    arguments: string;
    status: ToolCall["status"];
    startedAt?: string;
    completedAt?: string;
    result?: string;
    /** Bounded projection was truncated (durable snapshot flag). */
    resultTruncated?: boolean;
    /** Full UTF-8 byte size before truncation. */
    resultBytes?: number;
    truncated?: boolean;
    /**
     * CP refusal code persisted with the bounded snapshot. Refusals are judged by this field,
     * not by `status` — the durable status of a non-CP tool error can still be `completed`.
     */
    refusalCode?: string;
    /** Navigation metadata persisted with the bounded result snapshot. */
    entityRefs?: WireToolEntityRef[];
}

/**
 * 历史消息的持久化 toolCalls 与 jobSummary 按 toolCallId 合并。
 * 事件快照提供 name/arguments/时间，jobSummary 提供 jobId/workspaceId 与权威 job 状态；
 * 没有事件快照的行只走 jobSummary。
 */
export function mergeHistoryToolCalls(
    toolCalls?: HistoryToolCall[] | null,
    summaries?: JobSummary[] | null,
): ToolCall[] | undefined {
    const jobCards = summaries?.length ? jobSummariesToToolCalls(summaries) : [];
    if (!toolCalls?.length) return jobCards.length ? jobCards : undefined;
    const jobsById = new Map(jobCards.map((card) => [card.id, card]));
    const merged: ToolCall[] = [];
    for (const call of toolCalls) {
        const job = jobsById.get(call.id),
            entityRefs = normalizeToolEntityRefs(call.entityRefs),
            normalized = {
                ...call,
                ...(entityRefs.length ? { entityRefs } : { entityRefs: undefined }),
            };
        if (!job) {
            merged.push(normalized);
            continue;
        }
        jobsById.delete(call.id);
        merged.push({
            ...normalized,
            status: job.status,
            startedAt: call.startedAt ?? job.startedAt,
            completedAt: call.completedAt ?? job.completedAt,
            jobSummary: job.jobSummary,
        });
    }
    merged.push(...jobsById.values());
    return merged;
}

export function jobSummariesToToolCalls(summaries: JobSummary[]): ToolCall[] {
    return summaries.map((job) => ({
        id: job.toolCallId ?? job.jobId,
        name: job.toolName ?? "background_job",
        arguments: "",
        status: jobStatusToToolStatus(job.status),
        startedAt: job.startedAt ?? undefined,
        completedAt: job.endedAt ?? undefined,
        jobSummary: job,
    }));
}
