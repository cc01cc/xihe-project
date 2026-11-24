/**
 * 工作区环境页的枚举文案（task-1069 从 `pages/WorkspaceEnvironmentView.vue` 逐字搬移）。
 *
 * <p>**为什么单独成文件**：原视图 1,285 行越了 file-size error 线（卡面 task-1069 判据 1 要求
 * ≤500 行 / ≤24,000 B）。这一批键表与映射函数是**纯查表**、不持有任何响应式状态，
 * 是三个天然可切的单元里职责最清楚的一个：搬出去之后视图只剩「取数 + 编排」。</p>
 *
 * <p>**`t` 为什么是注入而不是 import**：沿用原文件的口径 —— 枚举文案必须**在调用时求值**
 * （原注释引 `task-47` 的教训：把 `t()` 的返回值存进常量会让界面冻结在挂载时的语言）。
 * 所以这里导出的是 `createEnvironmentLabels(t)` 工厂，每次调用现取词，不做模块级缓存。</p>
 *
 * <p>值域出处不变：`openapi.yaml` 的 `WorkspaceJob`（`status` `:8055`、`cancelReason` `:8060`、
 * `cleanupStatus` `:8065`）、`executionMode` `:8740`、`capability.maturity` `:8876`、
 * `job.source`/`job.scope` `:8751`/`:8752`。完整的 `Record<…>`（非 `Partial`）保留：
 * 契约加枚举值而这里没跟随时 `vue-tsc` 直接红。</p>
 */
import type {
    WorkspaceBackendMaturity,
    WorkspaceExecutionMode,
    WorkspaceJobCancelReason,
    WorkspaceJobCleanupStatus,
    WorkspaceJobScope,
    WorkspaceJobSource,
    WorkspaceJobStatus,
} from "../../../types";
import { humanizeErrorCode } from "../../../lib/errorMessages";

/** 渲染期求值的翻译入口（`vue-i18n` 的 `t` 够用，这里只声明用到的形态）。 */
export type Translate = (key: string, named?: Record<string, unknown>) => string;

/** 环境/运行时状态的样式与恢复提示键（原视图 `STATUS_META`）。 */
export const STATUS_META: Record<string, { cls: string; recoveryKey: string }> = {
    ready: {
        cls: "border-emerald-500/40 text-emerald-700 dark:text-emerald-300",
        recoveryKey: "workspace.environmentRecovery.ready",
    },
    materializing: {
        cls: "border-sky-500/40 text-sky-700 dark:text-sky-300",
        recoveryKey: "workspace.environmentRecovery.materializing",
    },
    // PLAN-0345: explicit 6-state entries — paused/stopped/destroying must not
    // fall into the unknown fallback (T3.1 UI assertion).
    paused: {
        cls: "border-sky-500/40 text-sky-700 dark:text-sky-300",
        recoveryKey: "workspace.environmentRecovery.paused",
    },
    stopped: {
        cls: "border-amber-500/40 text-amber-700 dark:text-amber-300",
        recoveryKey: "workspace.environmentRecovery.stopped",
    },
    destroying: {
        cls: "border-red-500/40 text-red-700 dark:text-red-300",
        recoveryKey: "workspace.environmentRecovery.destroying",
    },
    degraded: {
        cls: "border-amber-500/40 text-amber-700 dark:text-amber-300",
        recoveryKey: "workspace.environmentRecovery.degraded",
    },
    blocked: {
        cls: "border-red-500/40 text-red-700 dark:text-red-300",
        recoveryKey: "workspace.environmentRecovery.blocked",
    },
    stale: {
        cls: "border-amber-500/40 text-amber-700 dark:text-amber-300",
        recoveryKey: "workspace.environmentRecovery.stale",
    },
    unbound: {
        cls: "border-amber-500/40 text-amber-700 dark:text-amber-300",
        recoveryKey: "workspace.environmentRecovery.unbound",
    },
    pending: {
        cls: "border-amber-500/40 text-amber-700 dark:text-amber-300",
        recoveryKey: "workspace.environmentRecovery.pending",
    },
};

/** 值不在词表里（含缺失）时的兜底 —— 与状态徽标同一条「人话 + data-value 留原值」口径。 */
export const FALLBACK_STATUS_META = {
    cls: "border-amber-500/40 text-amber-700 dark:text-amber-300",
    recoveryKey: "workspace.environmentRecovery.unknown",
} as const;

