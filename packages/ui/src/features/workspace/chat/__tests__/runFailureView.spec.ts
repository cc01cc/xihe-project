import { describe, expect, it } from "vitest";
import { buildRunFailureView } from "../runFailureView";

const t = (key: string) => {
    const copy: Record<string, string> = {
        "chat.streamAmbiguous": "对话流中断，本次结果不确定；可重试或新建会话。",
        "chat.streamErrorGeneric": "本次运行未能完成，请重试",
    };
    return copy[key] ?? key;
};

describe("buildRunFailureView", () => {
    it("gives an ambiguous run without an error code a readable reason", () => {
        expect(buildRunFailureView({ status: "ambiguous", t })).toEqual({
            reason: "对话流中断，本次结果不确定；可重试或新建会话。",
            code: null,
            detail: null,
        });
    });

    it("keeps the platform code in details for an ambiguous run with a code", () => {
        const view = buildRunFailureView({
            status: "ambiguous",
            outcome: "error",
            code: "AGENT_STREAM_FAILED",
            detail: "stream closed before done",
            t,
        });
        expect(view?.reason).toBe("对话流中断，请重试");
        expect(view?.code).toBe("AGENT_STREAM_FAILED");
        expect(view?.detail).toBe("stream closed before done");
    });

    it("does not invent a reason for a successful run", () => {
        expect(buildRunFailureView({ status: "succeeded", t })).toBeNull();
        expect(buildRunFailureView({ status: "failed", t })).toBeNull();
    });
});
