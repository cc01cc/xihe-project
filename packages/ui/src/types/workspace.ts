import type { InjectionKey, Ref } from "vue";

/**
 * PLAN-0610 W3-2b decision #22: the wire no longer carries a `role` string. `/auth/me`, the login /
 * register responses and `GET /api/v1/me/permissions` both use this projection, so the
 * UI decides "who may administer" from capabilities instead of comparing role names.
 */
export interface UserCapabilities {
    /** `cap:instance:admin` — instance administration (settings, instance config layers, ...). */
    isInstanceAdmin: boolean;
    /** `cap:instance:super` — the full-permission system role (implies {@link isInstanceAdmin}). */
    isInstanceSuper: boolean;
    /** Workspace ids the subject administers (`workspace:admin` bindings, stable sorted). */
    workspaceAdminOf: string[];
}

export const EMPTY_USER_CAPABILITIES: UserCapabilities = {
    isInstanceAdmin: false,
    isInstanceSuper: false,
    workspaceAdminOf: [],
};

export interface User {
    id: string;
    /** task-1414：跟 1413 的契约可空（`ApiAuthUser.email` / 生成物均为 `string | null`）。 */
    email: string | null;
    /** PLAN-0581: stable handle shown by the admin surface. */
    username?: string;
    name?: string;
    /** PLAN-0614：账号可能没有任何工作区（注册不再自动创建），此时为 null。 */
    workspaceId?: string | null;
    /** PLAN-0610: capability projection; absent on a cached pre-upgrade user until refreshed. */
    capabilities?: UserCapabilities;
}

export interface FileNode {
    name: string;
    path: string;
    type: "file" | "directory";
    mimeType?: string;
    size?: number;
    modified?: string;
    children?: FileNode[];
}

export type WorkspaceStorageMode = "managed_import" | "direct_attach";
export type WorkspaceExecutionMode = "docker" | "windows-mxc" | "windows-host";

/** Execution modes a direct-attach binding can preflight (Docker is postponed). */
export type WorkspaceDirectAttachExecutionMode = "windows-mxc" | "windows-host";

/** Backend maturity vocabulary reported by Runtime capability snapshots. */
export type WorkspaceBackendMaturity = "stable" | "preview" | "experimental";

/**
 * `POST /api/v1/workspaces/capabilities/preflight` result (PLAN-0384).
 * A reachable Runtime always answers `available` (possibly `false` with a `reason`);
 * an unreachable Runtime is a `502 RUNTIME_UNAVAILABLE` instead of a body.
 */
export interface WorkspaceCapabilityPreflight {
    contractVersion: string;
    backendKind: string;
    backendRevision: string;
    maturity: WorkspaceBackendMaturity;
    executionMode: WorkspaceDirectAttachExecutionMode;
    available: boolean;
    reason?: string | null;
    diagnostics?: Record<string, unknown>;
    checkedAt: string;
}

/** Durable job lifecycle scope (`spec/execution-job-contract.md` §Scope 收口). */
export type WorkspaceJobScope = "run" | "session" | "workspace";

/**
 * Job 发起方闭集（`openapi.yaml:8751` `WorkspaceJob.source` 的 enum）。
 *
 * <p>task-59：此处原先写成 `string` —— **契约有闭集、类型没跟上**，导致「值表映射」在编译期
 * 拿不到保护（表里少一个值也不会红）。收成联合类型后，UI 侧 `Record<WorkspaceJobSource, …>`
 * 的映射表会随契约增删而 vue-tsc 直接红。</p>
 */
export type WorkspaceJobSource = "ui" | "agent" | "runtime" | "system" | "mcp" | "scheduled";

/** Execution backend identity; legacy/MCP-projected archives may carry `null`. */
export type WorkspaceJobBackendKind = "docker" | "windows-mxc" | "windows-host";

export type WorkspaceJobStatus =
    | "pending"
    | "running"
    | "succeeded"
    | "cancelled"
    | "timeout"
    | "orphaned"
    | "interrupted";

/** Frozen cancel vocabulary; `null` while a job has not been cancelled. */
export type WorkspaceJobCancelReason =
    | "user_cancel"
    | "scope_run_end"
    | "scope_session_stop"
    | "workspace_destroy"
    | "runtime_restart"
    | "destroy_orphan"
    | "job_missing";

