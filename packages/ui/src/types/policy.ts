import type { ToolCallEntityRef } from "../lib/toolEntityRefs";
import type { DiagnosticsBundle, JobSummary, ToolCallWaitingOn } from "./runTrace";

export interface ToolCall {
    id: string;
    /** Agent tool-run id; `tool_call` and `tool_result` share it even when `toolCallId` differs (PLAN-0342 review fix). */
    runId?: string;
    name: string;
    arguments: string;
    status: "running" | "completed" | "failed" | "pending" | "cancelled";
    result?: string;
    /** task-988: the result preview was cut at the bounded projection limit. */
    resultTruncated?: boolean;
    /** task-988: UTF-8 byte size of the full tool result before truncation. */
    resultBytes?: number;
    error?: string;
    /** Stable tool-failure code when the relay/tool_result supplies one. */
    errorCode?: string;
    /** Whether retrying the owning run is safe; absent means unknown. */
    retryable?: boolean;
    startedAt?: string;
    completedAt?: string;
    diagnostics?: DiagnosticsBundle;
    /** PLAN-0572: persisted snapshot marker for bounded arguments. */
    truncated?: boolean;
    /** UI-only projection from the parent ChatRun waiting link + derived-state API. */
    waitingOn?: ToolCallWaitingOn | null;
    /** PLAN-0344: durable job archival summary restored from the messages DTO after refresh. */
    jobSummary?: JobSummary;
    /** task-1806: bounded navigation metadata attached to the tool result. */
    entityRefs?: ToolCallEntityRef[];
    /**
     * PLAN-0649: CP's refusal/short-circuit code (`DELEGATION_LIMIT_EXCEEDED`, …).
     *
     * Present ⇒ the call was refused by policy/budget instead of executed. The tool
     * result body stays withheld on every surface, so this code (plus the localized
     * copy it maps to) is the only reason the user can see. Judge refusals by this
     * field, **not** by `status`: a non-CP tool error can still be `completed` in the
     * durable snapshot.
     */
    refusalCode?: string;
    /**
     * Presentation-only pending disambiguation. The wire `pending` status is
     * intentionally unchanged; this field is populated only when the event
     * carries an explicit queue/approval signal.
     */
    pendingState?: "queued" | "awaiting_approval" | "unknown";
}

export type ApprovalPolicyEffect = "allow" | "ask" | "deny";
export type ApprovalPolicySourceLayer =
    | "builtin"
    | "instance"
    | "user"
    | "workspace"
    | "session"
    | "per_call";
export type ApprovalPolicyMode = "manual" | "auto" | null;
export type SessionPolicyMode = Exclude<ApprovalPolicyMode, null>;
export type ApprovalPolicyShape = "structured" | "interpreter" | "opaque";

/**
 * PLAN-0625 G/D25-10：policySummary 的 versioned `hooks` 段（顾问建议，含守卫）。
 * 顾问是**建议**不是裁决（D25-04"守卫不执行"）：verdict 只有 approve/deny 两种措辞，
 * UI 不得把它渲染成最终拒绝。
 */
export interface ApprovalGuardAdvisor {
    kind: string;
    verdict: "approve" | "deny";
    reason: string;
    at: string;
}

export interface ApprovalHooksSection {
    version: number;
    advisors: ApprovalGuardAdvisor[];
}

export interface ApprovalPolicy {
    effect: ApprovalPolicyEffect;
    sourceLayer: ApprovalPolicySourceLayer;
    matchedRule: string | null;
    reason: string;
    mode: ApprovalPolicyMode;
    modeAtGrant?: ApprovalPolicyMode;
    actionClass: string;
    shape: ApprovalPolicyShape;
    /** versioned hooks 段；version≠1 或形状不符时**整段缺失**（fail-closed，不猜）。 */
    hooks?: ApprovalHooksSection;
}

export type ApprovalRequestState =
    | "pending"
    | "dispatching"
    | "approved"
    | "rejected"
    | "expired"
    | "dispatch_unknown";

