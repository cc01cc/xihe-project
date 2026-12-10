import { describe, expect, it } from "vitest";
import type { ToolCall } from "../../../../types";
import {
    groupStatusCounts,
    groupToolCallProcess,
    toolCallStepNumbers,
} from "../components/toolCallProcess";

function call(overrides: Partial<ToolCall>): ToolCall {
    return {
        id: "tc-1",
        name: "read_file",
        arguments: "{}",
        status: "completed",
        ...overrides,
    };
}

describe("toolCallProcess", () => {
    it("groups only consecutive calls whose execution windows overlap", () => {
        const first = call({
            id: "a",
            startedAt: "2026-12-10T01:00:00.000Z",
            completedAt: "2026-12-10T01:00:05.000Z",
        });
        const second = call({
            id: "b",
            startedAt: "2026-12-10T01:00:02.000Z",
            completedAt: "2026-12-10T01:00:04.000Z",
        });
        const third = call({
            id: "c",
            startedAt: "2026-12-10T01:00:06.000Z",
            completedAt: "2026-12-10T01:00:07.000Z",
        });

        const groups = groupToolCallProcess([first, second, third]);

        expect(groups.map((group) => group.calls.map((item) => item.id))).toEqual([
            ["a", "b"],
            ["c"],
        ]);
        expect(groups[0]?.parallel).toBe(true);
        expect(groups[1]?.parallel).toBe(false);
    });

    it("numbers steps by tool_call arrival order, not completion order", () => {
        const steps = toolCallStepNumbers([
            call({ id: "slow", startedAt: "2026-12-10T01:00:00.000Z" }),
            call({
                id: "fast",
                startedAt: "2026-12-10T01:00:01.000Z",
                completedAt: "2026-12-10T01:00:02.000Z",
            }),
        ]);

        expect(steps.get("slow")).toBe(1);
        expect(steps.get("fast")).toBe(2);
    });

    it("counts running, waiting and failed calls for the parallel header", () => {
        expect(
            groupStatusCounts([
                call({ id: "a", status: "running" }),
                call({ id: "b", status: "pending" }),
                call({ id: "c", status: "failed" }),
                call({ id: "d", status: "completed" }),
            ]),
        ).toEqual({ running: 1, failed: 1, waiting: 1 });
    });
});
