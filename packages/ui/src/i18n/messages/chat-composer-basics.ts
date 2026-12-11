/**
 * task-1062 · chat 域分片（根键 `chat`），属 输入区基础：发送/建议/run 头/投递/占位。
 * 分组与键归属的唯一来源是 `chat.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard chat --write` 生成，勿手改。
 */
export const i18nRoot = "chat";

export const shardMessages = {
    "zh-Hans": {
        send: "发送",
        // task-792：空会话建议文案（两套 toolMode 都走 i18n，en 侧不得留 CJK）。
        suggest: {
            listFiles: "列出文件",
            openReadme: "打开 README",
            explainSelection: "解释选中的文件",
            workspaceEnv: "查看工作区环境",
            weather: "今天天气怎么样？",
            writeEmail: "帮我写一封邮件",
            explainConcept: "解释一下这个概念",
            summarizeCode: "总结一下这段代码",
        },
        // PLAN-0659 T1.1：run 头的折叠开关 aria-label（run 短码仅展示）。
        runHeader: {
            toggle: "展开或折叠回合 {run}",
        },
        // PLAN-0659 T1.3：消息头投递语义三态（发送 / 抄送 / 被 @）。`listSeparator` 供
        // 名单按 locale 连接（不在视图里硬编码 "、" / ", "）。
        // 投递语义（TO/CC）已在 `messages.delivery` jsonb 持久（V120 / PLAN-0665 D3，
        // BL-239 已关账），跨刷新仍在；`@` 仍从正文+花名册重建、不入库。
        delivery: {
            to: "接收人 → {name}",
            cc: "抄送 → {names}",
            ccNone: "无抄送",
            failureTarget: "目标 {name}",
            // vue-i18n 里 `@` 是 link 语法修饰符，字面量必须用 `{'@'}` 转义。
            mentioned: "被 {'@'}：{name}",
            // task-66①：花名册解析不掉的原文 @token（不可信文本，纯文本渲染，不做 id 匹配）。
            unresolved: "未识别：{names}",
            unresolvedHint: "这个名字不在花名册里，消息没有发给任何人",
            listSeparator: "、",
        },
        // 2026-11-04 DSH 式过程渲染：推理行的统一标签。
        reasoning: "思考",
        // task-1894：placeholder 只承担“这里可以输入什么”；键盘说明不常驻。
        placeholder: "输入消息…",
        keyboardHelp: "Enter 发送 · Shift+Enter 换行",
    },
    en: {
        send: "Send",
        // task-792: empty-session suggestion copy (both toolMode sets go through i18n; no CJK in en).
        suggest: {
            listFiles: "List files",
            openReadme: "Open README",
            explainSelection: "Explain selected file",
            workspaceEnv: "View workspace environment",
            weather: "What's the weather today?",
            writeEmail: "Draft an email for me",
            explainConcept: "Explain this concept",
            summarizeCode: "Summarize this code",
        },
        runHeader: {
            toggle: "Expand or collapse turn {run}",
        },
        // PLAN-0659 T1.3: delivery semantics (to / cc / mentioned). TO/CC are durable in
        // `messages.delivery` jsonb (V120 / PLAN-0665 D3, BL-239 closed), so they survive a
        // reload; @ is still rebuilt from the message body + roster (never persisted).
        delivery: {
            to: "Recipient → {name}",
            cc: "Cc → {names}",
            ccNone: "No cc",
            failureTarget: "Target {name}",
            // task-66①: raw @tokens the roster could not resolve (untrusted text; plain-text
            // render, never id-matched).
            unresolved: "Unrecognized: {names}",
            unresolvedHint: "This name is not in the roster; nothing was sent to it.",
            mentioned: "Mentioned: {name}",
            listSeparator: ", ",
        },
        reasoning: "Reasoning",
        placeholder: "Message…",
        keyboardHelp: "Enter to send · Shift+Enter for a newline",
    },
};
