/**
 * task-1062 · chat 域分片（根键 `chat`），属 工具拒绝、作业输出与取消。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        /*
         * PLAN-0649：拒绝态展示。原因码 → 文案的唯一映射在
         * `lib/errorMessages.ts#toolRefusalCopyKey`（未映射码回落到通用文案 + 原码，B5 裁定）；
         * 文案里不出现配额数字（B4 裁定）。
         */
        toolRefusedTitle: "该调用被拒绝，未执行",
        toolRefusedGeneric: "该工具调用被拒绝，未产生执行",
        toolRefusedCodeLabel: "原因码：",
        toolRefusedHint: "可以调整任务范围或稍后重试；原样重试同一请求通常仍会被拒",
        toolRefusalDelegationLimit: "委托预算已用尽：这次没有再派子任务",
        toolRefusalDelegationPolicy: "委托策略当前不可用，本次没有派子任务",
        toolRefusalSpawnFailed: "派发子任务时出错，本次没有产生子任务",
        toolRefusalAcquireFailed: "获取凭据时出错，本次没有取到凭据",
        // task-54：给「被拒绝」一个能照着做的出口。两段分开——先讲这次为何被拒，
        // 再讲去哪改、改完什么时候生效（下次运行生效；同一轮不回溯）。
        toolRefusalGrantDenied: "当前智能体没有执行这个工具所需的权限，本次调用没有执行。",
        toolRefusalGrantDeniedHint:
            "到「工作区 → 成员与智能体」为这个智能体授予所需权限：改完的下一次运行会生效；" +
            "如果该会话为该成员单独收窄过权限，请在那里一并放宽，或在新会话继续",
        toolGrantContext: "工具：{tool}",
        jobOutputTitle: "后台任务输出",
        jobOutputLoad: "查看输出",
        jobOutputReload: "重新加载",
        jobOutputMore: "加载更多",
        jobOutputEmpty: "（暂无输出）",
        jobOutputTruncated: "输出已达 1MB 上限，仅保留开头部分",
        jobOutputLost: "任务输出已不可用（容器已销毁）",
        jobOutputExpired: "任务输出已过期（TTL 清理）",
        jobOutputUnavailable: "执行服务暂不可达，请稍后重试",
        jobOutputLoadFailed: "加载任务输出失败",
        jobCancelButton: "取消这个任务",
        jobCancelHint: "取消仅终止该任务，不影响本轮对话",
        jobCancelConfirmHint: "确认取消？该任务（{jobId}）的输出将保留，回合继续。",
        jobCancelConfirm: "确认取消",
        jobCancelBack: "返回",
        jobCancelPending: "取消中…",
        jobCancelDone: "已取消：该任务已终止；本轮对话继续。",
        jobCancelOrphaned: "该任务已失联，档案已按丢失归档。",
        jobCancelFailed: "取消任务失败",
        jobCancelUnconfirmed: "取消未确认：进程可能仍在运行，可稍后重试",
        jobCancelUnavailable: "执行服务暂不可达，请稍后重试",
        jobStatus: {
            running: "运行中",
            succeeded: "成功",
            cancelled: "已取消",
            timeout: "超时",
            orphaned: "失联",
        },
    },
    en: {
        /* PLAN-0649: refusal copy; the code→copy map lives in `lib/errorMessages.ts`. */
        toolRefusedTitle: "This call was refused and never ran",
        toolRefusedGeneric: "The tool call was refused; nothing was executed",
        toolRefusedCodeLabel: "Reason code:",
        toolRefusedHint:
            "Adjust the task or retry later; retrying the same request verbatim will usually be refused again",
        toolRefusalDelegationLimit:
            "The delegation budget is exhausted, so no child task was spawned",
        toolRefusalDelegationPolicy:
            "The delegation policy is unavailable, so no child task was spawned",
        toolRefusalSpawnFailed: "Spawning the child task failed, so no child task was created",
        toolRefusalAcquireFailed: "Fetching the credential failed, so no credential was delivered",
        toolRefusalGrantDenied:
            "The current agent lacks the permission this tool needs, so the call did not run.",
        toolRefusalGrantDeniedHint:
            'Enable the needed permission under "Workspace → Members & Agents"; the next run picks it up. ' +
            "If this session narrowed that member's permissions, widen them there too, or continue in a new session",
        toolGrantContext: "Tool: {tool}",
        jobOutputTitle: "Background task output",
        jobOutputLoad: "View output",
        jobOutputReload: "Reload",
        jobOutputMore: "Load more",
        jobOutputEmpty: "(no output yet)",
        jobOutputTruncated: "Output reached the 1 MiB cap; only the beginning is kept",
        jobOutputLost: "Task output is no longer available (container destroyed)",
        jobOutputExpired: "Task output expired (cleaned after TTL)",
        jobOutputUnavailable: "Execution service is temporarily unavailable; try again later",
        jobOutputLoadFailed: "Failed to load the task output",
        jobCancelButton: "Cancel this task",
        jobCancelHint: "Only this task is terminated; the chat continues",
        jobCancelConfirmHint:
            "Cancel this task ({jobId})? Its output is kept and the turn continues.",
        jobCancelConfirm: "Confirm cancel",
        jobCancelBack: "Back",
        jobCancelPending: "Cancelling…",
        jobCancelDone: "Cancelled: the task was terminated; this chat continues.",
        jobCancelOrphaned: "The task is gone; its record was archived as disconnected.",
        jobCancelFailed: "Failed to cancel the task",
        jobCancelUnconfirmed:
            "Cancellation unconfirmed: the process may still be running; retry later",
        jobCancelUnavailable: "Execution service is temporarily unavailable; try again later",
        jobStatus: {
            running: "Running",
            succeeded: "Succeeded",
            cancelled: "Cancelled",
            timeout: "Timeout",
            orphaned: "Orphaned",
        },
    },
};