export type WorkspaceJobCleanupStatus = "not_started" | "running" | "completed" | "failed";

/**
 * Workspace Job projection (`GET/POST /api/v1/workspaces/{workspaceId}/jobs`).
 * PLAN-0465 decision #7：身份字段是 domain `jobId`（`workspace_jobs.id`），
 * `runtimeJobId` 是 Runtime backend handle（诊断/输出目录操作用）；
 * The Job contract uses the domain jobId only; no Ledger identifiers are exposed.
 * Every projection key is present; nullable value fields use `null` rather than omission.
 */
export interface WorkspaceJob {
    jobId: string;
    runtimeJobId: string | null;
    workspaceId: string;
    sessionId: string | null;
    runId: string | null;
    source: WorkspaceJobSource;
    scope: WorkspaceJobScope;
    status: WorkspaceJobStatus;
    startedAt: string | null;
    endedAt: string | null;
    exitCode: number | null;
    timeoutSecs: number | null;
    cancelReason: WorkspaceJobCancelReason | null;
    backendKind: WorkspaceJobBackendKind | null;
    executionMode: WorkspaceExecutionMode | null;
    actorType: string | null;
    createdAt: string | null;
    cleanupStatus: WorkspaceJobCleanupStatus | null;
    errorCode: string | null;
}

/** Body of `POST /api/v1/workspaces/{workspaceId}/jobs` (wire camelCase). */
export interface WorkspaceJobStartRequest {
    command: string;
    args: string[];
    cwd?: string;
    timeoutSecs?: number;
    scope?: WorkspaceJobScope;
    sessionId?: string;
    runId?: string;
    source?: WorkspaceJobSource;
    env?: Record<string, string>;
}

export interface WorkspaceEnvironment {
    workspaceId: string;
    status: string;
    storageBackend: string;
    storageRef: string;
    storageMode: WorkspaceStorageMode;
    hostPath: string | null;
    executionMode: WorkspaceExecutionMode;
    capability?: {
        contractVersion: string;
        backendKind: string;
        backendRevision: string;
        maturity: "stable" | "experimental";
        executionMode: WorkspaceExecutionMode;
        available: boolean;
        reason?: string;
        diagnostics?: Record<string, unknown>;
    };
    /**
     * PLAN-0396：Job 可用性来自 Runtime capabilities（单一事实源）。字段缺省表示
     * CP 未上报（旧版本/探测未接入），UI 按「能力未知」禁用启动。
     */
    jobCapability?: {
        backendKind: string;
        backendRevision?: string;
        maturity?: string;
        executionMode?: WorkspaceExecutionMode;
        canStart?: boolean;
        canCancel?: boolean;
        canStreamOutput?: boolean;
        canIsolateFilesystem?: boolean;
        available?: boolean;
        unavailableReason?: string | null;
        checkedAt?: string;
    };
    executionSpec?: {
        status: string;
        generation: number;
        sandboxSpecHash: string;
    };
    assignment?: {
        status: string;
        generation: number;
        sandboxSpecHash: string;
    };
    runtime: {
        status: string;
        deviceId: string;
        lastHeartbeatAt: string;
        materializationState?: string;
        lastError?: string;
        /** PLAN-0391: non-terminal Job count (explains 409 WORKSPACE_BUSY). */
        activeJobCount?: number;
        /** PLAN-0391: id of the most recent release operation (or null). */
        releaseOperationId?: string | null;
        /** PLAN-0391: release/unavailable reason. */
        reason?: string | null;
    };
}

/** PLAN-0391: durable "release execution resources" operation. */
export interface WorkspaceReleaseOperation {
    releaseOperationId: string;
    workspaceId: string;
    status: "accepted" | "running" | "completed" | "failed" | "interrupted";
    reason: string | null;
    errorCode: string | null;
    createdAt: string | null;
    endedAt: string | null;
}

export type WorkspaceEventKind =
    | "workspace_status"
    | "file_changed"
    | "snapshot_required"
    | "workspace_event_error"
    | "scheduled_tasks_changed"
    /** PLAN-0691 T1.6-C1：插件绑定 attach/detach 的粗粒度失效事件（跨 lane wire 字面量）。 */
    | "plugin_binding"
    | "heartbeat";

