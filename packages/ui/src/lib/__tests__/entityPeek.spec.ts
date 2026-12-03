import { describe, expect, it } from "vitest";

import {
    ENTITY_PEEK_KIND_ORDER,
    entityPeekFallback,
    entityPeekProjection,
    entityPeekSupports,
    focusQueryState,
} from "../entityPeek";
import type { EntityPeekProjection } from "../entityPeek";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK = "22222222-2222-4222-8222-222222222222";

function projection(overrides: Partial<EntityPeekProjection> = {}): EntityPeekProjection {
    return {
        kind: "task",
        id: TASK,
        workspaceId: WORKSPACE,
        title: "Ship it",
        ...overrides,
    };
}

describe("entityPeek", () => {
    it("supports the shared entity kinds and rejects unknown kinds", () => {
        expect(ENTITY_PEEK_KIND_ORDER).toEqual([
            "task",
            "decision",
            "session",
            "calendar",
            "announcement",
        ]);
        expect(entityPeekSupports("unknown")).toBe(false);
        expect(entityPeekSupports("task")).toBe(true);
    });

    it("does not show a projection that names another entity", () => {
        expect(entityPeekProjection({ kind: "task", id: TASK }, projection())).toEqual(
            projection(),
        );
        expect(
            entityPeekProjection({ kind: "task", id: TASK }, projection({ kind: "decision" })),
        ).toBeNull();
        expect(entityPeekProjection({ kind: "task", id: "other" }, projection())).toBeNull();
    });

    it("returns a stable fallback without inventing backend data", () => {
        expect(entityPeekFallback({ kind: "decision", id: "d-1", workspaceId: WORKSPACE })).toEqual(
            {
                kind: "decision",
                id: "d-1",
                workspaceId: WORKSPACE,
                title: "decision:d-1",
                subtitle: null,
                status: null,
                summary: null,
                timeLabel: null,
                participants: [],
                refs: [],
            },
        );
    });

    it("produces a once-only key scoped to the owning page kind", () => {
        expect(focusQueryState({ kind: "task", id: TASK }, "task")).toEqual({
            key: `task:${TASK}`,
            kind: "task",
            id: TASK,
        });
        expect(focusQueryState({ kind: "decision", id: TASK }, "task")).toBeNull();
    });
});
