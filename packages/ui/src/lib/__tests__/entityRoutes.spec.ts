import { describe, expect, it } from "vitest";

import { entityRoute, focusIdFor, parseFocusTarget } from "../entityRoutes";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK = "22222222-2222-4222-8222-222222222222";
const DECISION = "33333333-3333-4333-8333-333333333333";
const SESSION = "44444444-4444-4444-8444-444444444444";
const RUN = "55555555-5555-4555-8555-555555555555";

describe("entityRoutes", () => {
    it("derives task and decision routes with the shared focus contract", () => {
        expect(entityRoute({ kind: "task", id: TASK, workspaceId: WORKSPACE })).toBe(
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
        );
        expect(entityRoute({ kind: "decision", id: DECISION, workspaceId: WORKSPACE })).toBe(
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
        );
    });

    it("derives calendar and announcement routes without CP-side hrefs", () => {
        expect(entityRoute({ kind: "calendar", id: "event-1", workspaceId: WORKSPACE })).toBe(
            `/calendar?workspaceId=${WORKSPACE}&focus=calendar%3Aevent-1`,
        );
        expect(entityRoute({ kind: "announcement", id: "note-1" })).toBe(
            `/notifications?section=announcements&focus=announcement%3Anote-1`,
        );
    });

    it("addresses sessions and runs through their parent session page", () => {
        expect(entityRoute({ kind: "session", id: SESSION, workspaceId: WORKSPACE })).toBe(
            `/workbench/${WORKSPACE}/session/${SESSION}?focus=session:${SESSION}`,
        );
        expect(
            entityRoute({
                kind: "run",
                id: RUN,
                sessionId: SESSION,
                workspaceId: WORKSPACE,
            }),
        ).toBe(`/workbench/${WORKSPACE}/session/${SESSION}?focus=run:${RUN}`);
    });

    it("returns null for refs that cannot be addressed", () => {
        expect(entityRoute({ kind: "task", id: TASK })).toBeNull();
        expect(entityRoute({ kind: "decision", id: "", workspaceId: WORKSPACE })).toBeNull();
        expect(entityRoute({ kind: "run", id: RUN, workspaceId: WORKSPACE })).toBeNull();
    });
});

describe("parseFocusTarget", () => {
    it("parses the shared focus format", () => {
        expect(parseFocusTarget({ focus: "task:task-1" })).toEqual({
            kind: "task",
            id: "task-1",
        });
        expect(parseFocusTarget({ focus: `run:${RUN}` })).toEqual({
            kind: "run",
            id: RUN,
        });
    });

    it("accepts the dedicated id parameters at this entry point", () => {
        expect(parseFocusTarget({ decisionId: "decision-1" })).toEqual({
            kind: "decision",
            id: "decision-1",
        });
        expect(parseFocusTarget({ announcementId: "announcement-1" })).toEqual({
            kind: "announcement",
            id: "announcement-1",
        });
    });

    it("filters focus ids by page kind", () => {
        expect(focusIdFor({ kind: "task", id: TASK }, "task")).toBe(TASK);
        expect(focusIdFor({ kind: "task", id: TASK }, "decision")).toBeNull();
    });
});