/** PLAN-0551: direct_attach 只在 MXC 与 host 之间切换；managed_import 固定 docker。 */
export const DIRECT_ATTACH_EXECUTION_MODES = ["windows-mxc", "windows-host"] as const;

/** 已结束态（task-49：终态才谈取消原因，非终态才谈清理状态）。 */
export const TERMINAL_JOB_STATUSES: ReadonlySet<string> = new Set([
    "succeeded",
    "cancelled",
    "timeout",
    "orphaned",
    "interrupted",
]);

/**
 * task-49：三张 Job 键表的值域与 `docs/api/openapi.yaml` 的 `WorkspaceJob` 逐项一致
 * （`status` yaml `:8055`、`cancelReason` `:8060`、`cleanupStatus` `:8065`）。
 *
 * **supersede（2026-11-15，task-59 / D-1442）**：原「未知值回落 wire 原值」已收回 ——
 * 它与「页面上不得出现 wire 标识符」直接冲突（原值透传就是本缺陷本体）。新口径：
 * **可见文本走 `…Unknown` 文案，原值只进 `title`/`data-value` 属性**。
 */
const JOB_STATUS_KEY: Record<WorkspaceJobStatus, string> = {
    pending: "workspace.environmentJobStatus.pending",
    running: "workspace.environmentJobStatus.running",
    succeeded: "workspace.environmentJobStatus.succeeded",
    cancelled: "workspace.environmentJobStatus.cancelled",
    timeout: "workspace.environmentJobStatus.timeout",
    orphaned: "workspace.environmentJobStatus.orphaned",
    interrupted: "workspace.environmentJobStatus.interrupted",
};

const JOB_CANCEL_REASON_KEY: Record<WorkspaceJobCancelReason, string> = {
    user_cancel: "workspace.environmentJobCancelReason.userCancel",
    scope_run_end: "workspace.environmentJobCancelReason.scopeRunEnd",
    scope_session_stop: "workspace.environmentJobCancelReason.scopeSessionStop",
    workspace_destroy: "workspace.environmentJobCancelReason.workspaceDestroy",
    runtime_restart: "workspace.environmentJobCancelReason.runtimeRestart",
    destroy_orphan: "workspace.environmentJobCancelReason.destroyOrphan",
    job_missing: "workspace.environmentJobCancelReason.jobMissing",
};

const JOB_CLEANUP_STATUS_KEY: Record<WorkspaceJobCleanupStatus, string> = {
    not_started: "workspace.environmentJobCleanupStatus.notStarted",
    running: "workspace.environmentJobCleanupStatus.running",
    completed: "workspace.environmentJobCleanupStatus.completed",
    failed: "workspace.environmentJobCleanupStatus.failed",
};

/**
 * task-59：**枚举 → 人话 + 未知兜底**的统一落点（`storageBackendLabel`/`storageModeLabel`
 * 与其余枚举字段共用同一条规则，不另立词表）。
 */
const STATUS_LABEL_KEY: Record<string, string> = {
    ready: "workspace.environmentStatus.ready",
    materializing: "workspace.environmentStatus.materializing",
    paused: "workspace.environmentStatus.paused",
    stopped: "workspace.environmentStatus.stopped",
    destroying: "workspace.environmentStatus.destroying",
    degraded: "workspace.environmentStatus.degraded",
    blocked: "workspace.environmentStatus.blocked",
    stale: "workspace.environmentStatus.stale",
    unbound: "workspace.environmentStatus.unbound",
    pending: "workspace.environmentStatus.pending",
    // task-53 item 2：executionSpec.status 与上面 10 个**不是同一个值域** —— 它由 CP
    // WorkspaceEnvironmentController:128 给出，闭集只有 assigned / unassigned。
    // 原先它复用同一条 statusLabel() ⇒ 两个值都不在表里 ⇒ 一律落到「未知状态」，
    // 于是同页出现「执行配置：未知状态」与「能力探测：稳定/可用」两个矛盾结论。
    // 这不是「真未知」（CP 明明给了值），是**映射缺口**；补上这两个值即消解矛盾。
    assigned: "workspace.environmentStatus.assigned",
    unassigned: "workspace.environmentStatus.unassigned",
};

/** 执行模式闭集（`openapi.yaml:8740` 的 enum）—— 连字符值不是蛇形，光靠蛇形正则抓不到。 */
const EXECUTION_MODE_LABEL_KEY: Record<WorkspaceExecutionMode, string> = {
    docker: "workspace.environmentExecutionMode.docker",
    "windows-mxc": "workspace.environmentExecutionMode.windowsMxc",
    "windows-host": "workspace.environmentExecutionMode.windowsHost",
};

