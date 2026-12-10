import type {
    ApprovalPolicyEffect,
    ApprovalPolicyMode,
    ApprovalPolicyShape,
    ApprovalPolicySourceLayer,
    ApprovalRequest,
    ToolCall,
} from "./policy";

export interface AttachmentFile {
    id: string;
    name: string;
    type: string;
    size: number;
    url: string;
    state: "idle" | "uploading" | "processing" | "error" | "done";
    fileId?: string;
}

export type MessagePart =
    | { type: "text"; content: string }
    | { type: "reasoning"; content: string }
    | { type: "citation"; index: number }
    | {
          type: "artifact";
          identifier: string;
          artifactType: string;
          title: string;
          content: string;
      };

/**
 * 一条消息的 durable 投递语义：`{ to: string[], cc: string[] }`。
 *
 * 只含 participantId，名字走花名册解析；@ 不在此列（正文重建）。无 TO 无 CC ⇒ 字段为 null。
 */
export interface MessageDelivery {
    /** 显式 TO 集合（participantId）；若调用方只给 asParticipantId，CP 回落为该单值。 */
    to?: string[];
    /** 抄送集合（participantId）。 */
    cc?: string[];
    /**
     * task-66①（D-1884-B）：花名册解析不掉的**原文 @token**（打错的名字、被停用的名字、
     * 空格被吃掉的 `@名字`）。它是不可信文本：必须按纯文本渲染，禁止参与花名册匹配或当 id 用。
     * 无未解析项时键缺失（CP 不造空标记）。
     */
    unresolved?: string[];
}

export interface Message {
    id: string;
    sessionId: string;
    role: "user" | "assistant" | "system";
    /** @deprecated Use `parts` instead. Kept for backward compat with old data. */
    content: string;
    parts?: MessagePart[];
    timestamp: string;
    toolCalls?: ToolCall[];
    /**
     * PLAN-0572 / BL-555 G3：持久化 toolCalls 快照的截断态。
     *
     * CP 的 ToolCallSnapshotService.MAX_CALLS（200）是快照上限：超过时只保留前 N 条，
     * 并把 truncated/total 写进快照（MessageReadService.putToolCalls 投影到 DTO）。
     * 渲染侧据此显示 N/M，避免用户把「被截断的列表」当成「全部调用」。
     * 缺失或为假 = 未截断（或旧 CP 未投影），不渲染提示。
     */
    toolCallsTruncated?: boolean;
    toolCallsTotal?: number;
    isStreaming?: boolean;
    attachments?: AttachmentFile[];
    branchId?: string;
    marker?: "status" | "date" | "tool";
    status?: string;
    runId?: string;
    runStatus?: ChatRunResponse["status"] | "interrupted";
    terminalOutcome?: "success" | "error" | "partial" | "ambiguous" | "cancelled";
    errorCode?: string;
    error?: string;
    retryable?: boolean;
    /** PLAN-0622 Resource Governor（429 RESOURCE_EXHAUSTED）：建议等待秒数与资源种类。 */
    retryAfterSeconds?: number;
    resourceKind?: string;
    /** PLAN-0341 U3 case B: prior attempt content kept but marked abandoned. */
    interrupted?: boolean;
    /**
     * PLAN-0631 D31-08: the session participant CP attributed this message to — the
     * SSE envelope's `participantId` for live runs (openapi.yaml:1374), or the
     * `asParticipantId` the caller asked to speak as. **Local view only**: the history
     * DTO carries no attribution yet (BL-197), so `undefined` means "unknown" and the
     * UI must not fill it in from `role` or the session's default TO.
     */
    participantId?: string | null;
    /** durable 投递语义（TO/CC）；`messages.delivery` 跨刷新保留。 */
    delivery?: MessageDelivery;
}

export interface ProviderInfo {
    id: string;
    name: string;
    defaultBaseUrl: string;
    description?: string;
}

export interface SessionModelBinding {
    provider: string;
    model: string;
    connectionId?: string;
    connectionRevision?: number;
}

export interface ModelFavorite {
    provider: string;
    model: string;
}

export type Language = "zh-Hans" | "en";

export type SSEEventType =
    | "token"
    | "tool_call"
    | "tool_result"
    | "derived_state_changed"
    | "approval_request"
    | "status"
    | "error"
    | "done";

export interface SSEEvent {
    type: SSEEventType;
    data: Record<string, unknown>;
}

export interface ChatRunResponse {
    origin: "user_submission";
    status:
        | "queued"
        | "accepted"
        | "dispatching"
        | "running"
        | "streaming"
        | "awaiting_approval"
        | "cancelling"
        | "succeeded"
        | "failed"
        | "partial"
        | "ambiguous"
        | "cancelled";
    sessionId: string;
    runId: string;
    messageId?: string;
    outcome?: "success" | "error" | "partial" | "ambiguous";
    errorCode?: string;
    /**
     * PLAN-0631 D31-04: why a run is parked instead of dispatched. CP answers
     * `202 {status:"queued", reason:"agent_down"}` when the Agent is down but the
     * LLM is ready (ChatController `persistRunStatus(chatRun,"queued")` path); the
     * Run is then held for transport recovery and **nothing is executing**.
     * Wire field: `docs/api/openapi.yaml` → `ChatRunResponse.reason`.
     */
    reason?: string;
}

/**
 * Safe policy verdict snapshot carried by MCP invocation/audit detail.
 * Exactly the server-projected fields; `matchedRule` / `mode` / `allowedBy` are nullable and
 * absent for legacy rows or non-MCP paths. The projection never contains raw arguments.
 *
 * `reused` is the T1.7 session-fingerprint annotation: `true` means this dispatch was authorized
 * by an exact session reuse (never a verdict effect of its own); `null` (or an absent key on
 * legacy V19 snapshots) means reuse was not applicable. The view must not infer reuse otherwise.
 */
