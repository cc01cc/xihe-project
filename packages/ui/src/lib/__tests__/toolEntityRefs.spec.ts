import { describe, expect, it } from "vitest";

import {
    normalizeToolEntityRefs,
    resolveToolCallEntityRefs,
    toolCallEntityRefViews,
} from "../toolEntityRefs";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const SESSION = "44444444-4444-4444-8444-444444444444";
const RUN = "55555555-5555-4555-8555-555555555555";

describe("toolEntityRefs", () => {
    it("deduplicates, caps at 20 and orders known kinds by display rank", () => {
        const refs = normalizeToolEntityRefs([
            { kind: "run", id: RUN, label: "Run" },
            { kind: "task", id: "task-1", workspaceId: WORKSPACE, label: "Task" },
            { kind: "task", id: "task-1", workspaceId: WORKSPACE, label: "duplicate" },
            ...Array.from({ length: 25 }, (_, index) => ({
                kind: "session",
                id: `session-${index}`,
                label: `Session ${index}`,
            })),
        ]);

        expect(refs).toHaveLength(20);
        expect(refs.slice(0, 3).map((ref) => ref.kind)).toEqual(["task", "session", "session"]);
        expect(refs.at(-1)?.kind).toBe("run");
    });

    it("drops malformed ids and unsafe labels without failing the result", () => {
        const refs = normalizeToolEntityRefs([
            { kind: "task", id: "../../etc/passwd", workspaceId: WORKSPACE },
            { kind: "task", id: "task-1", workspaceId: "/tmp/not-a-workspace" },
            {
                kind: "decision",
                id: "decision-1",
                workspaceId: WORKSPACE,
                label: "https://attacker.invalid/secret",
            },
            { kind: "calendar", id: "event-1", label: "Release review" },
            null,
            "not-a-ref",
        ]);

        expect(refs).toEqual([
            { kind: "task", id: "task-1" },
            { kind: "decision", id: "decision-1", workspaceId: WORKSPACE },
            { kind: "calendar", id: "event-1", label: "Release review" },
        ]);
    });

    it("keeps unknown kinds for the plain-text fallback", () => {
        const refs = normalizeToolEntityRefs([
            { kind: "workflow", id: "workflow-1", label: "Workflow" },
        ]);
        expect(refs).toEqual([{ kind: "workflow", id: "workflow-1", label: "Workflow" }]);
        expect(toolCallEntityRefViews({ entityRefs: refs })).toMatchObject([
            { kind: "workflow", label: "Workflow", refValue: null },
        ]);
    });

    it("prefers live refs and falls back to the JSON result on refresh", () => {
        const direct = [{ kind: "session", id: SESSION, label: "Live" }];
        expect(
            resolveToolCallEntityRefs({
                entityRefs: direct,
                result: JSON.stringify({ entityRefs: [{ kind: "task", id: "task-9" }] }),
            }),
        ).toEqual(direct);

        expect(
            resolveToolCallEntityRefs({
                result: JSON.stringify({
                    entityRefs: [{ kind: "session", id: SESSION, label: "Snapshot" }],
                }),
            }),
        ).toEqual([{ kind: "session", id: SESSION, label: "Snapshot" }]);
    });

    it("only exposes a link when the shared entity route is complete", () => {
        const views = toolCallEntityRefViews(
            {
                entityRefs: [
                    { kind: "task", id: "task-no-workspace", label: "Task" },
                    { kind: "run", id: RUN, label: "Run" },
                    { kind: "session", id: SESSION, workspaceId: WORKSPACE, label: "Session" },
                ],
            },
            SESSION,
        );

        expect(views[0]?.refValue).toBeNull();
        expect(views[1]?.refValue).toMatchObject({ kind: "session", id: SESSION });
        expect(views[2]?.refValue).toMatchObject({ kind: "run", sessionId: SESSION });
    });
});
