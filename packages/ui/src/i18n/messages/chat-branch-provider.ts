/**
 * task-1062 · chat 域分片（根键 `chat`），属 分支选择与模型绑定引导。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        branchSelectorLabel: "对话分支",
        branchMainPath: "主路径",
        branchPathOption: "分支",
        branchFromMessage: "从此消息创建分支",
        branchCreated: "分支已创建并切换",
        branchCreateFailed: "创建分支失败",
        branchLoadFailed: "无法加载对话分支，暂时无法发送消息",
        // PLAN-0663 M2/T2.1：审批过期是终态——弹窗关闭，用非模态提示告知（不再要求用户点）。
        approvalExpiredNotice: "这条审批已过期，已自动关闭；如需继续请重新发起。",
        providerAutoBound: "已自动绑定",
        failedSendTarget: "连接：{connection} · 模型：{model}",
        providerBindingGuideTitle: "会话还没有绑定模型连接",
        providerBindingGuideProviderRequired:
            "这个会话还没有可用的默认智能体模型连接。点「自动绑定」按工作区→用户→实例的默认配置补齐，或去设置手动选择。",
        providerBindingGuideProfileConflict:
            "生效的 LLM Provider 配置没有可用连接，无法自动绑定。请前往设置检查 Provider 与连接状态。",
        providerBindingGuideRetry: "自动绑定",
        providerBindingGuideSettings: "去设置",
        thinking: "思考中...",
        error: "发送失败",
        stop: "停止生成",
    },
    en: {
        branchSelectorLabel: "Chat branch",
        branchMainPath: "Main path",
        branchPathOption: "Branch",
        branchFromMessage: "Create branch from this message",
        branchCreated: "Branch created and selected",
        branchCreateFailed: "Failed to create branch",
        branchLoadFailed: "Branches could not be loaded; chat is temporarily unavailable",
        // PLAN-0663 M2/T2.1: an expired approval is terminal — the modal closes and a
        // non-modal notice explains it instead of asking for a decision that cannot be taken.
        approvalExpiredNotice:
            "This approval request expired and was closed automatically; start it again if you still need it.",
        providerAutoBound: "Auto-bound",
        failedSendTarget: "Connection: {connection} · Model: {model}",
        providerBindingGuideTitle: "This session has no model connection yet",
        providerBindingGuideProviderRequired:
            "This session has no usable default-agent model connection yet. Auto-bind from the workspace → user → instance defaults, or pick one in Settings.",
        providerBindingGuideProfileConflict:
            "The effective LLM Provider profile has no usable connection, so auto-binding is impossible. Check the provider and its connections in Settings.",
        providerBindingGuideRetry: "Auto-bind",
        providerBindingGuideSettings: "Open Settings",
        thinking: "Thinking...",
        error: "Failed to send",
        stop: "Stop generating",
    },
};
