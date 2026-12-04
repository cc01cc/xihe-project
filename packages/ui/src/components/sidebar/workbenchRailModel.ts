import type { PendingApprovalSummary, Session } from "../../types";

export const WORKBENCH_RAIL_SESSION_LIMIT = 4;

function populated(value: string | null | undefined): string {
    return (value ?? "").trim();
}

/**
 * Project the rail's visible session set.
 *
 * The active session is pinned first so a long workspace cannot hide the page the
 * user is already looking at. Remaining rows stay in the server's recency order.
 */
export function recentRailSessions(
    sessions: readonly Session[],
    limit = WORKBENCH_RAIL_SESSION_LIMIT,
    pinnedSessionId: string | null = null,
): { visible: Session[]; hiddenCount: number } {
    const stableIndex = new Map(sessions.map((session, index) => [session.id, index]));
    const sorted = [...sessions].sort((left, right) => {
        if (left.id === pinnedSessionId) return -1;
        if (right.id === pinnedSessionId) return 1;
        const byUpdated = populated(right.updatedAt).localeCompare(populated(left.updatedAt));
        if (byUpdated !== 0) return byUpdated;
        return (stableIndex.get(left.id) ?? 0) - (stableIndex.get(right.id) ?? 0);
    });
    const cappedLimit = Math.max(0, limit);
    return {
        visible: sorted.slice(0, cappedLimit),
        hiddenCount: Math.max(0, sorted.length - cappedLimit),
    };
}

const CJK = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u;

/** Two-character avatar initials; CJK keeps two glyphs and Latin keeps two word initials. */
export function railInitials(value: string | null | undefined, fallback = "?"): string {
    const text = populated(value);
    if (!text) return fallback;
    if (CJK.test(text[0] ?? "")) return Array.from(text).slice(0, 2).join("");
    const words = text.split(/\s+/u).filter(Boolean);
    if (words.length >= 2) {
        return `${Array.from(words[0]!)[0] ?? ""}${Array.from(words[1]!)[0] ?? ""}`.toUpperCase();
    }
    return Array.from(words[0] ?? text)
        .slice(0, 2)
        .join("")
        .toUpperCase();
}

export function pendingCountForWorkspace(
    summaries: readonly PendingApprovalSummary[],
    workspaceId: string,
): number {
    return summaries.reduce(
        (total, summary) =>
            summary.workspaceId === workspaceId ? total + Math.max(0, summary.count) : total,
        0,
    );
}

export function compactBadgeCount(count: number): string {
    if (count <= 0) return "";
    return count > 9 ? "9+" : String(count);
}
