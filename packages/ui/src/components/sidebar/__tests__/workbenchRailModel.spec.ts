import { describe, expect, it } from "vitest";
import type { PendingApprovalSummary, Session } from "../../../types";
import {
    compactBadgeCount,
    pendingCountForWorkspace,
    railInitials,
    recentRailSessions,
} from "../workbenchRailModel";

function session(id: string, updatedAt: string, title = id): Session {
    return {
        id,
        title,
        createdAt: updatedAt,
        updatedAt,
        workspaceId: "ws-1",
    };
}

describe("workbenchRailModel", () => {
    it("keeps the active session first, then sorts by updatedAt with stable ties", () => {
        const rows = [
            session("old", "2026-12-01T10:00:00Z"),
            session("tie-a", "2026-12-02T10:00:00Z"),
            session("active", "2026-11-01T10:00:00Z"),
            session("tie-b", "2026-12-02T10:00:00Z"),
        ];

        const projected = recentRailSessions(rows, 3, "active");

        expect(projected.visible.map((item) => item.id)).toEqual(["active", "tie-a", "tie-b"]);
        expect(projected.hiddenCount).toBe(1);
    });

    it("handles zero limits without changing the source array", () => {
        const rows = [session("one", "2026-12-01T10:00:00Z")];

        expect(recentRailSessions(rows, 0)).toEqual({ visible: [], hiddenCount: 1 });
        expect(rows.map((item) => item.id)).toEqual(["one"]);
    });

    it("produces CJK and Latin initials without a locale-specific branch in the component", () => {
        expect(railInitials("产品沟通")).toBe("产品");
        expect(railInitials("UI interaction probe")).toBe("UI");
        expect(railInitials("Release")).toBe("RE");
        expect(railInitials("", "?")).toBe("?");
    });

    it("aggregates pending approvals by workspace and compacts counts", () => {
        const summaries: PendingApprovalSummary[] = [
            {
                sessionId: "s1",
                workspaceId: "ws-1",
                count: 2,
                oldestRequestedAt: "2026-12-02T10:00:00Z",
            },
            {
                sessionId: "s2",
                workspaceId: "ws-1",
                count: 8,
                oldestRequestedAt: "2026-12-02T10:01:00Z",
            },
            {
                sessionId: "s3",
                workspaceId: "ws-2",
                count: 1,
                oldestRequestedAt: "2026-12-02T10:02:00Z",
            },
        ];

        expect(pendingCountForWorkspace(summaries, "ws-1")).toBe(10);
        expect(compactBadgeCount(10)).toBe("9+");
        expect(compactBadgeCount(3)).toBe("3");
        expect(compactBadgeCount(0)).toBe("");
    });
});
