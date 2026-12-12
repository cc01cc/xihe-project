/**
 * SSE 传输层契约类型。
 *
 * 这里只有类型、没有运行时代码 ⇒ 组件 props、store、spec 可以只引用本文件，
 * 不必牵动 30KB+ 的运行时实现。
 */

export interface SSECallbacks {
    /** Connection open/reopen is a recovery signal; callers must refetch durable state. */
    onOpen?: () => void;
    /** Event payload is only a refresh hint; do not use it as durable session state. */
    onDerivedStateChanged?: () => void;
    onStart?: (runId?: string) => void;
    onToken?: (token: string, hint?: "reasoning" | "text", runId?: string) => void;
    onToolCall?: (name: string, args: Record<string, unknown>) => void;
    onToolResult?: (data: Record<string, unknown>) => void;
    onApprovalRequest?: (data: Record<string, unknown>) => void;
    /** 另一页已决定这张审批（本页刚撤掉卡）时回调，用来提示「已在其他窗口处理」。 */
    onApprovalResolved?: (data: Record<string, unknown>) => void;
    onStatus?: (status: string) => void;
    /** The session participant CP attributed this event to. */
    onParticipant?: (participantId: string | null) => void;
    onContextSourcesChanged?: (data: { sourceKey?: string; status?: string }) => void;
    /** Overflow compacted and one retry was dispatched. */
    onContextOverflowRetry?: (data: {
        runId?: string;
        requestId?: string;
        message?: string;
    }) => void;
    /** Auto-compaction circuit opened or closed. */
    onContextCompactionCircuit?: (data: { state?: string; reason?: string }) => void;
    /** Run-terminal usage snapshot (cost-mapped by CP, once per run). */
    onUsage?: (data: Record<string, unknown>) => void;
    onError?: (error: SSEErrorPayload) => void;
    onDone?: (outcome?: string, runId?: string, truncation?: AgentContextTruncation) => void;
}

/** Agent `done` 载荷里的入站截断标记（wire JSON，CP 原样透传）。 */
export interface AgentContextTruncation {
    droppedMessages: number;
    droppedBytes?: number;
    keptMessages: number;
    keptBytes?: number;
    limitMessages?: number;
    limitBytes?: number;
    strategy?: string;
}

export interface SSEErrorPayload {
    code: string;
    detail: string;
    /** 429 `RESOURCE_EXHAUSTED` 的等待秒数与资源种类（用于本地化提示）。 */
    retryAfterSeconds?: number;
    resourceKind?: string;
    requestId?: string;
    runId?: string;
    provider?: string;
    model?: string;
    retryable?: boolean;
    outcome?: string;
}

export interface SendMessageOptions {
    content: string;
    branchId: string;
    attachments?: string[];
    model?: string;
    sessionId?: string;
    /** 以某个参与者身份发言。仅 `capabilities.speakAs` 为真时才应由 UI 传入。 */
    asParticipantId?: string;
    /** composer 的 cc 旁听名单（participantId UUID 数组）。 */
    cc?: string[];
    /** TO 目标集合（AGENT participantId）；每个目标各自起 run。 */
    toParticipantIds?: string[];
    provider?: string;
    idempotencyKey?: string;
}
