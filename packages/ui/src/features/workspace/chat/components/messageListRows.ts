import { formatDate } from "../../../../lib/dateFormat";
import { buildRunFailureView, type RunFailureView } from "../runFailureView";
import type { Message, SessionRunSummary } from "../../../../types";
import type { DerivedRunAnchor } from "../derivedAnchors";
import {
    rowTimestamp,
    type MessageListRow as Row,
    type RunHeaderModel,
} from "./messageListAnchors";

export type MessageListEntry =
    | { type: "message"; msg: Message }
    | { type: "date"; date: string; id: string };

/** 搜索态按正文过滤；无查询时原样返回（保持引用相等，避免多余的 rows 重算）。 */
export function filterMessagesByQuery(messages: Message[], query: string): Message[] {
    if (!query) return messages;
    const needle = query.toLowerCase();
    return messages.filter((msg) => msg.content.toLowerCase().includes(needle));
}

/** 日期分隔行：`""` 是**哨兵**，解析失败时不插分隔行（不是渲染占位符）。 */
export function dateEntriesFor(messages: readonly Message[]): MessageListEntry[] {
    const result: MessageListEntry[] = [];
    let lastDate = "";
    for (const msg of messages) {
        const date = formatDate(msg.timestamp, "");
        if (date && date !== lastDate) {
            result.push({ type: "date", date, id: `date-${date}` });
            lastDate = date;
        }
        result.push({ type: "message", msg });
    }
    return result;
}

function runStatusFor(
    summary: SessionRunSummary | undefined,
    groupMessages: readonly Message[],
): string | undefined {
    if (summary) return summary.status;
    return groupMessages.find((message) => message.runStatus)?.runStatus ?? undefined;
}

function runOutcomeFor(
    summary: SessionRunSummary | undefined,
    groupMessages: readonly Message[],
): string | undefined {
    if (summary?.terminalOutcome) return summary.terminalOutcome;
    return groupMessages.find((message) => message.terminalOutcome)?.terminalOutcome ?? undefined;
}

/** 多 run 时失败/取消默认折叠；单 run 保持原内容可见。 */
export function defaultCollapsedFor(
    summary: SessionRunSummary | undefined,
    groupMessages: readonly Message[],
    collapseTerminal: boolean,
): boolean {
    if (!collapseTerminal) return false;
    const status = runStatusFor(summary, groupMessages);
    if (status === "failed" || status === "cancelled") return true;
    const outcome = runOutcomeFor(summary, groupMessages);
    return outcome === "error" || outcome === "cancelled";
}

function retryMessageIdFor(groupMessages: readonly Message[]): string | undefined {
    for (let index = groupMessages.length - 1; index >= 0; index -= 1) {
        const message = groupMessages[index];
        if (
            message &&
            message.role === "assistant" &&
            message.terminalOutcome !== "ambiguous" &&
            message.error &&
            message.retryable
        ) {
            return message.id;
        }
    }
    return undefined;
}

/**
 * anchor 按 `startedAt` 落位时，如果命中缩进消息，要退到该 run 当前段的末尾，
 * 不能切开组头与它的消息。同一 run 只渲一个 header，非连续 run 的后段没有自己的 header；
 * 因此「组末尾」只在同 run 的连续消息处继续，遇到另一 run 的消息就停。
 */
function anchorInsertIndexFor(runRows: readonly Row[], startedAt: number): number {
    const found = runRows.findIndex((row) => {
        const timestamp = rowTimestamp(row);
        return timestamp !== null && timestamp > startedAt;
    });
    const index = found === -1 ? runRows.length : found;
    const row = runRows[index];
    if (!row || row.type !== "message" || !row.indented) return index;
    const runId = row.msg.runId;
    if (!runId) return index;
    let cursor = index;
    while (cursor < runRows.length) {
        const candidate = runRows[cursor];
        if (!candidate) break;
        if (candidate.type === "date") {
            cursor += 1;
            continue;
        }
        if (candidate.type === "message" && candidate.indented && candidate.msg.runId === runId) {
            cursor += 1;
            continue;
        }
        break;
    }
    return cursor;
}

export interface MessageRowsInput {
    entries: readonly MessageListEntry[];
    groupsById: ReadonlyMap<string, Message[]>;
    runsById: ReadonlyMap<string, SessionRunSummary>;
    collapsedOverrides: ReadonlyMap<string, boolean>;
    searchQuery: string;
    anchors: readonly DerivedRunAnchor[];
    principalNameOf: (groupMessages: Message[]) => string | undefined;
}