/** 后端成熟度闭集（`openapi.yaml:8876` `maturity: enum [stable, experimental]`）。 */
const MATURITY_LABEL_KEY: Record<WorkspaceBackendMaturity, string> = {
    stable: "workspace.environmentMaturity.stable",
    preview: "workspace.environmentMaturity.preview",
    experimental: "workspace.environmentMaturity.experimental",
};

/** Job 发起方闭集（`openapi.yaml:8751`）—— 契约是 enum，UI 类型 task-59 同步收窄。 */
const JOB_SOURCE_LABEL_KEY: Record<WorkspaceJobSource, string> = {
    ui: "workspace.environmentJobSource.ui",
    agent: "workspace.environmentJobSource.agent",
    runtime: "workspace.environmentJobSource.runtime",
    system: "workspace.environmentJobSource.system",
    mcp: "workspace.environmentJobSource.mcp",
    scheduled: "workspace.environmentJobSource.scheduled",
};

/** Job 作用域闭集（`openapi.yaml:8752`）。 */
const JOB_SCOPE_LABEL_KEY: Record<WorkspaceJobScope, string> = {
    run: "workspace.environmentJobScope.run",
    session: "workspace.environmentJobScope.session",
    workspace: "workspace.environmentJobScope.workspace",
};

/**
 * task-46：`storageBackend` 在契约里是自由字符串（openapi `WorkspaceEnvironment.storageBackend`
 * `{type: string}`，实现只有 `host_directory` —— CP V1__init_schema.sql:61 的 CHECK 只允许它）；
 * `storageMode` 是 enum `direct_attach|managed_import`。
 * ⇒ 一律走标签映射，未知值回落「未知」类文案，**绝不**把原值透传给用户。
 */
function storageBackendLabel(t: Translate, value: string): string {
    switch (value) {
        case "host_directory":
            return t("workspace.hostDirectory");
        default:
            return value
                ? t("workspace.environmentBackendUnknown")
                : t("workspace.environmentValueNone");
    }
}

function storageModeLabel(t: Translate, value: string): string {
    switch (value) {
        case "direct_attach":
            return t("workspace.directAttach");
        case "managed_import":
            return t("workspace.managedImport");
        default:
            return value
                ? t("workspace.environmentStorageModeUnknown")
                : t("workspace.environmentValueNone");
    }
}

/**
 * task-57：**签名放宽到可空 + 单点兜底**。
 *
 * <p>三处调用（环境状态 / 执行配置快照 / 运行时状态）都在**渲染期**执行。类型上这些字段必填，
 * 但值来自服务端响应，CP 旧版本或半初始化状态可能给 `null`/`undefined` ⇒ 原实现
 * `value.trim()` 直接抛 TypeError，变成渲染期的 unhandled rejection
 * （整块视图渲染中断，用户看到的是空白而不是「未知状态」）。</p>
 *
 * <p>兜底**只写在这里一处**，不在三个调用点各写一遍 `?? ""`：把「未探测 / 未给值」收敛到
 * 单一判断点。值不落词表（含空串）时返回 `environmentStatusUnknown`，与「值不认识」同一出口：
 * 两者对用户是同一件事（这一格没有可读状态），区分放在 `data-value` 属性上。</p>
 */
function statusLabel(t: Translate, value: string | null | undefined): string {
    const key = STATUS_LABEL_KEY[typeof value === "string" ? value.trim().toLowerCase() : ""];
    return key ? t(key) : t("workspace.environmentStatusUnknown");
}

/**
 * task-57 / DSD-1476：按状态取徽标样式与恢复提示，未知/缺失走同一条兜底。
 * 大小写与首尾空白归一，与原视图 `statusMeta` computed 内的处理一致。
 */
export function statusMetaFor(status: string | null | undefined) {
    const s = String(status ?? "unknown").toLowerCase();
    return STATUS_META[s] ?? FALLBACK_STATUS_META;
}

/** 视图侧用的环境页文案集合（`t` 由调用方注入，保持渲染期求值）。 */
function releaseReasonLabel(t: Translate, reason: string | null | undefined): string {
    switch (reason) {
        case "USER_RELEASED":
            return t("workspace.releaseReasonUserReleased");
        case "AUTO_EVICT":
            return t("workspace.releaseReasonAutoEvict");
        case "DESTROYED":
            return t("workspace.releaseReasonDestroyed");
        case "CLEANUP_FAILED":
            return t("workspace.releaseReasonCleanupFailed");
        case "RUNTIME_UNAVAILABLE":
            return t("workspace.releaseReasonUnavailable");
        default:
            // task-59：原值不再直出（见上方 supersede）；空值与非空未知值都走兜底文案。
            return t("workspace.releaseReasonUnknown");
    }
}

