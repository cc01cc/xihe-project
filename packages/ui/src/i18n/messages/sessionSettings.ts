export const messages = {
    "zh-CN": {
        chat: {
            composerMeta: {
                modelNoConnection: "未配置模型连接 · 去配置",
                modelNoConnectionHint: "实例还没有模型连接；先创建连接并完成验证。",
                modelConnectionUnready: "连接未就绪（缺密钥/未验证）· 去处理",
                modelConnectionUnreadyHint:
                    "已有模型连接，但没有连接处于 READY；补齐密钥或完成验证。",
                modelAgentUnbound: "智能体未绑定模型 · 为它选一个",
                modelAgentUnboundHint:
                    "模型连接已就绪，但当前智能体没有绑定模型；为该智能体选择一个模型。",
                modelConnectionUnknown: "模型连接状态未知 · 去查看",
                modelConnectionUnknownHint: "模型连接列表读取失败；先打开设置确认连接状态。",
            },
            contextTemplateFollowDefault: "模板：跟随连接默认",
            contextTemplateLocked: "模板：已锁定 {name}",
        },
        sessionSettings: {
            title: "会话设置",
            expand: "展开会话设置",
            collapse: "收起会话设置",
            openInPanel: "打开会话配置",
            branchDetached: "非主路径分支",
            // D-1908（DSD id 1448）会话权限三档；文案草案见 task-115 copy.md。
            tierLabel: "权限档位",
            tierView: "仅可查看",
            tierWorkspace: "工作区内修改",
            tierFull: "完全权限",
            tierInherited: "继承中 · 工作区默认：{tier}",
            tierOverride: "会话覆盖：{tier}",
            tierNoPermission: "无权限修改：{reason}",
            tierNoWorkspaceDefault: "继承中 · 工作区未设默认值",
            tierAgentDefaultReadOnly: "Agent 默认只读，可在此调整",
            tierUnsupported: "{tier}（工作区不支持）",
            tierUnsupportedHint: "该工作区以 MXC 收容方式运行，最高只能到「工作区内修改」。",
            tierReasonViewer: "工作区只读",
            tierReasonNotOwner: "只有会话创建者可改",
            tierReasonNoAtom: "缺少 session:permission:configure",
        },
    },
    "en-US": {
        chat: {
            composerMeta: {
                modelNoConnection: "No model connection configured · Set one up",
                modelNoConnectionHint:
                    "The instance has no model connection yet; create and verify one first.",
                modelConnectionUnready: "Connection not ready (missing key or unverified) · Fix it",
                modelConnectionUnreadyHint:
                    "Model connections exist, but none is READY; add the key or finish verification.",
                modelAgentUnbound: "Agent has no model · Choose one for it",
                modelAgentUnboundHint:
                    "A model connection is ready, but this agent has no model bound; choose one for it.",
                modelConnectionUnknown: "Model connection status unknown · Review",
                modelConnectionUnknownHint:
                    "The model connection list could not be read; open settings to confirm its state.",
            },
            contextTemplateFollowDefault: "Template: follow connection default",
            contextTemplateLocked: "Template: locked to {name}",
        },
        sessionSettings: {
            title: "Session settings",
            expand: "Expand session settings",
            collapse: "Collapse session settings",
            openInPanel: "Open session config",
            branchDetached: "Non-main branch",
            tierLabel: "Permission tier",
            tierView: "View only",
            tierWorkspace: "Workspace edits",
            tierFull: "Full access",
            tierInherited: "Inherited · workspace default: {tier}",
            tierOverride: "Session override: {tier}",
            tierNoPermission: "Cannot change: {reason}",
            tierNoWorkspaceDefault: "Inherited · no workspace default",
            tierAgentDefaultReadOnly: "The agent is view-only by default; adjust it here",
            tierUnsupported: "{tier} (not supported here)",
            tierUnsupportedHint:
                "This workspace runs in MXC containment, so the highest tier is Workspace edits.",
            tierReasonViewer: "the workspace is read-only",
            tierReasonNotOwner: "only the session creator can change it",
            tierReasonNoAtom: "missing session:permission:configure",
        },
    },
};
