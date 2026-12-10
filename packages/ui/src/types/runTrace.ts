import type { SessionDerivedActiveStatus } from "./session";

/**
 * PLAN-0508: durable provider HTTP transport attempt — read projection of the
 * V68 lifecycle row. Provider/model/connection identity is projected from the
 * ChatRun snapshot; `uploadBytes/downloadBytes` are fixed `null` (v1 unknown).
 */
export interface ChatTransportAttempt {
    attemptId: string;
    seq: number;
    status: "running" | "terminal";
    outcome: string | null;
    provider: string | null;
    model: string | null;
    connectionId: string | null;
    connectionRevision: number | null;
    startedAt: string;
    endedAt: string | null;
    durationMs: number | null;
    errorCode: string | number | null;
    firstChunkMs: number | null;
    chunkCount: number | null;
    uploadBytes: number | null;
    downloadBytes: number | null;
    lastProgressStage: string | null;
    lastProgressElapsedMs: number | null;
}

/** PLAN-0508: attempt counts (failed = error/timeout; partial = aborted/partial). */
export interface ChatTransportAggregate {
    attemptCount: number;
    failedCount: number;
    partialCount: number;
}

export interface RunTransportAttemptsResponse {
    runId: string;
    attempts: ChatTransportAttempt[];
    aggregate: ChatTransportAggregate;
}

/**
 * PLAN-0679 T3.1: one layer of the stored provider-request fingerprint document.
 * Wire shape is exactly `{hash, bytes, count?}` (openapi `ProviderRequestFingerprintLayer`):
 * the config layer's inputs (sampling keys / image parts) are hash inputs, not exposed fields.
 */
export interface ProviderRequestFingerprintLayer {
    hash: string;
    bytes: number;
    count?: number | null;
}

/** PLAN-0679 T3.1: six-layer provider-request fingerprint document (hashes/counts/bytes only). */
export interface ProviderRequestFingerprintDocument {
    algo: string;
    dispatchAttempt: number;
    providerStep: number;
    layers: Record<string, ProviderRequestFingerprintLayer | undefined>;
    /** Whole-body calibration row; stored beside `layers`, not inside it. */
    outbound: ProviderRequestFingerprintLayer;
}

/** PLAN-0679 T3.1: fail-open error marker stored in place of the document (e.g. FINGERPRINT_TOO_LARGE). */
export interface ProviderRequestFingerprintErrorMarker {
    status: string;
    reasonCode?: string;
}

/** PLAN-0679 T3.1: request metadata persisted next to the document (diagnostic metadata only). */
export interface ProviderRequestFingerprintRequestMeta {
    apiTypeId: string;
    apiTypeVersion?: number | null;
    model: string;
    messageCount: number;
    toolCount: number;
    bytesTotal: number;
    dispatchAttempt?: number;
    providerStep?: number;
    roleHistogram?: Record<string, number>;
    systemSources?: Record<string, unknown>;
}

/** PLAN-0679 T3.1: single-run envelope (no `against`); absence is named, never re-encoded (D5). */
export interface ProviderRequestFingerprintView {
    runId: string;
    available: boolean;
    reason?: string | null;
    fingerprint?: ProviderRequestFingerprintDocument | ProviderRequestFingerprintErrorMarker | null;
    request?: ProviderRequestFingerprintRequestMeta | null;
}

export type ProviderRequestFingerprintLayerStatus =
    | "unchanged"
    | "changed(sameShape)"
    | "changed(grew)"
    | "changed(shrank)"
    | "added"
    | "removed"
    | "unavailable"
    | "absent";

/** PLAN-0679 T3.1: per-layer verdict of the two-run diff (design 4.4). */
export interface ProviderRequestFingerprintLayerDiff {
    layer: string | null;
    status: ProviderRequestFingerprintLayerStatus;
    countDelta?: number | null;
    bytesDelta?: number | null;
    againstReason?: string | null;
    currentReason?: string | null;
}

/** PLAN-0679 T3.1: unavailable-side note inside a diff (two-level model, never downgraded). */
export interface ProviderRequestFingerprintDiffSide {
    side: "against" | "current";
    reason?: string | null;
    status?: string | null;
    reasonCode?: string | null;
}

/** PLAN-0679 T3.1: two-run diff (`?against=`), discriminated from the single-run view by `status`. */
export interface ProviderRequestFingerprintDiffView {
    againstRunId: string;
    runId: string;
    status: "comparable" | "unavailable";
    against?: ProviderRequestFingerprintRequestMeta;
    current?: ProviderRequestFingerprintRequestMeta;
    sides?: ProviderRequestFingerprintDiffSide[];
    layers?: Record<string, ProviderRequestFingerprintLayerDiff>;
    outbound?: ProviderRequestFingerprintLayerDiff;
    dispatchAttempt?: { against: number; current: number };
    summary?: { changedLayers: string[]; unavailableLayers: string[] };
}

