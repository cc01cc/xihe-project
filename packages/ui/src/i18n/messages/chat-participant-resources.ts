/**
 * task-1062 · chat 域分片（根键 `chat`），属 参与者/资源/压缩与审批分类。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        contextSourcesTitle: "上下文源",
        contextSourcesToggle: "切换上下文源摘要",
        contextSourcesLoading: "加载中…",
        contextSourcesError: "源摘要不可用",
        contextSourcesFailed: "读取失败",
        contextSourcesUpdated: "规则已更新（本轮起生效）",
        contextOverflowRetry: "上下文超限，已压缩并重试一次",
        budgetExhaustedTurns: "本次运行已达到轮数上限",
        budgetExhaustedElapsed: "本次运行已达到累计耗时上限",
        budgetExhaustedTokens: "本次运行已达到 Token 上限",
        budgetExhaustedHint: "可在下方输入框继续发送，接续本次会话",
        noProgressReason: "检测到重复或无进展动作，运行已停止",
        streamErrorGeneric: "本次运行未能完成，请重试；若持续失败请查看监控日志",
        streamAmbiguous: "对话流中断，本次结果不确定；可重试或新建会话。",
        ambiguousNoRetry:
            "结果不确定，不能直接重试：这次调用可能已经执行。请先核对上方的执行记录；如需继续，请明确下一步。",
        ambiguousOpenSettings: "检查模型连接",
        ambiguousNewSession: "新建会话再试",
        ambiguousOpenTasks: "回任务页核对结果",
        noRecipient: "这条消息没有发送：本会话还没有智能体收件人。",
        noRecipientHint: "请先在参与者面板添加智能体后再发送。",
        noRecipientToast: "本会话还没有智能体：请先在参与者面板添加智能体后再发送",
        noAgentGreeting: "会话需要至少一个智能体才能收发消息。",
        noAgentHint: "一个会话可接入多个智能体，各自带会话内权限与上下文源。",
        addAgentAction: "添加智能体",
        rebindRequired: "这条消息没有发送成功：会话的模型连接或请求模板还不完整。",
        rebindRequiredHint: "请打开会话设置重新选择连接，保存后再发送。",
        rebindRequiredToast: "会话的模型连接或请求模板不完整：请在会话设置里重新选择连接后再发送",
        principalMissing: "此会话尚未绑定可用的智能体。",
        principalMissingHint:
            "请打开「工作区 → 成员与智能体」绑定一个智能体，或联系工作区管理员；绑定后回来重试原消息。",
        // PLAN-0750 V10 (A1-lite): toast 通道专用（与上面的卡片通道分开），经
        // `errorCopyKey()` 走 key ⇒ 跟随 locale。动作导向：给出可操作路径。
        principalMissingToast:
            "此会话尚未绑定可用的智能体：请在工作区设置 → 智能体管理绑定一个智能体后再发送",
        principalDisabledToast:
            "此会话绑定的智能体已停用：请在工作区设置 → 智能体管理解绑后重新绑定一个可用的智能体",
        // task-102：CP 对「TO 指向自己的行」返回 400 `PARTICIPANT_SELF_TARGET`（`ChatController:743`）。
        // 候选里已经剔掉自己的真人行，这句是**兜底**（直接调 API 的客户端、或名册口径变化后的旧页面）。
        participantSelfTargetToast:
            "不能把通知发给自己：你自己的真人身份已从收件人候选里移除，请改选其他参与者",
        // task-102 邻格：`as` = 自己的真人行且 TO 缺席 ⇒ CP 400 `AS_SELF_WITHOUT_TARGET`
        // （`ChatController:689-705`，task-110）。`as` 候选按 Lead 裁定不动 ⇒ 这条**可达**，必须给文案。
        asSelfWithoutTargetToast:
            "「发送」和「抄送」都空着时，代发身份不能选自己：这条消息没有任何人能作答。请选一个发送对象，或换成别的代发身份",
        resourceExhausted: "{kind}并发已满，约 {seconds} 秒后重试",
        resourceExhaustedNoWait: "{kind}并发已满，请稍后重试",
        resourceExhaustedHint: "也可以在上方模型/连接选择器里换一个连接后再试。",
        resourceKindConnection: "连接",
        resourceKindModel: "模型",
        resourceKindFileWrite: "文件写入",
        resourceKindProcess: "进程",
        resourceKindJob: "任务",
        resourceKindMcp: "MCP 调用",
        resourceKindUnknown: "资源",
        contextCompactionCircuitOpen: "自动压缩已暂停（上下文未见改善）",
        contextCompactionCircuitClosed: "自动压缩已恢复",
        approvalUnclassifiedNotice:
            "未分类工具：默认按 ask 处理，且不能保存会话级或持久规则。仅工作区 OWNER / ADMIN 可分类。",
        approvalClassifyAndAllow: "分类并放行",
        approvalClassifyTitle: "分类工具并放行本次调用",
        approvalClassifyDescription:
            "分类会持久化到当前工作区并影响后续策略判定；本次放行仍然只生效一次。",
        approvalClassifyActionClass: "动作类别",
        approvalClassifyActionClassPlaceholder: "例如 read、write、exec",
        approvalClassifyActionClassRequired: "请输入动作类别。",
        approvalClassifyShape: "工具形态",
        approvalClassifyAuthorityHint:
            "分类权：工作区 OWNER / ADMIN；服务端会校验权限，无权限时分类不会生效。",
        approvalClassifyBack: "返回",
        approvalClassifySubmit: "确认分类并放行一次",
        approvalClassifyFailed: "分类失败，未放行本次调用",
        approvalClassifyRequiresOnce: "未分类工具只能选择「允许一次」。",
        pendingApprovalReopenLabel: "待审批",
        pendingApprovalReopenAction: "查看",
        dispatchQueue: {
            // task-161 / D-1785：排队位置是事实（position = 前面还有几个），不是推导线。
            ahead: "排队等待执行，前面还有 {count} 个",
            jump: "查看",
        },
    },
    en: {
        contextSourcesTitle: "Context sources",
        contextSourcesToggle: "Toggle context source summary",
        contextSourcesLoading: "Loading…",
        contextSourcesError: "Source summary unavailable",
        contextSourcesFailed: "read failed",
        contextSourcesUpdated: "Rules updated (applies this turn)",
        contextOverflowRetry: "Context limit exceeded; compacted and retrying once",
        budgetExhaustedTurns: "This run reached its turn limit",
        budgetExhaustedElapsed: "This run reached its elapsed-time limit",
        budgetExhaustedTokens: "This run reached its token limit",
        budgetExhaustedHint: "Continue in the input below to resume this session",
        noProgressReason: "Repeated or no-progress actions detected; the run was stopped",
        streamErrorGeneric:
            "This run did not finish. Retry; if it keeps failing, check the monitor logs.",
        streamAmbiguous:
            "The conversation stream was interrupted and the outcome is uncertain. Retry or start a new session.",
        ambiguousNoRetry:
            "The outcome is uncertain, so retrying directly is unsafe: this call may already have run. Review the execution record above; if you want to continue, choose the next step explicitly.",
        ambiguousOpenSettings: "Check model connection",
        ambiguousNewSession: "Start a new session",
        ambiguousOpenTasks: "Review results in tasks",
        noRecipient: "This message was not sent: the session has no agent recipient.",
        noRecipientHint: "Add an agent in the participants panel, then send again.",
        noRecipientToast:
            "This session has no agent: add one in the participants panel before sending",
        noAgentGreeting: "A session needs at least one agent to send and receive messages.",
        noAgentHint:
            "A session can hold multiple agents, each with its own session permission and context sources.",
        addAgentAction: "Add agent",
        rebindRequired:
            "This message was not sent: the session's model connection or request template is incomplete.",
        rebindRequiredHint:
            "Open the session settings, choose the connection again, save, then send.",
        rebindRequiredToast:
            "The session's model connection or request template is incomplete: choose the connection again in session settings, then send",
        principalMissing: "This session has no usable agent bound.",
        principalMissingHint:
            "Open Workspace → Members & Agents to bind an agent, or ask a workspace administrator; after binding, come back and retry the original message.",
        // PLAN-0750 V10 (A1-lite): toast-channel copy (separate from the card channel above);
        // resolved through `errorCopyKey()` so it follows the active locale.
        principalMissingToast:
            "This session has no usable agent bound: bind one in Workspace settings → Agent management, then send again",
        principalDisabledToast:
            "The Agent bound to this session is disabled: unbind it in Workspace settings → Agent management, then bind an available one",
        // task-102: CP answers 400 `PARTICIPANT_SELF_TARGET` when TO names your own row (`ChatController:743`).
        // The candidate list already drops your own HUMAN row; this copy is the fallback (direct API callers).
        participantSelfTargetToast:
            "You cannot notify yourself: your own HUMAN identity is no longer offered as a recipient — pick another participant",
        // task-102 neighbour: `as` = your own HUMAN row with no TO target ⇒ CP 400
        // `AS_SELF_WITHOUT_TARGET` (`ChatController:689-705`, task-110). The `as` candidates stay
        // untouched, so this is REACHABLE and needs real copy.
        asSelfWithoutTargetToast:
            "With no send or CC target, the speak-as identity cannot be yourself: nothing could answer. Pick a send target, or choose a different speak-as identity",
        resourceExhausted: "{kind} capacity is full; retry in about {seconds}s",
        resourceExhaustedNoWait: "{kind} capacity is full; try again shortly",
        resourceExhaustedHint:
            "You can also switch to another connection in the model/connection picker above and retry.",
        resourceKindConnection: "Connection",
        resourceKindModel: "Model",
        resourceKindFileWrite: "File write",
        resourceKindProcess: "Process",
        resourceKindJob: "Task",
        resourceKindMcp: "MCP call",
        resourceKindUnknown: "Resource",
        contextCompactionCircuitOpen: "Auto-compaction paused (no improvement seen)",
        contextCompactionCircuitClosed: "Auto-compaction resumed",
        approvalUnclassifiedNotice:
            "Unclassified tool: it defaults to ask and cannot apply session or saved rules. Only a workspace OWNER / ADMIN can classify it.",
        approvalClassifyAndAllow: "Classify and allow",
        approvalClassifyTitle: "Classify the tool and allow this call",
        approvalClassifyDescription:
            "Classification is persisted for the current workspace and affects later policy evaluation; this approval still applies only once.",
        approvalClassifyActionClass: "Action class",
        approvalClassifyActionClassPlaceholder: "e.g. read, write, exec",
        approvalClassifyActionClassRequired: "Enter an action class.",
        approvalClassifyShape: "Tool shape",
        approvalClassifyAuthorityHint:
            "Classification authority: workspace OWNER / ADMIN; the server enforces this and the classification will not apply without it.",
        approvalClassifyBack: "Back",
        approvalClassifySubmit: "Confirm classification and allow once",
        approvalClassifyFailed: "Classification failed; this call was not allowed",
        approvalClassifyRequiresOnce: "Unclassified tools can only be allowed once.",
        pendingApprovalReopenLabel: "Pending approval",
        pendingApprovalReopenAction: "Review",
        dispatchQueue: {
            ahead: "Queued to run — {count} ahead",
            jump: "View",
        },
    },
};