function jobStatusLabel(t: Translate, status: string): string {
    const key = JOB_STATUS_KEY[status as WorkspaceJobStatus];
    return key ? t(key) : t("workspace.environmentJobStatusUnknown");
}

function jobCancelReasonLabel(t: Translate, reason: string): string {
    const key = JOB_CANCEL_REASON_KEY[reason as WorkspaceJobCancelReason];
    return key ? t(key) : t("workspace.environmentJobCancelReasonUnknown");
}

function jobCleanupStatusLabel(t: Translate, status: string): string {
    const key = JOB_CLEANUP_STATUS_KEY[status as WorkspaceJobCleanupStatus];
    return key ? t(key) : t("workspace.environmentJobCleanupStatusUnknown");
}

/** `jobDetailText` 只用到这三项，声明成本地结构类型以免把整个 `WorkspaceJob` 拖进依赖面。 */
export type EnvironmentJobDetailInput = {
    status: string;
    cancelReason?: string | null;
    cleanupStatus?: string | null;
};

/**
 * One line of secondary job detail: terminal jobs surface `cancelReason`,
 * non-terminal jobs surface `cleanupStatus` once cleanup has actually started.
 */
function jobDetailText(t: Translate, job: EnvironmentJobDetailInput): string {
    const parts: string[] = [];
    if (TERMINAL_JOB_STATUSES.has(job.status)) {
        if (job.cancelReason) parts.push(jobCancelReasonLabel(t, job.cancelReason));
    } else if (job.cleanupStatus && job.cleanupStatus !== "not_started") {
        parts.push(jobCleanupStatusLabel(t, job.cleanupStatus));
    }
    return parts.join(" · ");
}

function jobErrorText(job: { errorCode?: string | null }): string {
    return job.errorCode ? humanizeErrorCode(job.errorCode) : "";
}

function executionModeLabel(t: Translate, value: string): string {
    const key = EXECUTION_MODE_LABEL_KEY[value as WorkspaceExecutionMode];
    return key ? t(key) : t("workspace.environmentExecutionModeUnknown");
}

function maturityLabel(t: Translate, value: string): string {
    const key = MATURITY_LABEL_KEY[value as WorkspaceBackendMaturity];
    return key ? t(key) : t("workspace.environmentMaturityUnknown");
}

function jobSourceLabel(t: Translate, value: string): string {
    const key = JOB_SOURCE_LABEL_KEY[value as WorkspaceJobSource];
    return key ? t(key) : t("workspace.environmentJobSourceUnknown");
}

function jobScopeLabel(t: Translate, value: string): string {
    const key = JOB_SCOPE_LABEL_KEY[value as WorkspaceJobScope];
    return key ? t(key) : t("workspace.environmentJobScopeUnknown");
}

/**
 * 视图侧用的环境页文案集合。返回**普通对象**（无 `this`），所以调用方可以解构使用：
 * `const { statusLabel } = createEnvironmentLabels(t)`。
 */
export function createEnvironmentLabels(t: Translate) {
    return {
        releaseReasonLabel: (reason: string | null | undefined) => releaseReasonLabel(t, reason),
        jobStatusLabel: (status: string) => jobStatusLabel(t, status),
        jobCancelReasonLabel: (reason: string) => jobCancelReasonLabel(t, reason),
        jobCleanupStatusLabel: (status: string) => jobCleanupStatusLabel(t, status),
        isTerminalJob: (status: string) => TERMINAL_JOB_STATUSES.has(status),
        jobDetailText: (job: EnvironmentJobDetailInput) => jobDetailText(t, job),
        jobErrorText,
        storageBackendLabel: (value: string) => storageBackendLabel(t, value),
        storageModeLabel: (value: string) => storageModeLabel(t, value),
        statusLabel: (value: string | null | undefined) => statusLabel(t, value),
        executionModeLabel: (value: string) => executionModeLabel(t, value),
        maturityLabel: (value: string) => maturityLabel(t, value),
        jobSourceLabel: (value: string) => jobSourceLabel(t, value),
        jobScopeLabel: (value: string) => jobScopeLabel(t, value),
    };
}

export type EnvironmentLabels = ReturnType<typeof createEnvironmentLabels>;
