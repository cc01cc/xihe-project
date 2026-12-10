/**
 * task-1062 · chat 域分片（根键 `chat`），属 会话标题、消息加载与截断提示。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        titleChat: "对话",
        searchMessages: "搜索消息",
        searchPlaceholder: "搜索消息…",
        deleteMessage: "删除消息",
        approvalDispatchUnknown:
            "需要重试恢复：上一次审批请求没有返回结果。请选择一个决定以重试；系统不会自动发送决定。",
        mobileSheetDescription: "在当前工作区中与智能体对话。工具绑定当前工作区。",
        loadOlder: "加载更早的消息",
        loadingOlder: "正在加载更早的消息…",
        loadOlderFailed: "加载更早的消息失败",
        foldedOlder: "更早的 {count} 条消息已折叠，点击加载",
        expandedLimitReached: "已展开到上限（1500 条）",
        loadMessagesFailed: "加载消息失败，请重试",
        contextTruncationNotice: "本次回答基于被截断的历史（丢弃 {dropped} 条 / 保留 {kept} 条）",
        contextTruncationDismiss: "关闭截断提示",
        // PLAN-0572 / BL-555 G3：持久化 toolCalls 快照被 CP 截断时（MAX_CALLS=200）的提示。
        toolCallsTruncationTitle: "工具调用被截断",
        toolCallsTruncationNotice: "仅显示前 {visible} 条工具调用（共 {total} 条，更早的未持久化）",
        toolCallsTruncationDetail:
            "更早的调用没有持久化到消息上，界面上无法还原；如需完整清单请查看该回合的调用轨迹。",
        toolCallsTruncationTraceHint: "完整调用轨迹（回合）：",
        approvalApplicant: "申请人",
        approvalUnknownApplicant: "未知申请人",
        approvalTarget: "影响目标",
        approvalTechnicalDetails: "技术详情",
        approvalAdvancedOptions: "高级选项",
        approvalStatePending: "待审批",
        approvalStateDispatching: "正在提交决定…",
        approvalStateDecided: "已决定",
        approvalStateApproved: "已允许",
        approvalStateRejected: "已拒绝",
        approvalStateExpired: "已过期",
        approvalStateDispatchUnknown: "等待确认",
        approvalApplicantId: "申请人标识",
        approvalSessionUnavailable: "此操作仅支持允许一次。",
    },
    en: {
        titleChat: "Chat",
        searchMessages: "Search messages",
        searchPlaceholder: "Search messages…",
        deleteMessage: "Delete message",
        approvalDispatchUnknown:
            "Recovery retry required: the previous approval dispatch did not report a result. Choose a decision to retry it; no decision is sent automatically.",
        mobileSheetDescription:
            "Chat with the Agent in the current workspace. Tools are bound to this workspace.",
        loadOlder: "Load earlier messages",
        loadingOlder: "Loading earlier messages…",
        loadOlderFailed: "Failed to load earlier messages",
        foldedOlder: "{count} earlier messages are folded; click to load",
        expandedLimitReached: "Expanded to the limit (1500 messages)",
        loadMessagesFailed: "Failed to load messages; please retry",
        contextTruncationNotice:
            "This answer used a truncated history ({dropped} dropped / {kept} kept)",
        contextTruncationDismiss: "Dismiss truncation notice",
        // PLAN-0572 / BL-555 G3: notice for a persisted toolCalls snapshot cut by CP MAX_CALLS.
        toolCallsTruncationTitle: "Tool calls truncated",
        toolCallsTruncationNotice:
            "Showing the first {visible} tool calls ({total} in total; earlier ones are not persisted)",
        toolCallsTruncationDetail:
            "Earlier calls were not persisted on the message and cannot be restored in the UI; see this turn's trace for the full list.",
        toolCallsTruncationTraceHint: "Full call trace (turn):",
        approvalApplicant: "Applicant",
        approvalUnknownApplicant: "Unknown applicant",
        approvalTarget: "Affected target",
        approvalTechnicalDetails: "Technical details",
        approvalAdvancedOptions: "Advanced options",
        approvalStatePending: "Pending approval",
        approvalStateDispatching: "Submitting decision…",
        approvalStateDecided: "Decided",
        approvalStateApproved: "Allowed",
        approvalStateRejected: "Rejected",
        approvalStateExpired: "Expired",
        approvalStateDispatchUnknown: "Awaiting confirmation",
        approvalApplicantId: "Applicant ID",
        approvalSessionUnavailable: "Only one-time approval is available for this action.",
    },
};
