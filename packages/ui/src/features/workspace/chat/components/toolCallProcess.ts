import type { ToolCall } from "../../../../types";

export interface ToolCallProcessGroup {
    calls: ToolCall[];
    parallel: boolean;
}

function startMs(call: ToolCall): number | null {
    if (!call.startedAt) return null;
    const parsed = Date.parse(call.startedAt);
    return Number.isFinite(parsed) ? parsed : null;
}

function endMs(call: ToolCall): number {
    if (call.completedAt) {
        const parsed = Date.parse(call.completedAt);
        if (Number.isFinite(parsed)) return parsed;
    }
    return call.status === "running" || call.status === "pending"
        ? Number.POSITIVE_INFINITY
        : (startMs(call) ?? Number.NEGATIVE_INFINITY);
}

/**
 * Consecutive calls with overlapping execution windows form one visual group.
 * The caller's array order is preserved: it is tool_call arrival order, while
 * completedAt only decides whether the next call overlaps.
 */
export function groupToolCallProcess(calls: ToolCall[]): ToolCallProcessGroup[] {
    const groups: ToolCallProcessGroup[] = [];
    let current: ToolCall[] = [];
    let windowEnd = Number.NEGATIVE_INFINITY;

    const flush = (): void => {
        if (current.length === 0) return;
        groups.push({ calls: current, parallel: current.length > 1 });
        current = [];
        windowEnd = Number.NEGATIVE_INFINITY;
    };

    for (const call of calls) {
        const start = startMs(call);
        if (start === null) {
            flush();
            current = [call];
            windowEnd = endMs(call);
            continue;
        }
        if (current.length > 0 && start <= windowEnd) {
            current.push(call);
            windowEnd = Math.max(windowEnd, endMs(call));
            continue;
        }
        flush();
        current = [call];
        windowEnd = endMs(call);
    }
    flush();
    return groups;
}

export function toolCallStepNumbers(calls: ToolCall[]): Map<string, number> {
    return new Map(calls.map((call, index) => [call.id, index + 1]));
}

export function groupStatusCounts(calls: ToolCall[]): {
    running: number;
    failed: number;
    waiting: number;
} {
    return calls.reduce(
        (counts, call) => {
            if (call.status === "running") counts.running += 1;
            if (call.status === "failed") counts.failed += 1;
            if (call.status === "pending") counts.waiting += 1;
            return counts;
        },
        { running: 0, failed: 0, waiting: 0 },
    );
}