export interface WorkspaceEvent {
    workspaceId: string;
    sequence: number;
    kind: WorkspaceEventKind;
    path?: string;
    changeType?: string;
    source: string;
    reason?: string;
    status?: string;
    /**
     * PLAN-0639 M2: the declared root that owns `path` (Runtime event attribution,
     * design D39-6). Absent on legacy single-root events; the primary root
     * (root[0].id == workspace.id) is implied then.
     */
    rootId?: string;
}

export interface OpenFile {
    path: string;
    /** task-2091: owning declared root. Relative paths are only unique inside one root. */
    rootId?: string;
    name: string;
    content: string;
    originalContent: string;
    language: string;
    modified: boolean;
    loading: boolean;
    truncated?: boolean;
    chunks?: string[];
    chunkIndex?: number;
    externalChange?: {
        sequence: number;
        changeType: string;
    };
}

export interface UploadItem {
    file: File;
    name: string;
    size: number;
    status: "pending" | "uploading" | "done" | "error" | "cancelled";
    targetPath: string;
    error?: string;
}

export type ViewMode = "single" | "scrollable" | "dual";

/** PLAN-0489 T2.1: scheduled-task read DTO (openapi `ScheduledTask`, 17 camelCase fields). */
export type ScheduledTaskStatus =
    | "scheduled"
    | "firing"
    | "missed"
    | "expired"
    | "cancelled"
    | "completed";

/** D-1706 ②: interval is a first-class kind (it was system-only before the contract table). */
export type ScheduledTaskTriggerKind = "delay_once" | "cron" | "interval";

export type ScheduledTaskTargetKind = "session_wakeup" | "job_dispatch";

export type ScheduledTaskMissedReason = "target_gone" | "dispatch_failed" | "overdue_grace";

export interface ScheduledTaskCreatedBy {
    name: string | null;
    type: "human" | "agent";
}

export interface ScheduledTask {
    id: string;
    triggerKind: ScheduledTaskTriggerKind;
    cronExpr: string | null;
    timezone: string;
    targetKind: ScheduledTaskTargetKind;
    targetSessionId: string | null;
    /** Truncated to 120 characters in list items; the detail route returns the full text. */
    prompt: string | null;
    status: ScheduledTaskStatus;
    /**
     * D-1706 ③: null = no scheduled instant (event-triggered rows in stage two). A null row is
     * invisible to the due scan, so the UI must not present it as pending/scheduled-with-a-time.
     */
    nextFireAt: string | null;
    expiresAt: string | null;
    missedCount: number;
    lastMissedAt: string | null;
    missedReason: ScheduledTaskMissedReason | null;
    lastRunId: string | null;
    createdBy: ScheduledTaskCreatedBy;
    createdAt: string | null;
    updatedAt: string | null;
}

export interface ScheduledTaskCreateRequest {
    triggerKind: ScheduledTaskTriggerKind;
    cronExpr?: string;
    timezone?: string;
    targetKind: ScheduledTaskTargetKind;
    targetSessionId?: string;
    prompt?: string;
    payload?: { command: string; args?: string[]; cwd?: string; timeoutSecs?: number };
    /** delay_once only: future ISO-8601 UTC instant within the 7d TTL. */
    at?: string;
    /** interval only: period in seconds, at least 60 (D24-09; CP and the DB CHECK hold the same bound). */
    intervalSeconds?: number;
}

export interface ScheduledTaskListPage {
    workspaceId: string;
    page: number;
    size: number;
    tasks: ScheduledTask[];
}

export interface ScheduledTaskDisposeResult {
    taskId: string;
    status: ScheduledTaskStatus;
    /** false when the task was already cancelled (idempotent remove/delete). */
    changed: boolean;
    task: ScheduledTask;
}

export interface ThemeContext {
    theme: Ref<"light" | "dark">;
    colorMode: Ref<"light" | "dark" | "system">;
    setColorMode: (mode: "light" | "dark" | "system") => void;
}

export const ThemeInjectionKey: InjectionKey<ThemeContext> = Symbol("theme");
