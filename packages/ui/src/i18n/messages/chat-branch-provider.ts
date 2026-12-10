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
        branchCreateFailed: "创建分支失败，请重试",
        branchLoadFailed: "无法加载对话分支，暂时无法发送消息；请刷新页面后重试",
        // PLAN-0663 M2/T2.1：审批过期是终态——弹窗关闭，用非模态提示告知（不再要求用户点）。
        approvalExpiredNotice: "这条审批已过期，已自动关闭；如需继续请重新发起。",
        providerAutoBound: "已补齐智能体默认模型：{agent} · {model}",
        failedSendTarget: "连接：{connection} · 模型：{model}",
        providerBindingGuideTitle: "需要补全模型配置",
        providerBindingGuideProviderRequired: "发送给「{agent}」前，需要先选定{missing}。",
        providerBindingGuideMissingDefaultModel: "可用的默认模型",
        providerBindingGuideRetry: "补齐并重试",
        providerBindingGuideSettings: "去模型设置",
        providerBindingGuideUnknownAgent: "未知智能体",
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
        branchCreateFailed: "Failed to create branch; please retry",
        branchLoadFailed:
            "Branches could not be loaded, so chat is temporarily unavailable; refresh the page and retry.",
        // PLAN-0663 M2/T2.1: an expired approval is terminal — the modal closes and a
        // non-modal notice explains it instead of asking for a decision that cannot be taken.
        approvalExpiredNotice:
            "This approval request expired and was closed automatically; start it again if you still need it.",
        providerAutoBound: "Agent default model completed: {agent} · {model}",
        failedSendTarget: "Connection: {connection} · Model: {model}",
        providerBindingGuideTitle: "Complete the model configuration",
        providerBindingGuideProviderRequired: "Before sending to “{agent}”, choose {missing}.",
        providerBindingGuideMissingDefaultModel: "a usable default model",
        providerBindingGuideRetry: "Fill and retry",
        providerBindingGuideSettings: "Open model settings",
        providerBindingGuideUnknownAgent: "Unknown agent",
        thinking: "Thinking...",
        error: "Failed to send",
        stop: "Stop generating",
    },
};
