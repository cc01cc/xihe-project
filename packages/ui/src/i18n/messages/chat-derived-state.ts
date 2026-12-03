/**
 * task-1062 · chat 域分片（根键 `chat`），属 派生会话状态与工具结果卡。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        toolResult: "工具结果",
        derivedStateTitle: "子任务状态",
        derivedStateActive: "进行中的子任务",
        derivedStateTerminal: "已结束的子任务",
        derivedStateUnnamedChild: "子会话",
        derivedStateRefreshError: "子任务状态暂不可用",
        derivedStateLoading: "正在刷新子任务状态…",
        // task-1 / D-1846：派生态 anchor（子会话状态卡）。状态文案复用 derivedState* 词汇，
        // 这里只补卡片自身的两处文案（进入动作 + 超限告知）。
        anchor: {
            open: "进入子会话：{name}",
            truncated: "子会话过多，仅显示最近 {count} 条",
        },
        waitingOnChild: "等待子任务",
        derivedStateStatus: {
            accepted: "已接收",
            queued: "排队中",
            running: "运行中",
            streaming: "输出中",
            awaiting_approval: "等待审批",
            dispatching: "派发中",
            cancelling: "取消中",
        },
        derivedStateOutcome: {
            success: "成功",
            error: "失败",
            partial: "部分完成",
            ambiguous: "结果不确定",
            cancelled: "已取消",
        },
        toolStatus: {
            pending: "等待执行",
            running: "执行中...",
            completed: "已完成",
            failed: "执行失败",
            cancelled: "已取消",
            /** PLAN-0649：被策略/预算拒绝（不是执行报错），折叠态状态行专用。 */
            refused: "被拒绝",
            /**
             * task-54 / D-1708：权限不足 ≠ 等待审批。两者在用户眼里都是「没做成」，
             * 但只有前者要用户去改角色——状态行必须能分开，否则用户不知道下一步做什么。
             * 「等待审批」不进这里：审批是弹窗 + pending 列表，不是折叠行的终态。
             */
            noGrant: "权限不足",
        },
        /*
         * PLAN-0631 D31-04/07：Run 状态的**可见语言**。文案刻意沿用 `toolStatus`/`followUpStatus`
         * 已建立的既有词汇（排队中/执行中/运行中），不新造近义词；状态→文案的唯一映射在
         * `chat/runStateView.ts`（D31-01），这里只补 chat 栏位原本缺的两格。
         */
        runState: {
            queued: "排队中",
            queuedHint: "已受理，等待执行",
            reasonAgentDown: "Agent 暂不可用；恢复后会自动执行，也可以停止这一次",
            awaitingApproval: "等待审批",
        },
        toolDiagnosticsTitle: "诊断",
        toolDiagnosticsSummary: "共 {total} 条，已回灌前 {shown} 条",
        toolDiagnosticsMore: "另有 {count} 条",
        toolRawOutput: "原文",
        runRecoveryDismiss: "知道了",
        brandName: "羲和",
        emptyGreeting: "你好，我是 {brand} Agent。有什么我可以帮你的？",
        emptyNoDefaultTo:
            "当前没有选择接收人：消息只会保存到会话，不会触发智能体回复；如需回复，请在下方选择接收人。",
        /* PLAN-0688：专属工具卡（command / patch / read）的可见文案。 */
        toolCard: {
            exitCode: "退出码",
            stdout: "标准输出",
            stderr: "标准错误",
            noOutput: "暂无输出",
            truncated: "输出已截断",
            artifactRetained: "原文已保留为产物",
            changedFiles: "{count} 个文件",
            patchesPending: "{count} 个待应用补丁",
            diffPreview: "Diff 预览",
            diffNote: "Diff 只按行前缀分类；完整内容见原文",
            totalLines: "总行数",
            binaryPreview: "二进制内容（base64）",
            previewOnly: "仅预览前 200 行 / 2000 字符",
            previewLines: "预览 {count} 行",
            success: "成功",
            failure: "失败",
        },
    },
    en: {
        toolResult: "Tool Result",
        derivedStateTitle: "Child task status",
        derivedStateActive: "Active child tasks",
        derivedStateTerminal: "Completed child tasks",
        derivedStateUnnamedChild: "Child session",
        derivedStateRefreshError: "Child task status is temporarily unavailable",
        derivedStateLoading: "Refreshing child task status…",
        // task-1 / D-1846: derived-run anchor (child-session status card). Status copy reuses the
        // derivedState* vocabulary; only the card's own two strings live here.
        anchor: {
            open: "Open the child session: {name}",
            truncated: "Too many child sessions — showing the latest {count}",
        },
        waitingOnChild: "Waiting for child task",
        derivedStateStatus: {
            accepted: "Accepted",
            queued: "Queued",
            running: "Running",
            streaming: "Streaming",
            awaiting_approval: "Awaiting approval",
            dispatching: "Dispatching",
            cancelling: "Cancelling",
        },
        derivedStateOutcome: {
            success: "Succeeded",
            error: "Failed",
            partial: "Partially completed",
            ambiguous: "Outcome uncertain",
            cancelled: "Cancelled",
        },
        toolStatus: {
            pending: "Pending",
            running: "Running...",
            completed: "Completed",
            failed: "Failed",
            cancelled: "Cancelled",
            /** PLAN-0649: refused by policy/budget (not an execution error). */
            refused: "Refused",
            // task-54 / D-1708: no-permission is not the same conclusion as awaiting approval.
            noGrant: "No permission",
        },
        /* PLAN-0631 D31-04/07: visible language for a Run's state (see the zh block note). */
        runState: {
            queued: "Queued",
            queuedHint: "Accepted — waiting to start",
            reasonAgentDown:
                "The Agent is unavailable right now; this will start once it recovers — you can also stop it",
            awaitingApproval: "Waiting for approval",
        },
        toolDiagnosticsTitle: "Diagnostics",
        toolDiagnosticsSummary: "{total} total, first {shown} fed back",
        toolDiagnosticsMore: "{count} more",
        toolRawOutput: "Raw output",
        runRecoveryDismiss: "Got it",
        brandName: "XIHE",
        emptyGreeting: "Hi, I'm {brand} Agent. What can I help you with?",
        emptyNoDefaultTo:
            "No recipient is selected. Messages are saved to the session without an agent reply; choose a recipient below if you want one.",
        /* PLAN-0688: visible copy for the dedicated command/patch/read cards. */
        toolCard: {
            exitCode: "Exit code",
            stdout: "stdout",
            stderr: "stderr",
            noOutput: "No output yet",
            truncated: "Output truncated",
            artifactRetained: "Raw output retained as artifact",
            changedFiles: "{count} files",
            patchesPending: "{count} patches pending",
            diffPreview: "Diff preview",
            diffNote: "Diff is classified by line prefix; full content in raw output",
            totalLines: "Total lines",
            binaryPreview: "Binary content (base64)",
            previewOnly: "Preview limited to 200 lines / 2000 characters",
            previewLines: "Preview {count} lines",
            success: "Success",
            failure: "Failure",
        },
    },
};
