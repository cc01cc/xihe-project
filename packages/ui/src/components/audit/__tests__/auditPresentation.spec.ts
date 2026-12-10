import { describe, expect, it } from "vitest";
import { ApiError } from "../../../composables/api";
import { auditLoadState, isAuditDenied, isAuditFailure, countByType } from "../auditPresentation";
import type { AuditEntry } from "../../../types";

function entry(type: AuditEntry["type"], id: string): AuditEntry {
    return { type, id, status: "succeeded" };
}

describe("auditPresentation — 三类状态必须可区分", () => {
    it("空列表是 empty，不是 denied", () => {
        expect(auditLoadState({ loading: false, error: null, entryCount: 0 })).toBe("empty");
    });

    it("403 / FORBIDDEN 是 denied", () => {
        const denied = new ApiError({
            status: 403,
            code: "FORBIDDEN",
            detail: "denied",
            requestId: "t",
        });
        expect(isAuditDenied(denied)).toBe(true);
        expect(auditLoadState({ loading: false, error: denied, entryCount: 0 })).toBe("denied");
    });

    it("其他异常是 failed，不是 denied，也不是 empty", () => {
        const failed = new ApiError({
            status: 503,
            code: "AUDIT_UNAVAILABLE",
            detail: "unavailable",
            requestId: "t",
        });
        expect(isAuditDenied(failed)).toBe(false);
        expect(auditLoadState({ loading: false, error: failed, entryCount: 0 })).toBe("failed");
        expect(auditLoadState({ loading: false, error: new Error("network"), entryCount: 0 })).toBe(
            "failed",
        );
    });

    it("加载中优先于错误与空列表", () => {
        expect(auditLoadState({ loading: true, error: null, entryCount: 0 })).toBe("loading");
    });

    it("countByType 只数实际记录，不把空集合伪装成有数据", () => {
        const counts = countByType([
            entry("chat_run", "r1"),
            entry("chat_run", "r2"),
            entry("mcp_invocation", "m1"),
            entry("approval", "a1"),
        ]);
        expect(counts).toEqual({
            chat_run: 2,
            workspace_job: 0,
            mcp_invocation: 1,
            approval: 1,
            tool_bridge: 0,
        });
    });

    it("isAuditFailure 把错误码与失败/中止状态都算失败", () => {
        expect(isAuditFailure(entry("chat_run", "r1"))).toBe(false);
        expect(isAuditFailure({ type: "chat_run", id: "r2", status: "failed" })).toBe(true);
        expect(isAuditFailure({ type: "chat_run", id: "r3", status: "cancelled" })).toBe(true);
        expect(
            isAuditFailure({
                type: "mcp_invocation",
                id: "m1",
                status: "succeeded",
                errorCode: "TOOL_TIMEOUT",
            }),
        ).toBe(true);
    });
});
