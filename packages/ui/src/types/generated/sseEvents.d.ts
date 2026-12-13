// GENERATED FILE — DO NOT EDIT DIRECTLY.
// Source: spec/protocol/event-stream.schema.json
// SSE event payload types shared with packages/agent/src/xihe_agent/interfaces/sse_events.py.

export interface TokenPayload {
    type?: "token";
    content: string;
    hint?: "text" | "reasoning" | null;
    run_id?: string | null;
    runId?: string | null;
    [extra: string]: unknown;
}

export interface ToolCallPayload {
    type?: "tool_call";
    tool: string;
    arguments?: Record<string, unknown>;
    toolCallId: string;
    origin?: string | null;
    run_id?: string | null;
    runId?: string | null;
    [extra: string]: unknown;
}

export interface ToolResultPayload {
    type?: "tool_result";
    tool: string;
    result?: string | Record<string, unknown> | unknown[] | number | boolean | null;
    toolCallId: string;
    origin?: string | null;
    status?: "completed" | "failed" | "refused" | null;
    refusalCode?: string | null;
    resultTruncated?: boolean | null;
    resultBytes?: number | null;
    run_id?: string | null;
    runId?: string | null;
    [extra: string]: unknown;
}

export interface ApprovalRequestPayload {
    type?: "approval_request";
    requestId: string;
    runId: string;
    sessionId: string;
    workspaceId?: string | null;
    tool: string;
    action?: string | null;
    details?: string | null;
    argumentsHash?: string | null;
    expiresAt?: string | number | number | null;
    state: string;
    origin?: string | null;
    replayed?: boolean;
    modeAtGrant?: string | null;
    [extra: string]: unknown;
}

export interface ApprovalDecidedPayload {
    type?: "approval_decided";
    approvalId: string;
    decision?: string | null;
    approved?: boolean | null;
    runId?: string | null;
    [extra: string]: unknown;
}

export interface DerivedStateChangedPayload {
    type?: "derived_state_changed";
    sessionId: string;
    runId: string;
    state: string;
    at: string;
    [extra: string]: unknown;
}

export interface StatusPayload {
    type?: "status";
    status: string;
    run_id?: string | null;
    runId?: string | null;
    [extra: string]: unknown;
}

export interface UsagePayload {
    type?: "usage";
    runId?: string | null;
    inputTokens?: number | null;
    outputTokens?: number | null;
    totalTokens?: number | null;
    cacheReadInputTokens?: number | null;
    source?: string | null;
    usage?: Record<string, unknown> | null;
    [extra: string]: unknown;
}

export interface LlmUsagePayload {
    type?: "llm_usage";
    inputTokens: number;
    outputTokens: number;
    totalTokens: number;
    cacheReadInputTokens?: number | null;
    source: "real" | "estimated" | "fallback";
    [extra: string]: unknown;
}

export interface TransportProgressPayload {
    type?: "transport_progress";
    stage: string;
    runId?: string | null;
    run_id?: string | null;
    attempt?: number | null;
    [extra: string]: unknown;
}

export interface TransportAttemptPayload {
    type?: "transport_attempt";
    runId?: string | null;
    run_id?: string | null;
    attempt?: number | null;
    outcome?: string | null;
    [extra: string]: unknown;
}

export interface ErrorPayload {
    type?: "error";
    code?: string | null;
    error?: string | null;
    detail?: string | null;
    details?: string | null;
    requestId?: string | null;
    runId?: string | null;
    run_id?: string | null;
    provider?: string | null;
    model?: string | null;
    retryable?: boolean | null;
    outcome?: string | null;
    [extra: string]: unknown;
}

export interface DonePayload {
    type?: "done";
    outcome?: string | null;
    runId?: string | null;
    run_id?: string | null;
    requestId?: string | null;
    errorCode?: string | null;
    synthetic?: boolean | null;
    agentContextTruncation?: Record<string, unknown> | null;
    [extra: string]: unknown;
}

export interface SseEventPayloadMap {
    token: TokenPayload;
    tool_call: ToolCallPayload;
    tool_result: ToolResultPayload;
    approval_request: ApprovalRequestPayload;
    approval_decided: ApprovalDecidedPayload;
    derived_state_changed: DerivedStateChangedPayload;
    status: StatusPayload;
    usage: UsagePayload;
    llm_usage: LlmUsagePayload;
    transport_progress: TransportProgressPayload;
    transport_attempt: TransportAttemptPayload;
    error: ErrorPayload;
    done: DonePayload;
}

export type SseEventName = keyof SseEventPayloadMap;
export type SessionSsePayload = SseEventPayloadMap[SseEventName];
