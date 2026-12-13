// 兼容既有引用路径：spec 与组件一直从 "../stores/chat" 取这些常量与类型。

export const XIHE_STORAGE_KEYS = ["xihe-token", "xihe-user", "xihe-workspace"] as const;

// Recovery banner states: `resumed` (run still alive server-side, approvals replayable),
// `cancelled` (terminal, nothing running), `retry` (lease expired or status unknown),
// `failed` (terminal with a guard-caused errorCode; the message carries the reason and the
// takeover hint). A `succeeded` run sets no banner.
export type RunRecoveryState = "resumed" | "cancelled" | "retry" | "failed";

export interface RunRecovery {
    state: RunRecoveryState;
    runId: string;
    message: string;
}

/** CP parked the run (202 queued); parked is not "thinking". */
export interface RunQueuedInfo {
    runId?: string;
    /** CP `ChatRunResponse.reason` (only `agent_down` today); absent = unknown. */
    reason?: string;
}
