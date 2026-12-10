import type { ProviderConnectionStatus } from "./providerConnection";
import type { ChatTransportAggregate } from "./runTrace";

export interface SessionContext {
    agents: string[];
    ragContext?: RAGContext;
    mcpContext?: MCPContext;
    fileContext?: FileContext;
}

export interface RAGContext {
    knowledgeBaseIds?: string[];
    searchEnabled?: boolean;
}

export interface MCPContext {
    serverIds?: string[];
    toolFilter?: string[];
}

export interface FileContext {
    workspaceFiles?: string[];
    activeFilePath?: string;
}

export interface Session {
    id: string;
    title: string;
    createdAt: string;
    updatedAt: string;
    /** task-373 / `D-1228`：独立会话 = null；工作区会话 = 其 id。 */
    workspaceId?: string | null;
    /** task-2197: response-only projection from the Session's first default-TO Agent. UI never writes it. */
    agentPrincipalId?: string | null;
    /** task-2197: the human Session owner (`sessions.user_id`); owner-only Session settings read this. */
    ownerUserId?: string | null;
    /** D-1982: the mode the next run freezes. */
    isolation?: "scoped" | "workspace";
    /** PLAN-0655 T1.5: `SPAWN` = a delegated child session (tree + badge + budget chip). */
    kind?: string | null;
    spawnedFromSessionId?: string | null;
    spawnedAt?: string | null;
    modelProvider?: string;
    modelName?: string;
    providerConnectionId?: string;
    connectionRevision?: number;
    contextTemplateLayer?: "instance" | "user" | "workspace" | null;
    contextTemplateId?: string | null;
    contextTemplateVersion?: number | null;
    /** task-2088: explicit Session override; null means inherit the Workspace default. */
    workingRootId?: string | null;
    /** task-2088: current effective root for the next Run; detail projection only. */
    effectiveWorkingRootId?: string | null;
    /** task-2088: where the effective root came from; detail projection only. */
    workingRootSource?: "workspace_default" | "session_override" | null;
    context?: SessionContext;
}

export type SessionDerivedActiveStatus =
    | "accepted"
    | "queued"
    | "running"
    | "streaming"
    | "awaiting_approval"
    | "dispatching"
    | "cancelling";

export type SessionDerivedTerminalState =
    | "success"
    | "error"
    | "partial"
    | "ambiguous"
    | "cancelled";

export interface SessionDerivedActiveChild {
    childSessionId: string;
    runId: string;
    name: string | null;
    status: SessionDerivedActiveStatus;
}

export interface SessionDerivedTerminalNotice {
    childSessionId: string;
    runId: string;
    name: string | null;
    state: SessionDerivedTerminalState;
    terminalAt: string;
}

export interface SessionDerivedStateResponse {
    sessionId: string;
    activeChildren: SessionDerivedActiveChild[];
    terminalNotices: SessionDerivedTerminalNotice[];
}

/**
 * PLAN-0464 T2.1: ChatRun projection behind `GET /chat/sessions/{id}/runs`.
 * `waitingOnRunId`/`waitingToolCallId` is the spawn waiting link that moved off
 * the parent OperationItem onto the child run row.
 */
export interface SessionRunSummary {
    runId: string;
    sessionId: string;
    parentRunId?: string | null;
    origin: string;
    status: string;
    terminalOutcome: string | null;
    errorCode: string | null;
    createdAt: string | null;
    terminalAt: string | null;
    waitingOnRunId: string | null;
    waitingToolCallId: string | null;
}

export interface SessionRunsResponse {
    sessionId: string;
    page: number;
    size: number;
    runs: SessionRunSummary[];
}

/**
 * task-161 (D-1786 面 B / D-1785): the Session's deferred-resume queue.
 * `position` is 0-based and equals "how many are ahead" — the UI reads it
 * directly rather than deriving an order of its own.
 */
export interface DispatchQueueEntry {
    runId: string;
    position: number;
}

export interface SessionDispatchQueueResponse {
    sessionId: string;
    queue: DispatchQueueEntry[];
}

/**
 * PLAN-0507: read-only Session monitor aggregate
 * (`GET /api/v1/chat/sessions/{id}/monitor`). `null` components are explicit
 * "unavailable" facts, never zero-filled placeholders.
 */
export interface SessionMonitorSession {
    id: string;
    title: string | null;
    /** task-2197: monitor view also projects the Session's first default-TO Agent. */
    agentPrincipalId: string | null;
    modelProvider: string | null;
    modelName: string | null;
    providerConnectionId: string | null;
    connectionRevision: number | null;
    createdAt: string | null;
    updatedAt: string | null;
}

export interface SessionMonitorActivityItem {
    runId: string;
    origin: string;
    /** Effective status; `awaiting_approval` is synthesized by Control Plane. */
    status: string;
    createdAt: string | null;
    waitingOnRunId: string | null;
    waitingToolCallId: string | null;
    leaseExpired: boolean;
}

export interface SessionMonitorHistoryItem {
    runId: string;
    origin: string;
    terminalOutcome: string | null;
    errorCode: string | null;
    createdAt: string | null;
    terminalAt: string | null;
}

export interface SessionMonitorHistory {
    windowSize: number;
    counts: Record<string, number>;
    recent: SessionMonitorHistoryItem[];
}

export interface SessionMonitorConnectionFact {
    status: ProviderConnectionStatus;
    lastErrorCode: string | null;
    lastVerifiedAt: string | null;
}

export interface SessionMonitorAgentFact {
    status: string;
    llmReady: string;
    verifiedAt: string | null;
    configRevision: string;
}

export interface SessionMonitorLastObservedRun {
    runId: string;
    terminalOutcome: string | null;
    errorCode: string | null;
    terminalAt: string | null;
}

export interface SessionMonitorReadiness {
    connection: SessionMonitorConnectionFact | null;
    agent: SessionMonitorAgentFact;
    lastObservedRun: SessionMonitorLastObservedRun | null;
}

export interface SessionMonitorResponse {
    generatedAt: string;
    session: SessionMonitorSession;
    activity: SessionMonitorActivityItem[];
    history: SessionMonitorHistory;
    readiness: SessionMonitorReadiness;
    /**
     * PLAN-0508: transport attempt counts over ALL retained rows of this
     * session (running included); independent of the `history.counts`
     * 20-terminal-run window.
     */
    transport: ChatTransportAggregate;
}
