export const messages = {
    "zh-Hans": {
        // TODO(i18n): 中文措辞待 B-7 落位定稿后统一打磨（PLAN-0660 T5.21）；键名已按 design 冻结。
        // task-45：错误面统一入口（lib/errorMessages.ts#presentError）的兜底文案。
        // 为什么放顶层：这个入口同时服务设置区 / 工作区 / 聊天三条面，塞进 settings.* 会让
        // 工作区面去引设置区的键。判据：说清「发生了什么 + 下一步做什么」，**不含**英文 detail
        // 与错误码（码与原文进 technicalDetail：诊断屏折叠显示，toast 面只 logger.warn）。
        errors: {
            requestFailed: "请求失败，请稍后重试；若多次失败请联系管理员。",
            // Lead 裁 ②（总账 §十四 `fc327a318`，`task-64`）：诊断面的错误码**一律进折叠区**，
            // 所以这句不能再说「提供错误码」就完事 —— 它必须指向一个**用户做得出的动作**（展开），
            // 否则就是「文案要求用户做界面没提供的事」，正是 task-67 记过的那个形态。
            unknownCode:
                "请求失败，请稍后重试；若持续失败，请展开「技术详情」，把其中的错误码报给管理员。",
            technicalDetail: "技术详情",
            // 码标签：折叠区**内部**的标签（展开后可看、可复制；折叠态不渲染，不是 display:none）。
            errorCodeLabel: "错误码",
            // Wave 4 / task-2284: first-screen copy says what happened and where to click.
            // The stable code, raw detail and technical target stay in the collapsed area.
            recoveryProviderRequired: "这条消息没有发出：当前智能体还没有可用的模型连接。",
            recoveryLlmNotConfigured: "这条消息没有发出：还没有选定可用的默认模型。",
            recoveryAgentPrincipalMissing: "这条消息没有发出：这个会话还没有绑定可用的智能体。",
            recoveryToolGrantDenied: "这次工具调用没有执行：当前智能体缺少该工具需要的权限。",
            recoveryProviderAction: "修复模型连接",
            recoveryLlmAction: "选择默认模型",
            recoveryAgentAction: "去绑定智能体",
            recoveryGrantAction: "去授予权限",
            recoveryProviderAlternative:
                "没有可用连接或没有修改权限时，请联系管理员配置连接；原消息会保留，修复后再重试。",
            recoveryLlmAlternative:
                "没有可用模型或没有修改权限时，请联系管理员选择默认模型；原消息会保留，修复后再重试。",
            recoveryAgentAlternative:
                "没有绑定权限时，请联系工作区管理员；绑定后回来点「重试原消息」。",
            recoveryGrantAlternative:
                "没有授权权限时，请联系工作区管理员；授权后点「在新会话继续」，原提问会自动带入。",
            recoveryRetry: "已修复，重试原消息",
            recoveryNewSession: "已授权，在新会话继续",
            recoveryNewSessionUnavailable: "无法创建新会话：请先确认默认智能体可用。",
            recoveryUnavailable: "当前无法打开修复入口，请联系管理员；原消息已经保留。",
        },
    },
    en: {
        // task-45: fallback copy for the single error-presentation entry
        // (lib/errorMessages.ts#presentError). Top-level on purpose: it serves settings,
        // workspace and chat surfaces alike. States what happened and what to do next;
        // never carries the raw English detail or the code (those go to technicalDetail).
        errors: {
            requestFailed:
                "Request failed. Retry in a moment; contact your administrator if it keeps failing.",
            // Lead ruling ② (ledger §14 `fc327a318`, `task-64`): diagnostic surfaces put the error
            // code **inside the collapsed area**, so this copy must point at an action the user can
            // actually perform (expand) — "report the error code" alone asks for something the UI
            // hides, which is exactly the defect task-67 recorded.
            unknownCode:
                "Request failed. Retry in a moment; if it persists, expand Technical details and report the error code there to your administrator.",
            technicalDetail: "Technical details",
            // Code label: lives **inside** the collapsed area (visible and copyable after expanding;
            // collapsed state does not render it — not display:none).
            errorCodeLabel: "Error code",
            // Wave 4 / task-2284: what happened + where to click on the first screen.
            recoveryProviderRequired:
                "This message was not sent: the current agent has no usable model connection.",
            recoveryLlmNotConfigured:
                "This message was not sent: no usable default model has been selected.",
            recoveryAgentPrincipalMissing:
                "This message was not sent: this session has no usable agent bound.",
            recoveryToolGrantDenied:
                "This tool call did not run: the current agent lacks the permission this tool needs.",
            recoveryProviderAction: "Fix model connection",
            recoveryLlmAction: "Choose default model",
            recoveryAgentAction: "Bind an agent",
            recoveryGrantAction: "Grant permission",
            recoveryProviderAlternative:
                "If no connection is available or you cannot edit it, ask an administrator to configure it; the original message is kept, so retry after it is fixed.",
            recoveryLlmAlternative:
                "If no model is available or you cannot edit it, ask an administrator to choose the default model; the original message is kept, so retry after it is fixed.",
            recoveryAgentAlternative:
                "If you cannot bind an agent, ask a workspace administrator; after it is bound, come back and choose Retry original message.",
            recoveryGrantAlternative:
                "If you cannot grant permission, ask a workspace administrator; after granting it, choose Continue in a new session and the original prompt will be filled in.",
            recoveryRetry: "Fixed, retry original message",
            recoveryNewSession: "Granted, continue in a new session",
            recoveryNewSessionUnavailable:
                "Could not create a new session: confirm that a default agent is available.",
            recoveryUnavailable:
                "The repair entry could not be opened; contact an administrator. The original message is kept.",
        },
    },
};