export interface SafePolicySummaryView {
    effect: ApprovalPolicyEffect;
    sourceLayer: ApprovalPolicySourceLayer;
    matchedRule: string | null;
    reason: string;
    mode: ApprovalPolicyMode;
    allowedBy: string | null;
    actionClass: string;
    shape: ApprovalPolicyShape;
    reused?: boolean | null;
}

/**
 * PLAN-0466: the audit read model — one row of the CP `v_audit_entries` view.
 *
 * The user tier never carries `userId` / `idempotencyKey` / `requestId` /
 * `runtimeJobId` / raw arguments; those exist only on the internal service surface.
 */
export type AuditEntryType =
    | "chat_run"
    | "workspace_job"
    | "mcp_invocation"
    | "approval"
    | "tool_bridge";

export interface AuditEntry {
    /** Four-domain type tag of the entry. */
    type: AuditEntryType;
    /** Domain primary key (chat_runs.id / workspace_jobs.id / mcp_invocations.id / approval_requests.request_id). */
    id: string;
    sessionId?: string | null;
    workspaceId?: string | null;
    runId?: string | null;
    /** Native domain status/state vocabulary (displayed as recorded). */
    status: string;
    /** Non-sensitive list title: chat_run → model, mcp_invocation/approval → tool name. */
    summary?: string | null;
    source?: string | null;
    errorCode?: string | null;
    scope?: string | null;
    cancelReason?: string | null;
    toolCallId?: string | null;
    /**
     * task-2229: optional catalog metadata for the tool-search chain. CP emits these only when
     * the call was made through `tool_search` / `tool_call`; the UI must treat them as optional.
     */
    toolName?: string | null;
    searchQuery?: string | null;
    /** task-2235: bridge rows carry a hash, not the raw query or schema. */
    searchQueryHash?: string | null;
    schemaFingerprint?: string | null;
    approvalRequestId?: string | null;
    terminalOutcome?: string | null;
    createdAt?: string | null;
    startedAt?: string | null;
    finishedAt?: string | null;
    /** Safe verdict snapshot on mcp_invocation/approval details; absent when unreadable. */
    policy?: SafePolicySummaryView;
    approved?: boolean | null;
    decisionKind?: string | null;
}

/** One row of the four append-only history tables; `payload` text is never projected. */
export interface AuditTimelineEvent {
    sequence: number;
    eventType: string;
    fromStatus?: string | null;
    toStatus?: string | null;
    actorType?: string | null;
    terminalOutcome?: string | null;
    cancelReason?: string | null;
    errorCode?: string | null;
    attemptId?: string | null;
    approved?: boolean | null;
    decisionKind?: string | null;
    createdAt?: string | null;
}

/** User-tier mcp attempt view (no httpStatus, no resultRef). */
export interface AuditAttemptView {
    id: string;
    invocationId?: string | null;
    stage: string;
    retryNo?: number | null;
    module?: string | null;
    status: string;
    errorCode?: string | null;
    durationMs?: number | null;
    startedAt?: string | null;
    finishedAt?: string | null;
}

/** Owner-facing detail: entry + that domain's history timeline (+ attempts for mcp). */
export interface AuditEntryDetail {
    entry: AuditEntry;
    timeline: AuditTimelineEvent[];
    attempts: AuditAttemptView[];
}

export interface AuditListResponse {
    entries: AuditEntry[];
    page: number;
    size: number;
    totalElements: number;
    totalPages: number;
}

/** Query parameters of `GET /api/v1/audit/entries`. */
export interface AuditListFilters {
    sessionId?: string;
    workspaceId?: string;
    type?: AuditEntryType | "";
    status?: string;
    page?: number;
    size?: number;
}

export interface AgentState {
    status: "idle" | "thinking" | "executing" | "awaiting_approval" | "error";
    currentToolCall: ToolCall | null;
    pendingApprovals: ApprovalRequest[];
}

export interface ChatSessionRunState {
    runId?: string;
    status: AgentState["status"];
}

// ── PLAN-0343: run-terminal usage snapshot (single event, before done) ───────
// cost=null + costSource="unmapped" means the model has no pricing entry; the
// UI renders an explicit "unmapped" marker instead of a fabricated zero.
export interface ChatRunUsage {
    inputTokens?: number;
    outputTokens?: number;
    totalTokens?: number;
    estimatedInputTokens?: number;
    source?: "real" | "estimated" | "fallback";
    model?: string;
    cost?: number | null;
    costCurrency?: string;
    costSource?: "price_table" | "provider_reported" | "unmapped";
    costNote?: string | null;
    /**
     * 上下文窗口（token），由 usage 事件原样带回；字段名逐字对齐
     * `docs/api/openapi.yaml:2955` 的 usage 示例（CP 也读同名键 `usage.path("windowTokens")`
     * 做上下文预算）。provider 未返回时为缺失或 null —— 调用方必须自带兜底。
     */
    windowTokens?: number | null;
    /** task-162: provider-reported cache-hit counter (native and OpenAI-family usage); absent = provider did not report it. */
    cacheReadInputTokens?: number | null;
}

// ── PLAN-0339: workspace checkpoint slices ───────────────────────────────────
// The workspace owns one append-only slice timeline. A Run is only source metadata;
// restore operations always target an opaque `sliceRef`.
// Timeline rows are refreshed after restore so the visible state stays durable.