/** 把消息、run 组头、日期分隔与 anchor 排成一条按时间排序的渲染行序列。 */
export function buildMessageRows(input: MessageRowsInput): Row[] {
    const collapseTerminal = input.groupsById.size > 1;
    const result: Row[] = [];
    const emittedHeaders = new Set<string>();
    let currentDate = "";
    let displayedDate = "";

    const showCurrentDate = () => {
        if (!currentDate || currentDate === displayedDate) return;
        result.push({
            type: "date",
            date: currentDate,
            id: `date-${currentDate}`,
            key: `date-${currentDate}-${result.length}`,
        });
        displayedDate = currentDate;
    };

    for (const entry of input.entries) {
        if (entry.type === "date") {
            currentDate = entry.date;
            continue;
        }

        const runId = entry.msg.runId;
        const groupMessages = runId ? input.groupsById.get(runId) : undefined;
        let collapsed = false;
        if (runId && groupMessages) {
            const summary = input.runsById.get(runId);
            collapsed =
                input.collapsedOverrides.get(runId) ??
                defaultCollapsedFor(summary, groupMessages, collapseTerminal);
            if (!emittedHeaders.has(runId)) {
                showCurrentDate();
                const header: RunHeaderModel = {
                    runId,
                    status: runStatusFor(summary, groupMessages) ?? null,
                    terminalOutcome: runOutcomeFor(summary, groupMessages) ?? null,
                    createdAt: summary?.createdAt ?? null,
                    terminalAt: summary?.terminalAt ?? null,
                    principalName: input.principalNameOf(groupMessages),
                    collapsed,
                    collapseTerminal,
                };
                result.push({
                    type: "header",
                    header,
                    groupMessages,
                    key: `header-${runId}-${groupMessages[0]?.id ?? "empty"}`,
                });
                emittedHeaders.add(runId);
            }
        }
        if (collapsed) continue;

        showCurrentDate();
        result.push({
            type: "message",
            msg: entry.msg,
            indented: Boolean(runId),
            retryOwnerId: groupMessages ? retryMessageIdFor(groupMessages) : undefined,
            key: entry.msg.id,
        });
    }
    // anchor 与消息共用同一条时间线（不是末尾追加、不是独立区块）。
    if (input.searchQuery || input.anchors.length === 0) return result;
    const orderedAnchors = [...input.anchors].sort((left, right) => {
        const byTime = Date.parse(left.startedAt) - Date.parse(right.startedAt);
        return byTime === 0 ? left.key.localeCompare(right.key) : byTime;
    });
    const withAnchors = [...result];
    for (const anchor of orderedAnchors) {
        const startedAt = Date.parse(anchor.startedAt);
        const anchorRow: Row = { type: "anchor", anchor, key: `anchor-${anchor.key}` };
        if (!Number.isFinite(startedAt)) {
            withAnchors.push(anchorRow);
            continue;
        }
        withAnchors.splice(anchorInsertIndexFor(withAnchors, startedAt), 0, anchorRow);
    }
    return withAnchors;
}

export interface RunFailuresInput {
    groupsById: ReadonlyMap<string, Message[]>;
    runsById: ReadonlyMap<string, SessionRunSummary>;
    t: (key: string, named?: Record<string, unknown>) => string;
}

/** 折叠的失败 run 也需要一句可读原因；无原因数据时返回 null，不渲染空占位。 */
export function buildFailureByRunId(input: RunFailuresInput): Map<string, RunFailureView> {
    const failures = new Map<string, RunFailureView>();
    for (const [runId, groupMessages] of input.groupsById) {
        const summary = input.runsById.get(runId);
        const status = runStatusFor(summary, groupMessages);
        const outcome = runOutcomeFor(summary, groupMessages);
        let errorMessage: Message | undefined;
        for (let index = groupMessages.length - 1; index >= 0; index -= 1) {
            const candidate = groupMessages[index];
            if (candidate?.error || candidate?.errorCode) {
                errorMessage = candidate;
                break;
            }
        }
        const view = buildRunFailureView({
            status,
            outcome,
            code: errorMessage?.errorCode ?? summary?.errorCode ?? null,
            detail: errorMessage?.error ?? null,
            t: input.t,
        });
        if (view) failures.set(runId, view);
    }
    return failures;
}
