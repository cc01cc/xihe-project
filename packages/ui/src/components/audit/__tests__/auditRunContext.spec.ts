import { describe, expect, it } from "vitest";
import type { Message } from "../../../types";
import type { SessionParticipantView } from "../../../types/participant";
import { buildAuditRunContexts } from "../auditRunContext";

function participant(
    participantId: string,
    displayName: string,
    principalKind: SessionParticipantView["principalKind"] = "AGENT",
): SessionParticipantView {
    return {
        participantId,
        principalKind,
        principalId: `${participantId}-principal`,
        displayName,
        role: "MEMBER",
        orderIndex: 10,
        wakePolicy: "ALL_MESSAGES",
        respondPolicy: "ALWAYS",
    };
}

function message(overrides: Partial<Message>): Message {
    return {
        id: "m1",
        sessionId: "session-1",
        role: "assistant",
        content: "",
        timestamp: "2026-12-10T12:00:00.000Z",
        ...overrides,
    };
}

describe("buildAuditRunContexts", () => {
    it("归并 assistant actor 与 user delivery 的 TO/CC 显示名", () => {
        const roster = [
            participant("p-atlas", "Atlas"),
            participant("p-lead", "Lead"),
            participant("p-worker", "WorkerA"),
            participant("p-cc", "Observer"),
        ];
        const contexts = buildAuditRunContexts(
            [
                message({
                    id: "u1",
                    role: "user",
                    runId: "run-1",
                    delivery: { to: ["p-lead", "p-worker"], cc: ["p-cc"] },
                }),
                message({ id: "a1", runId: "run-1", participantId: "p-atlas" }),
            ],
            roster,
        );

        expect(contexts.get("run-1")).toEqual({
            hasMessages: true,
            actorName: "Atlas",
            to: ["Lead", "WorkerA"],
            cc: ["Observer"],
        });
    });

    it("assistant actor 优先于 user 的 participantId", () => {
        const roster = [participant("p-human", "Owner", "HUMAN"), participant("p-atlas", "Atlas")];
        const contexts = buildAuditRunContexts(
            [
                message({ id: "u1", role: "user", runId: "run-1", participantId: "p-human" }),
                message({ id: "a1", runId: "run-1", participantId: "p-atlas" }),
            ],
            roster,
        );

        expect(contexts.get("run-1")?.actorName).toBe("Atlas");
    });

    it("空 delivery 不伪造接收人，空消息保持 hasMessages=false", () => {
        const contexts = buildAuditRunContexts(
            [message({ id: "u1", role: "user", runId: "run-2" })],
            [],
        );

        expect(contexts.get("run-2")).toEqual({ hasMessages: true, to: [], cc: [] });
        expect(contexts.get("run-missing")).toBeUndefined();
    });
});