/** Durable creation provenance (PLAN-0371 / V25); null for rows predating V25. */
export type ApprovalRequestOrigin = "cp_gate" | "agent_relay";

export interface ApprovalRequest {
    requestId: string;
    runId: string;
    sessionId: string;
    workspaceId?: string;
    /** task-2283: human whose Run parked this Ask; displayName is null when unresolved. */
    applicant?: {
        principalId: string;
        displayName: string | null;
    };
    tool: string;
    action: string;
    details: string;
    argumentsHash?: string | null;
    expiresAt?: string;
    replayed?: boolean;
    state?: ApprovalRequestState;
    origin?: ApprovalRequestOrigin | null;
    modeAtGrant?: ApprovalPolicyMode;
    policy?: ApprovalPolicy;
}

export type ApprovalDecisionKind = "once" | "session" | "saved" | "reject" | "reject_always";

export interface ApprovalRuleSpec {
    resource?: string;
}

export interface ApprovalDecision {
    decision: ApprovalDecisionKind;
    feedback?: string;
    layer?: "workspace" | "user";
    rule?: ApprovalRuleSpec;
}

/**
 * Decision envelope emitted by the approval modal: the decision plus the `requestId` it was
 * composed for. The classify-and-allow write can resolve after the pending request changed, so
 * the caller must verify the envelope still matches the actionable request before deciding; the
 * `requestId` is dropped again before the API payload is built.
 */
export interface ApprovalDecisionEnvelope extends ApprovalDecision {
    requestId: string;
}

export interface PendingApprovalSummary {
    sessionId: string;
    workspaceId: string;
    count: number;
    oldestRequestedAt: string;
}

export interface SessionPolicyModeState {
    sessionId: string;
    mode: SessionPolicyMode;
    sessionRules?: number;
}

export interface PolicyModeUpdateResponse {
    sessionId: string;
    mode: SessionPolicyMode;
    scope: "session";
}

/** Persisted policy layers (PLAN-0328 decision #53); `builtin` never holds persisted rules. */
export type PolicyRuleLayer = "instance" | "user" | "workspace";

/** Response scope of a tool-face row; `builtin` is catalog metadata, never a write scope. */
export type PolicyToolFaceScope = "builtin" | "instance" | "workspace";

/** Effective catalog scope accepted by `GET /api/v1/policy/tool-faces`. */
export type PolicyToolFaceQueryScope = "instance" | "workspace";

/**
 * `DomainView` from the CP policy admin API (PLAN-0328 M1).
 *
 * `effectiveLayer` is the highest configured layer for the domain (`builtin` when no persisted
 * layer configures it); `ruleCounts` only lists layers that hold at least one rule.
 */
export interface PolicyDomainView {
    actionClass: string;
    effectiveLayer: ApprovalPolicySourceLayer;
    configuredLayers: PolicyRuleLayer[];
    ruleCounts: Partial<Record<PolicyRuleLayer, number>>;
}

/**
 * `RuleView` from the CP policy admin API (PLAN-0328 M1).
 *
 * `effective` means this rule's layer is the domain's effective layer — it does NOT mean the
 * rule matched at runtime. `conflict` carries the server's static conflict note (for example an
 * allow shadowed by a more specific deny) and is null when the row has none.
 */
export interface PolicyRuleView {
    id: string;
    layer: PolicyRuleLayer;
    ownerId: string | null;
    actionClass: string;
    resource: string;
    effect: ApprovalPolicyEffect;
    priority: number;
    locked: boolean;
    effective: boolean;
    conflict: string | null;
}

/**
 * `FaceView` from the CP policy admin API (PLAN-0328 M1).
 *
 * Built-in catalog rows use `id: null`, `scope: 'builtin'` and `ownerId: null`. Persisted
 * instance/workspace rows override built-ins for the same tool; an unclassified third-party tool
 * is absent until its first approval request.
 */
export interface PolicyToolFaceView {
    id: string | null;
    scope: PolicyToolFaceScope;
    ownerId: string | null;
    tool: string;
    actionClass: string;
    shape: ApprovalPolicyShape;
}
