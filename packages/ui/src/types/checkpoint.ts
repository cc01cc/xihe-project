export type WorkspaceCheckpointState = "captured" | "abnormal-captured" | "degraded" | "expired";
export type WorkspaceCheckpointRevertState = "none" | "rolled_back" | "partial" | "failed";

export interface WorkspaceCheckpointChangedFile {
    status: string;
    path: string;
}

export interface WorkspaceCheckpointRevertCounts {
    restored?: number;
    deleted?: number;
    failed?: number;
}

export interface WorkspaceCheckpointRevertView {
    state: WorkspaceCheckpointRevertState;
    at: string | null;
    counts: WorkspaceCheckpointRevertCounts | null;
    ref: string | null;
    attemptCount?: number;
}

/** Item returned by `GET /api/v1/workspaces/{workspaceId}/checkpoints`. */
export interface WorkspaceCheckpoint {
    id: string;
    sliceRef: string | null;
    capturedAt: string | null;
    sourceRunId: string | null;
    sourceSessionId: string | null;
    predecessorRef: string | null;
    state: WorkspaceCheckpointState;
    changedCount: number;
    /** The list may be capped; `changedCount` remains the complete count. */
    changedFiles: WorkspaceCheckpointChangedFile[];
    opaqueNestedRepos: string[];
    unrollableReason: string | null;
    truncated: boolean;
    revert: WorkspaceCheckpointRevertView | null;
}

/** SSE lifecycle annotation used to refresh the workspace slice timeline. */
export interface WorkspaceCheckpointEvent {
    runId: string;
    sessionId: string;
    state: WorkspaceCheckpointState;
    changedCount: number;
    sliceRef?: string | null;
    capturedAt?: string | null;
    unrollableReason?: string;
    revert?: WorkspaceCheckpointRevertView | null;
}

export type CheckpointPreviewAction = "restore" | "delete";
export type CheckpointPreviewEntryState = "execute" | "noop" | "type_conflict";

export interface CheckpointPreviewEntry {
    path: string;
    action: CheckpointPreviewAction;
    state: CheckpointPreviewEntryState;
    reason?: string;
}

export interface CheckpointPreviewCounts {
    restore: number;
    delete: number;
    typeConflict: number;
}

/** `POST .../checkpoints/revert/preview` response. */
/** PLAN-0641 M3 (T4.3): one undeclared nested repository touched by a restore. */
export interface CheckpointNestedRepoAffected {
    /** Workspace-relative POSIX path of the repository root. */
    repoPath: string;
    kind: string;
    /** Uncommitted changes in the repo; a restore needs `force` to overwrite them. */
    dirty: boolean;
    /** Clean repo whose restored content differs from its current HEAD tree. */
    headMoved: boolean;
}

export interface CheckpointPreview {
    sliceRef: string;
    counts: CheckpointPreviewCounts;
    entries: CheckpointPreviewEntry[];
    truncated: boolean;
    opaqueNestedRepos: string[];
    /** PLAN-0641 M3 (T4.3): cross-root impact of this restore plan. */
    nestedRepoAffected?: CheckpointNestedRepoAffected[];
}

export type CheckpointResultOutcome = "restored" | "deleted" | "failed" | "suspect";

export interface CheckpointResultEntry {
    path: string;
    outcome: CheckpointResultOutcome;
    reason?: string;
}

export interface CheckpointResultCounts {
    restored: number;
    deleted: number;
    failed: number;
}

/** `POST .../checkpoints/revert` response. */
export interface CheckpointResult {
    sliceRef: string;
    counts: CheckpointResultCounts;
    entries: CheckpointResultEntry[];
    durationMs: number;
    suspects: string[];
}

/** Type-change paths explicitly confirmed by the user before restore. */
export interface CheckpointRestoreConfirmation {
    acknowledgeTypeChanges: string[];
}

export interface CheckpointCleanupResult {
    removed: boolean;
}

export interface WorkspaceGitStatusEntry {
    status: string;
    path: string;
}

/** `GET /api/v1/workspaces/{id}/git-status` (dual-diff "待提交" side). */
export interface WorkspaceGitStatus {
    isRepository: boolean;
    entries: WorkspaceGitStatusEntry[];
}

/** `GET .../checkpoints/retention` response (decision #10 constants + counts). */
export interface CheckpointRetention {
    maxRuns: number;
    ttlDays: number;
    unsealedNeverDeleted: boolean;
    currentRuns: number;
    currentRefs: number;
}

export type LangChainEventType =
    | "on_chat_model_start"
    | "on_chat_model_stream"
    | "on_llm_end"
    | "on_tool_start"
    | "on_tool_end"
    | "on_tool_error"
    | "on_chain_start"
    | "on_chain_end";

export interface LangChainEvent {
    event: LangChainEventType;
    name?: string;
    data?: Record<string, unknown>;
    run_id?: string;
}
