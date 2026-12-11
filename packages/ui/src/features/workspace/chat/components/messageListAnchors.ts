import type { Message } from "../../../../types";
import type { DerivedRunAnchor } from "../derivedAnchors";

export interface RunHeaderModel {
    runId: string;
    status?: string | null;
    terminalOutcome?: string | null;
    createdAt?: string | null;
    terminalAt?: string | null;
    principalName?: string;
    collapsed: boolean;
    collapseTerminal: boolean;
}

export type MessageListRow =
    | { type: "date"; date: string; id: string; key: string }
    | { type: "anchor"; anchor: DerivedRunAnchor; key: string }
    | { type: "header"; header: RunHeaderModel; groupMessages: Message[]; key: string }
    | {
          type: "message";
          msg: Message;
          indented: boolean;
          retryOwnerId?: string;
          key: string;
      };

export function rowTimestamp(row: MessageListRow): number | null {
    const raw =
        row.type === "header"
            ? (row.header.createdAt ?? row.groupMessages[0]?.timestamp)
            : row.type === "message"
              ? row.msg.timestamp
              : null;
    if (!raw) return null;
    const value = Date.parse(raw);
    return Number.isFinite(value) ? value : null;
}

export function anchorInsertIndex(rows: readonly MessageListRow[], startedAt: number): number {
    const found = rows.findIndex((row) => {
        const timestamp = rowTimestamp(row);
        return timestamp !== null && timestamp > startedAt;
    });
    const index = found === -1 ? rows.length : found;
    const row = rows[index];
    if (!row || row.type !== "message" || !row.indented) return index;
    // task-2277: a run that resumed non-contiguously renders one header and several
    // segments. Walking "all following indented messages" would swallow anchors past
    // that segment's end and past an unrelated run's header. Stop at the run boundary.
    const runId = row.msg.runId;
    let cursor = index;
    while (cursor < rows.length) {
        const candidate = rows[cursor];
        if (!candidate) break;
        if (candidate.type === "date") {
            cursor += 1;
            continue;
        }
        if (
            candidate.type === "message" &&
            candidate.indented &&
            runId !== undefined &&
            candidate.msg.runId === runId
        ) {
            cursor += 1;
            continue;
        }
        break;
    }
    return cursor;
}

/** 把 anchor 合并进已排好的行列表；位置只由 startedAt 决定。 */
export function mergeAnchors(
    base: readonly MessageListRow[],
    anchors: readonly DerivedRunAnchor[],
    searching: boolean,
): MessageListRow[] {
    if (searching || anchors.length === 0) return [...base];
    const ordered = [...anchors].sort((left, right) => {
        const byTime = Date.parse(left.startedAt) - Date.parse(right.startedAt);
        return byTime === 0 ? left.key.localeCompare(right.key) : byTime;
    });
    const result = [...base];
    for (const anchor of ordered) {
        const startedAt = Date.parse(anchor.startedAt);
        const row: MessageListRow = { type: "anchor", anchor, key: `anchor-${anchor.key}` };
        if (!Number.isFinite(startedAt)) {
            result.push(row);
            continue;
        }
        result.splice(anchorInsertIndex(result, startedAt), 0, row);
    }
    return result;
}