/** PLAN-0679 T3.1: baseline option for the provider-fingerprint diff picker (same-session runs). */
export interface ProviderFingerprintAgainstOption {
    runId: string;
    label: string;
}

/** PLAN-0509: safe per-Run trace projection; event payloads are never included. */
export type RunTraceCompleteness = "complete" | "partial" | "unknown";

export type RunTraceSourceName =
    | "chat_run"
    | "context_event"
    | "provider_attempt"
    | "mcp_invocation"
    | "runtime_job";

export type RunTraceSourceStatus = "complete" | "unavailable" | "not_applicable" | "unknown";

export type RunTraceEventKind =
    | "run.lifecycle"
    | "input.admitted"
    | "context.source"
    | "agent.tool"
    | "provider.attempt"
    | "mcp.invocation"
    | "runtime.job"
    | "usage.recorded";

export type RunTraceEventStatus =
    | "created"
    | "queued"
    | "running"
    | "awaiting_approval"
    | "completed"
    | "failed"
    | "cancelled"
    | "admitted"
    | "resolved"
    | "missing"
    | "rejected"
    | "stale"
    | "started"
    | "succeeded"
    | "pending"
    | "ambiguous"
    | "recorded"
    | "estimated"
    | "unknown";

export type RunTraceReferenceName =
    | "contextEventId"
    | "attemptId"
    | "toolCallId"
    | "mcpInvocationId"
    | "runtimeJobId";

export interface RunTraceUsage {
    inputTokens: number | null;
    outputTokens: number | null;
    totalTokens: number | null;
}

export type RunTraceProvenanceStatus = "complete" | "partial" | "unknown";

export interface RunTraceProvenance {
    status: RunTraceProvenanceStatus;
    providerConnectionId: string | null;
    connectionRevision: number | null;
    apiTypeId: string | null;
    apiTypeVersion: number | null;
    contextTemplateLayer: "instance" | "user" | "workspace" | null;
    contextTemplateId: string | null;
    contextTemplateVersion: number | null;
}

export interface RunTraceSource {
    source: RunTraceSourceName;
    status: RunTraceSourceStatus;
}

export interface RunTraceEvent {
    eventId: string;
    occurredAt: string;
    source: RunTraceSourceName;
    kind: RunTraceEventKind;
    status: RunTraceEventStatus | null;
    durationMs: number | null;
    toolName: string | null;
    providerId: string | null;
    modelId: string | null;
    errorCode: string | null;
    usage: RunTraceUsage | null;
    references: Partial<Record<RunTraceReferenceName, string>>;
}

export interface RunTraceResponse {
    runId: string;
    asOf: string;
    completeness: RunTraceCompleteness;
    provenance: RunTraceProvenance;
    sources: RunTraceSource[];
    events: RunTraceEvent[];
    nextCursor: string | null;
}

/** UI join of the PLAN-0464 waiting link and the derived child projection. */
export interface ToolCallWaitingOn {
    childRunId: string;
    name: string | null;
    status: SessionDerivedActiveStatus;
}

export type DiagnosticSeverity = "error" | "warning" | "note";
export type DiagnosticConfidence = "high" | "low";

/**
 * PLAN-0342 T1.5: structured diagnostic item carried by `tool_result` events.
 * `file`/`line`/`column`/`kind` are nullable — the parser degrades to raw
 * output (`confidence: "low"`) when it cannot anchor a location.
 */
export interface Diagnostic {
    file: string | null;
    line: number | null;
    column: number | null;
    severity: DiagnosticSeverity;
    kind: string | null;
    message: string;
    confidence: DiagnosticConfidence;
}

/** Diagnostics bundle attached to a `tool_result` payload (`items` is the Top-N slice of `total`). */
export interface DiagnosticsBundle {
    items: Diagnostic[];
    total: number;
    confidence: DiagnosticConfidence;
}

export interface JobSummary {
    /** PLAN-0465 decision #7：domain jobId（`workspace_jobs.id`）——续看/取消唯一键。 */
    jobId: string;
    /** 所属 Workspace（canonical output/cancel 路径的 `{workspaceId}` 段）。 */
    workspaceId: string;
    toolCallId?: string;
    toolName?: string;
    status: string;
    scope?: string;
    startedAt?: string | null;
    endedAt?: string | null;
}
