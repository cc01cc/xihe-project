import { describe, expect, it } from "vitest";
import { parseHumanSubjectSummary } from "../subjectSummary";

const WORKSPACE_ID = "20000000-0000-4000-8000-000000000001";
const MEMBER_ID = "10000000-0000-4000-8000-000000000001";
const READABLE_ID = "30000000-0000-4000-8000-000000000001";
const HIDDEN_ID = "30000000-0000-4000-8000-000000000002";

function summary() {
    return {
        workspaceId: WORKSPACE_ID,
        subjectUserId: MEMBER_ID,
        sessions: {
            counts: { all: 2, owned: 1, participant: 1 },
            sessions: [
                {
                    id: READABLE_ID,
                    title: "readable subject session",
                    readable: true,
                    archived: false,
                    role: "OWNER",
                    kind: "standard",
                    spawnedFromSessionId: null,
                    spawnedAt: null,
                    createdAt: "2026-12-08T10:00:00Z",
                    updatedAt: "2026-12-08T10:00:00Z",
                },
                {
                    id: HIDDEN_ID,
                    title: "secret title",
                    readable: false,
                    archived: false,
                    role: "MEMBER",
                    kind: "spawn",
                    spawnedFromSessionId: null,
                    spawnedAt: null,
                    createdAt: "2026-12-08T09:00:00Z",
                    updatedAt: "2026-12-08T09:00:00Z",
                },
            ],
            truncated: false,
            limit: 500,
        },
        approvals: { all: 3, pending: 1, approved: 2, rejected: 0, expired: 0 },
        tasks: { all: 4, pending: 2, inProgress: 1, completed: 1 },
        decisions: { all: 5, allow: 3, deny: 1, defer: 1 },
    };
}

describe("parseHumanSubjectSummary（task-1888）", () => {
    it("accepts the nested sessions page used by CP", () => {
        const parsed = parseHumanSubjectSummary(summary());

        expect(parsed.sessions.counts).toEqual({ all: 2, owned: 1, participant: 1 });
        expect(parsed.sessions.sessions.map((row) => row.id)).toEqual([READABLE_ID, HIDDEN_ID]);
        expect(parsed.sessions.truncated).toBe(false);
        expect(parsed.sessions.limit).toBe(500);
    });

    it("accepts an empty nested cohort without fabricating rows", () => {
        const raw = summary();
        raw.sessions.counts = { all: 0, owned: 0, participant: 0 };
        raw.sessions.sessions = [];

        const parsed = parseHumanSubjectSummary(raw);

        expect(parsed.sessions.counts.all).toBe(0);
        expect(parsed.sessions.sessions).toEqual([]);
    });

    it("forces an unreadable row title to null even when the wire carries one", () => {
        const parsed = parseHumanSubjectSummary(summary());

        expect(parsed.sessions.sessions[1]).toMatchObject({
            id: HIDDEN_ID,
            readable: false,
            title: null,
        });
    });

    it("rejects the retired flat wire", () => {
        const nested = summary();
        const flat = {
            workspaceId: nested.workspaceId,
            subjectUserId: nested.subjectUserId,
            sessionCounts: nested.sessions.counts,
            sessions: nested.sessions.sessions,
            truncated: nested.sessions.truncated,
            limit: nested.sessions.limit,
            approvals: nested.approvals,
            tasks: nested.tasks,
            decisions: nested.decisions,
        };

        expect(() => parseHumanSubjectSummary(flat)).toThrow("subject summary is malformed");
    });
});
