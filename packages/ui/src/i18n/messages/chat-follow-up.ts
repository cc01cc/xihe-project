/**
 * task-1062 · chat 域分片（根键 `chat`），属 composer 元信息与 follow-up 队列。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        // task-135：composer 第 3 层元信息行（轮/步/tok-s、token 用量、缓存命中）。
        composerMeta: {
            // task-941（R68）：chip 是当前生效模型，不是收件人维度。
            model: "模型",
            // task-941（R68）：TO/CC 与模型正交 —— 收件人决定谁读，不改变谁作答。
            modelPrimaryHint: "本会话使用该模型；TO/CC 决定谁来读，不改变模型。",
            modelChangeHint: "点此打开模型设置",
            rounds: "轮 {value}",
            steps: "步 {value}",
            speed: "{value} tok/s",
            tokens: "{used} / {limit}",
            cacheHit: "缓存命中 {percent}",
            // task-140：来源三档与 CP ChatModelResolutionService 同序；task-1366 改名。
            modelSourceSession: "会话设置",
            modelSourcePrincipal: "智能体默认",
            modelSourceProfile: "全局配置",
            modelSourceNone: "无可用来源",
            modelMultiResponder: "本次将使用 {count} 个模型",
            modelMultiResponderHint: "本次将使用 {count} 个：{names}",
            modelSourceHint: "来源：{source} · {model}",
            modelSourceResolving: "正在判定模型来源…",
            modelSourceUnknown: "来源未知",
            modelSourceUnknownHint:
                "名册或主体默认读取失败，UI 无法判定来源；这只表示「读不到」，不代表没有来源。",
            modelOutOfCatalogBadge: "本地清单未发现",
            modelOutOfCatalogHint:
                "本地模型清单里没有它；发送方式仍以来源为准，清单只用于候选项与角标。",
            modelNoConnection: "未配置模型连接 · 去配置",
            modelNoConnectionHint: "实例还没有模型连接；先创建连接并完成验证。",
            modelConnectionUnready: "连接未就绪（缺密钥/未验证）· 去处理",
            modelConnectionUnreadyHint:
                "已有模型连接，但没有连接处于就绪（READY）状态；补齐密钥或完成验证。",
            modelIntent: "模型意图",
            modelIntentNoConnection: "连接未配置",
            modelIntentUnready: "连接未就绪",
            modelIntentUnknown: "连接状态未知",
            modelAgentUnbound: "智能体未绑定模型 · 为它选一个",
            modelAgentUnboundHint:
                "模型连接已就绪，但当前智能体没有绑定模型；为该智能体选择一个模型。",
            modelConnectionUnknown: "模型连接状态未知 · 去查看",
            modelConnectionUnknownHint: "模型连接列表读取失败；先打开设置确认连接状态。",
        },
        followUpQueueTitle: "接下来",
        followUpCount: "{count} / {capacity} 项未结束",
        followUpEnqueue: "排队发送",
        followUpEnqueuing: "加入中…",
        followUpPlaceholder: "添加到当前会话的后续队列…",
        followUpComposerNotice: "这条内容将在当前回合之后执行。",
        followUpQueuedNotice: "新内容会排到已有队列之后；当前没有运行中的回合。",
        followUpPausedNotice: "新内容仍追加到队尾，不会绕过暂停中的任务。",
        followUpFullNotice: "队列已满；撤回一项或等待已排任务完成。草稿会保留。",
        followUpQueueLoadFailed: "读取后续队列失败",
        followUpQueueFailed: "后续队列操作失败",
        followUpQueued: "已加入后续队列",
        followUpAlreadyQueued: "此条此前已提交，未新建",
        sseNotConnected: "消息未发送：实时连接未建立",
        sseNotConnectedHint: "请再点一次发送，客户端会自动重连。",
        sessionStreamReconnecting: "正在重连会话流",
        sessionStreamDisconnected: "会话流已断开",
        sessionStreamDisconnectedHint: "实时更新已暂停；重连只恢复本会话流。",
        sessionStreamReconnect: "重连会话流",
        followUpWithdrawn: "已从后续队列撤回",
        followUpContinued: "后续队列已继续",
        followUpContinue: "继续剩余队列",
        followUpContinuing: "继续中…",
        followUpWithdraw: "撤回",
        followUpWithdrawing: "撤回中…",
        followUpWithdrawItem: "撤回第 {sequence} 项",
        followUpCapacityNote: "硬上限 {capacity} 项",
        followUpExecutionNote:
            "已绑定会话使用当前配置；未绑定会话使用提交时模型，分支（Branch）与附件按入队时固定",
        followUpStatusQueued: "排队中",
        followUpStatusWaiting: "等待前一项",
        followUpStatusRunning: "正在运行",
        followUpStatusPaused: "暂停中",
        followUpStatusCompleted: "已完成",
        followUpStatusCancelled: "已取消",
        followUpStatusFailed: "执行失败",
        followUpStatusAmbiguous: "结果不确定",
        followUpStatusWithdrawn: "已撤回",
        followUpPausedCancelled: "队列暂停 · 前序回合已取消。继续会按原顺序运行剩余项。",
        followUpPausedAmbiguous: "队列暂停 · 前序回合结果不确定。确认后可继续剩余队列。",
        followUpPausedAttachment: "队列暂停 · 某个附件已不可用。修复后可继续剩余队列。",
        followUpPausedBranch: "队列暂停 · 目标分支（Branch）已不可用。切回有效分支后可继续。",
        followUpPausedStale: "队列暂停 · 会话绑定或子回合状态已变化，请检查后再继续。",
        followUpPausedGeneric: "队列暂停 · 检查前序回合后可继续整个先进先出（FIFO）队列。",
        followUpContentUnavailable: "内容已由对话记录承载",
    },
    en: {
        // task-135: composer layer 3 meta row (rounds/steps/tok-s, token usage, cache hit).
        composerMeta: {
            // task-941 (R68): this chip names the effective model — not the recipients.
            model: "Model",
            // task-941 (R68): TO/CC are orthogonal — recipients decide who reads, not who answers.
            modelPrimaryHint:
                "This session uses this model; TO/CC decide who reads it, not which model is used.",
            modelChangeHint: "Click to open model settings",
            rounds: "rounds {value}",
            steps: "steps {value}",
            speed: "{value} tok/s",
            tokens: "{used} / {limit}",
            cacheHit: "cache hit {percent}",
            // task-140: source order mirrors CP ChatModelResolutionService; task-1366 renames.
            modelSourceSession: "session settings",
            modelSourcePrincipal: "Agent default",
            modelSourceProfile: "global profile",
            modelSourceNone: "no source",
            modelMultiResponder: "{count} models will be used",
            modelMultiResponderHint:
                "{count} will be used: {names} (each resolved from its own session settings)",
            modelSourceHint: "Source: {source} · {model}",
            modelSourceResolving: "Resolving the model source…",
            modelSourceUnknown: "source unknown",
            modelSourceUnknownHint:
                'The roster or the agent default could not be read, so the UI cannot tell the source; this only means "unreadable", not "no source".',
            modelOutOfCatalogBadge: "not in local catalog",
            modelOutOfCatalogHint:
                "The local model catalog does not list it; the source still decides what is sent — the catalog only feeds candidates and this badge.",
            modelNoConnection: "No model connection configured · Set one up",
            modelNoConnectionHint:
                "The instance has no model connection yet; create and verify one first.",
            modelConnectionUnready: "Connection not ready (missing key or unverified) · Fix it",
            modelConnectionUnreadyHint:
                "Model connections exist, but no connection is READY; add the key or finish verification.",
            modelIntent: "Model intent",
            modelIntentNoConnection: "no connection configured",
            modelIntentUnready: "connection not ready",
            modelIntentUnknown: "connection status unknown",
            modelAgentUnbound: "Agent has no model bound · Choose one for it",
            modelAgentUnboundHint:
                "A model connection is ready, but this agent has no model bound; choose one for it.",
            modelConnectionUnknown: "Model connection status unknown · Review",
            modelConnectionUnknownHint:
                "The model connection list could not be read; open settings to confirm its state.",
        },
        followUpQueueTitle: "Up next",
        followUpCount: "{count} / {capacity} unfinished",
        followUpEnqueue: "Queue message",
        followUpEnqueuing: "Queueing…",
        followUpPlaceholder: "Add a follow-up to this session…",
        followUpComposerNotice: "This message will run after the current ChatRun.",
        followUpQueuedNotice:
            "New messages join the existing queue; no ChatRun is active right now.",
        followUpPausedNotice: "New messages join the tail; paused items are not bypassed.",
        followUpFullNotice: "Queue full. Withdraw an item or wait; your draft will remain.",
        followUpQueueLoadFailed: "Could not load the Follow-up queue",
        followUpQueueFailed: "Follow-up queue action failed",
        followUpQueued: "Added to the Follow-up queue",
        followUpAlreadyQueued: "This Follow-up was already submitted; nothing new was queued",
        sseNotConnected: "Message not sent: the live connection is not established",
        sseNotConnectedHint: "Send again — the client retries the connection automatically.",
        sessionStreamReconnecting: "Reconnecting the session stream",
        sessionStreamDisconnected: "Session stream disconnected",
        sessionStreamDisconnectedHint:
            "Live updates are paused. Reconnecting restores this session stream only.",
        sessionStreamReconnect: "Reconnect session stream",
        followUpWithdrawn: "Removed from the Follow-up queue",
        followUpContinued: "Follow-up queue resumed",
        followUpContinue: "Continue remaining queue",
        followUpContinuing: "Continuing…",
        followUpWithdraw: "Withdraw",
        followUpWithdrawing: "Withdrawing…",
        followUpWithdrawItem: "Withdraw item {sequence}",
        followUpCapacityNote: "Hard limit: {capacity} items",
        followUpExecutionNote:
            "Bound Sessions use current settings; unbound Sessions retain the submitted model. Branch and files are fixed when queued",
        followUpStatusQueued: "Queued",
        followUpStatusWaiting: "Waiting for previous item",
        followUpStatusRunning: "Running",
        followUpStatusPaused: "Paused",
        followUpStatusCompleted: "Completed",
        followUpStatusCancelled: "Cancelled",
        followUpStatusFailed: "Failed",
        followUpStatusAmbiguous: "Outcome uncertain",
        followUpStatusWithdrawn: "Withdrawn",
        followUpPausedCancelled:
            "Queue paused · the previous turn was cancelled. Continue to resume FIFO order.",
        followUpPausedAmbiguous:
            "Queue paused · the previous turn has an uncertain outcome. Confirm to continue.",
        followUpPausedAttachment:
            "Queue paused · an attachment is unavailable. Fix it before continuing.",
        followUpPausedBranch:
            "Queue paused · the target Branch is unavailable. Select a valid Branch to continue.",
        followUpPausedStale:
            "Queue paused · Session binding or child run state changed. Review before continuing.",
        followUpPausedGeneric: "Queue paused · review the previous turn before continuing FIFO.",
        followUpContentUnavailable: "Content is available in the chat history",
    },
};
