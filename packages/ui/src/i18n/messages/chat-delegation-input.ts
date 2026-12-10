/**
 * task-1062 · chat 域分片（根键 `chat`），属 委派、输入面板与斜杠命令。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        delegation: {
            button: "委派",
            badge: "委派",
            delegatedTo: "委派给",
            buttonHint: "委派一个子会话去完成单独的任务",
            reasonNoCapability: "缺少在本工作区委派子会话的能力（SPAWN_AGENT）",
            reasonUnknown: "暂时无法确认委派能力，请稍后重试",
            title: "创建委派（新子会话）",
            description: "委派会为所选主体新开一个独立子会话，预算受该主体的委派策略约束。",
            principalLabel: "委派给",
            principalPlaceholder: "选择智能体主体",
            taskLabel: "任务描述",
            taskPlaceholder: "描述子会话要完成的任务（最多 4000 字）",
            budgetLabel: "预算上限",
            budgetUsage: "预算",
            budgetDepth: "深度",
            budgetHint: "受该主体的 delegationPolicy 约束",
            budgetDisabled: "该主体的委派策略已禁用委派",
            cancel: "取消",
            submit: "创建委派",
            created: "委派已创建，子会话已就绪",
            approvalPending: "审批已发起，批准后将自动创建委派",
            approvalPendingHint: "会话中已发起审批；批准后会用同一幂等键自动重试，无需重填",
            approvalRejected: "委派审批被拒绝或已过期",
            submitFailed: "委派创建失败，请稍后重试",
            // PLAN-0659 T1.4：委派 DAG（右栏）。节点状态复用 derivedStateStatus/Outcome
            // 两套既有词汇，这里只补面板自身文案。
            dagTitle: "委派 DAG",
            dagEmpty: "当前会话还没有委派子会话",
            dagRefresh: "刷新委派图",
            dagError: "委派图暂时加载失败（结构仍显示）",
            dagTruncated: "节点过多，仅显示前 {count} 个",
            // task-1 / D-1846：节点可点击进入该子会话（与 anchor 同一跳转语义，契约 A5）。
            dagOpenNode: "进入子会话：{name}",
            dagBudget: "预算 {used}/{max} · 深度 {depth}/{maxDepth}",
        },
        // PLAN-0635 M1：`/` 命令与 `@` 提及的输入面文案（两者共用一个候选面）。
        input: {
            commandsTitle: "命令",
            mentionsTitle: "会话成员",
            filesTitle: "文件与目录",
            // PLAN-0630 M5b (D30-14)：composer to/cc 栏（邮箱隐喻：to = 主要响应者，cc = 旁听名单）。
            // task-50（用户裁定 P-6）：两词制「发送 / 抄送」，且「发送」= @ 重要通知。
            // 本键是**代发身份**（单选，wire 上的 asParticipantId），不是收件人 ——
            // 旧值叫「发送」会让字典里出现两个「发送」，与新裁定自相矛盾。
            toLabel: "代发身份",
            // task-114：这一栏原本没有栏外说明（发送/抄送都有）。文案必须回答「本条以谁的
            // 账号发出」——让读不懂「代发身份」四个字的人看完就知道该选谁；不是解释词义。
            toLabelHint: "本条以所选身份的账号发出，对方看到的是它，不是你",
            // task-88：M1 的「只能选智能体」口径已废弃（task-65 起 CP 接受人类 TO ⇒ 真人只收通知、
            // 不作答）；那条 hint 连同 i18n 键一起删掉，不留一条会骗人的文案。
            toTargetsLabel: "发送给",
            // task-50：两条语义说明（用户原话：发送相当于 @ 是重要通知，抄送就是普通抄送通知）。
            // vue-i18n 把 `@` 当 link 语法（同 `:1176` 的 mentioned），字面量必须转义成 {'@'}。
            // task-102：**两条都要回答「会不会被免打扰屏蔽」**——只让 ccHint 说，读者会以为只有抄送免打扰。
            // 事实两侧都不吃 muted：HUMAN TO 在 `WakeDispatchService:181-185` 直接 return notify，
            // **早于** `:205` 的 `RESPOND_MUTED` 闸；CC 走 `WakeFanOutService:485 notifyObserver`（该文件 MUTED 零命中）。
            toHint: "仅通知所选参与者（相当于 {'@'}，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复",
            // 用户裁定 P-6 原话：抄送就是普通抄送通知，**不会被免打扰屏蔽**（task-65 起代码已实现）。
            ccHint: "普通抄送通知（不受免打扰影响）",
            // task-38 C3（DEV-011 §13.4）：候选为空时入口**不许静默消失** —— 禁用态入口 + 这一句说明。
            // 说「为什么现在不能抄送」与「怎么才能抄送」，不解释「抄送」这个词。
            ccEmptyHint: "暂无可抄送成员：在右侧成员面板加入成员即可抄送",
            noAgentRecipient: "本会话还没有智能体，无法发送",
            noAgentSendHint: "本会话还没有智能体：请先在参与者面板添加智能体后再发送",
            // P0-02 / task-1894：只在草稿存在时预告。发送后的 message-only 回执属于
            // transcript 的消息级状态，不得常驻 composer。
            toEmptyHint: "未指定智能体收件人，本次发送仅保存记录。",
            toEmptyHintDismiss: "知道了",
            noRecipientReceipt: "仅记录：已保存到会话，未通知成员，也未启动智能体。",
            noRecipientReceiptAction: "选择接收人 / 重新通知",
            // task-126 F3：深链「不可满足」提示。只点名 id（名册里查不到这些人 ⇒ 没有名字可取），
            // 第二句必须说清「为什么是 id」+「用户该做什么」，否则等于没说。
            composeDeeplinkUnsat: "{count} 个收件人不在本会话，已忽略：{ids}",
            composeDeeplinkUnsatWhy: "按 id 展示是因为名册里查不到这些人，请手动确认收件人",
            // task-49（task-48 落库后）：独立会话**已能**发给成员/抄送/代发，「发送」「抄送」两栏照常渲染；
            // 这行只剩附件这一件事要解释 —— 它是**可见原因**（不是 tooltip），不是「为什么少两个控件」。
            workspaceLessNoTargets: "独立会话不支持附件（仅纯对话）",
            workspaceLessDropped: "独立会话不支持附件，本条已去掉附件后发送",
            speakAsOverriddenByTo: "已指定发送对象（优先），本条不代发",
            ccLabel: "抄送",
            ccAdd: "添加…",
            ccRemove: "移除抄送",
            // 2026-11-04 用户裁定：收件/抄送改为「输入 + 候选浮层」，术语定为「发送 / 抄送」。
            recipientPlaceholder: "添加成员…",
            recipientUnknown: "没有找到这个成员",
            recipientRemove: "移除",
            recipientRoleOwner: "所有者",
            recipientRoleMember: "成员",
            recipientRoleGuard: "内置",
            recipientHint: "输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
            recipientEmpty: "没有匹配的成员",
            ccCollapse: "收起抄送",
            mentionAll: "所有人",
            mentionAgent: "智能体",
            mentionHuman: "人类成员",
            mentionFile: "文件",
            mentionDirectory: "目录",
            // M2 会在此下面加 filesTitle 等；本轮先把 /clear 的真实范围写进文案。
            commandClear: "清空输入草稿（含待发附件，不发送）",
            commandHelp: "显示可用命令",
            helpTitle: "可用命令",
            helpHint: "↑↓ 选择，Enter 插入，Esc 关闭",
        },
        // PLAN-0635 M3: 服务端命令注册表的文案（可用性原因 + 服务端独有命令的说明）。
        commands: {
            description: {
                export: "导出当前会话为 Markdown 文件",
                compact: "压缩上下文，保留摘要",
                unknown: "服务端注册的命令（当前界面尚未实现）",
            },
            reason: {
                approvalRequired: "需要审批后才能使用",
                denied: "策略已拒绝该命令",
                policyUnavailable: "策略暂不可用，无法确认权限",
                branchLocked: "当前有运行中的对话，请稍后再试",
                unknown: "该命令当前不可用",
            },
            branchUnavailable: "当前会话还没有可用分支，命令未执行",
            compacted: "上下文已压缩",
            failed: "命令执行失败，请稍后再试",
            unknown: "该命令尚未在当前界面实现",
        },
    },
    en: {
        delegation: {
            button: "Delegate",
            badge: "Delegated",
            delegatedTo: "Delegated to",
            buttonHint: "Delegate a child session for a standalone task",
            reasonNoCapability:
                "Missing the capability to delegate in this workspace (SPAWN_AGENT)",
            reasonUnknown: "Delegation capability cannot be confirmed right now, try again later",
            title: "Create delegation (new child session)",
            description:
                "A delegation opens a fresh child session for the chosen principal; the budget follows that principal's delegation policy.",
            principalLabel: "Delegate to",
            principalPlaceholder: "Select an agent principal",
            taskLabel: "Task",
            taskPlaceholder: "Describe what the child session should do (up to 4000 characters)",
            budgetLabel: "Budget",
            budgetUsage: "Budget",
            budgetDepth: "Depth",
            budgetHint: "Governed by that principal's delegationPolicy",
            budgetDisabled: "That principal's delegation policy disables delegation",
            cancel: "Cancel",
            submit: "Create delegation",
            created: "Delegation created, child session is ready",
            approvalPending: "Approval requested; it will be created automatically once granted",
            approvalPendingHint:
                "An approval was opened in this session; granting it replays the same idempotency key — no need to refill",
            approvalRejected: "The delegation approval was rejected or expired",
            submitFailed: "Could not create the delegation, try again later",
            // PLAN-0659 T1.4: delegation DAG (right dock). Node statuses reuse the existing
            // derivedStateStatus/Outcome vocabulary; only panel copy is added here.
            dagTitle: "Delegation DAG",
            dagEmpty: "This session has no delegated child sessions yet",
            dagRefresh: "Refresh the delegation graph",
            dagError: "The delegation graph could not be loaded (structure is still shown)",
            dagTruncated: "Too many nodes — showing the first {count}",
            // task-1 / D-1846: a node is now clickable and opens that child session.
            dagOpenNode: "Open the child session: {name}",
            dagBudget: "Budget {used}/{max} · depth {depth}/{maxDepth}",
        },
        // PLAN-0635 M1: input-surface copy for `/` commands and `@` mentions (one shared menu).
        input: {
            commandsTitle: "Commands",
            mentionsTitle: "Session members",
            filesTitle: "Files and folders",
            // PLAN-0630 M5b (D30-14): composer to/cc bars (email metaphor: to = primary responder, cc = observers).
            // task-50: two-word regime — "Send" (@ = important notification) / "Cc" (ordinary notification).
            // This key is the speak-as identity (single-select asParticipantId), not a recipient list.
            toLabel: "Send as",
            // task-114: this bar had no out-of-field note (Send / Cc both had one). The copy must
            // answer "whose account this message goes out from" — not define the term.
            toLabelHint:
                "This message goes out from the selected identity's account — recipients see it, not you",
            toTargetsLabel: "To",
            // task-102: BOTH hints answer the same question (do-not-disturb). Only ccHint used to,
            // which read as "only CC bypasses DND" — both bypass it (see zh block for CP line refs).
            toHint: "Notifies the selected participants only (like {'@'}, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply",
            ccHint: "Ordinary CC notification (not muted by do-not-disturb)",
            // task-38 C3: when there is nobody to cc the entry must NOT vanish silently.
            ccEmptyHint:
                "No one to cc yet: add a member in the right-hand members panel to enable CC",
            noAgentRecipient: "This session has no agent yet; sending is disabled",
            noAgentSendHint:
                "This session has no agent yet: add an agent in the participants panel before sending",
            // P0-02 / task-1894: shown only while a draft exists. The post-send receipt belongs
            // to the transcript, never the resting composer.
            toEmptyHint: "No agent recipient specified; this send is saved as a record only.",
            toEmptyHintDismiss: "Got it",
            noRecipientReceipt:
                "Record only: saved to the session. No member was notified and no agent was started.",
            noRecipientReceiptAction: "Choose recipients / notify again",
            // task-126 F3: deep-link "unsatisfiable" hint. Ids only — these people are not in the
            // session roster, so there is no display name to show; the second line says why and what
            // the user should do next.
            composeDeeplinkUnsat:
                "{count} recipient(s) are not in this session and were ignored: {ids}",
            composeDeeplinkUnsatWhy:
                "Ids are shown because these people cannot be found in the roster; please confirm the recipients manually",
            workspaceLessNoTargets:
                "A standalone Session does not support attachments (plain chat only)",
            workspaceLessDropped:
                "Standalone Sessions do not support attachments; this message was sent without them",
            speakAsOverriddenByTo:
                "Send targets are set (they take precedence); this message is not sent as anyone",
            ccLabel: "Cc",
            ccAdd: "Add…",
            ccRemove: "Remove cc",
            recipientPlaceholder: "Add people…",
            recipientUnknown: "No such member",
            recipientRemove: "Remove",
            recipientRoleOwner: "Owner",
            recipientRoleMember: "Member",
            recipientRoleGuard: "Built-in",
            recipientHint:
                "Type to search · ↑↓ to choose · Enter to confirm · Tab to complete · Esc to close",
            recipientEmpty: "No matching member",
            ccCollapse: "Collapse cc",
            mentionAll: "Everyone",
            mentionAgent: "Agent",
            mentionHuman: "Human",
            mentionFile: "File",
            mentionDirectory: "Folder",
            // M2 adds filesTitle etc. below; this round only makes /clear's real scope explicit.
            commandClear: "Clear the draft and pending attachments (does not send)",
            commandHelp: "Show available commands",
            helpTitle: "Available commands",
            helpHint: "↑↓ to select, Enter to insert, Esc to close",
        },
        // PLAN-0635 M3: server command registry copy (availability reasons + server-only hints).
        commands: {
            description: {
                export: "Export this session as a Markdown file",
                compact: "Compact the context and keep a summary",
                unknown: "Command registered by the server (not implemented in this UI yet)",
            },
            reason: {
                approvalRequired: "Approval is required before this command can run",
                denied: "Policy denied this command",
                policyUnavailable: "Policy is unavailable, so permission cannot be confirmed",
                branchLocked: "A chat run is active; try again when it finishes",
                unknown: "This command is currently unavailable",
            },
            branchUnavailable: "This session has no usable branch yet; the command was not run",
            compacted: "Context compacted",
            failed: "Command failed; please try again",
            unknown: "This command is not implemented in the current UI yet",
        },
    },
};
