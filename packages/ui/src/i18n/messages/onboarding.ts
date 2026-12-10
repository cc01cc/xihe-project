export const messages = {
    "zh-Hans": {
        onboarding: {
            title: "配置初始超级管理员账号",
            firstRunTitle: "首启管理员账号",
            firstRunIntro: "仅在本机首启时可查看或改写管理员账号。",
            firstRunReveal: "查看账号",
            firstRunOnce: "口令仅显示一次，刷新或离开后无法再次查看，请妥善保存。",
            firstRunOperator: "口令由部署配置提供，不会在此显示。",
            firstRunEmail: "邮箱（占位地址可稍后在管理界面修改）",
            firstRunUsername: "用户名（账号名）",
            firstRunLoginHint: "上面的邮箱与下面的用户名都可以用来登录，密码相同。",
            firstRunUsernameHint:
                "登录时可用用户名或邮箱；留空则沿用当前用户名。用户名不能以数字开头，最长 32 位。",
            firstRunSecret: "一次性口令",
            firstRunNewPassword: "新密码（8–128 位）",
            firstRunRewrite: "保存新账号信息",
            firstRunRewritten: "账号信息已保存，并已自动登录。",
            firstRunAlreadyRewritten: "账号信息已保存；请使用新密码登录。",
            firstRunSignInFailed:
                "账号已保存，但自动登录未完成。请前往登录并使用新密码；如持续失败，请联系实例管理员。",
            firstRunUnavailable:
                "请返回登录页；如仍无法登录，请让实例管理员通过实例管理工具重置密码。",
            firstRunConsumed:
                "首启口令已披露或账号已改写，无法再次查看。" +
                "可在下面设置新密码；如仍无法登录，请返回登录页并让实例管理员重置密码。",
            firstRunFailed: "操作未完成，请检查输入后重试。",
            firstRunRevealFailed:
                "无法确认口令是否已披露。请重试；如仍失败，请返回登录页并联系实例管理员重置密码。",
            firstRunLogin: "返回登录",
            firstRunEnterWorkspace: "稍后配置模型，先进入工作区",
            providerWizardTitle: "配置模型凭据",
            providerWizardIntro: "用一步完成 DeepSeek 密钥、连通性校验、模型选择和默认配置。",
            providerWizardKey: "DeepSeek API Key",
            providerWizardKeyHint:
                "密钥只发送到本机控制平面的既有凭据通道，不写入浏览器存储或日志。",
            providerWizardSubmit: "校验并完成配置",
            providerWizardBusy: "正在校验并写入默认模型…",
            providerWizardFailed: "凭据配置未完成。请检查密钥、网络或模型服务地址后重试。",
            diagnosticFallback:
                "未提供可显示的错误码。请重试；如持续失败，请查看服务端日志或联系实例管理员。",
            providerWizardAgentBindingFailed:
                "智能体配置存在问题：默认智能体未能绑定 DeepSeek 模型，请检查智能体配置后重试。",
            providerWizardReady: "配置完成，默认模型为 {model}。",
            providerWizardFinish: "进入工作区",
            providerWizardRetryEnter: "重试进入工作区",
            providerWizardEntering: "配置完成，正在进入欢迎会话…",
            providerWizardWelcomeFailed:
                "配置已就绪，但无法进入工作区。请重试；如持续失败，请检查默认工作区是否存在。",
            providerWizardWorkspaceMissing:
                "尚未找到默认工作区，无法进入欢迎会话。请稍后重试；如持续失败，请让实例管理员检查首装资源。",
            providerWizardGuideOpen: "按需引导（可选）",
            providerWizardGuideTitle: "按需引导",
            providerWizardGuideIntro: "资源、推荐工具与运行时都不影响首句对话；需要时再配置。",
            providerWizardGoSettings: "改为前往设置",
            providerWizardMcpTitle: "推荐工具（可选）",
            providerWizardMcpHint:
                "需要时可直接添加推荐 MCP；不添加也能完成首装，之后可在资源页继续配置。",
            providerWizardMcpManage: "前往 MCP 资源页管理",
            providerWizardMcpRuntimeChecking: "正在检查 Node.js 运行时…",
            providerWizardMcpRuntimeLoadFailed:
                "无法读取 Node.js 运行时状态。请重试；如持续失败，请检查网络或联系实例管理员。",
            providerWizardMcpRuntimeReady: "Node.js {version} 已就绪。",
            providerWizardMcpRuntimeInstalling: "正在下载并安装 Node.js…",
            providerWizardMcpRuntimeInstallTitle: "安装 Node.js 运行时",
            providerWizardMcpRuntimeInstallBody:
                "Playwright 需要 XH 管理的 Node.js。安装只写入 XH 运行时目录，不修改系统 PATH 或注册表；取消不会下载或写入任何内容。",
            providerWizardMcpRuntimeVersion: "版本",
            providerWizardMcpRuntimeSize: "下载大小",
            providerWizardMcpRuntimeCancel: "取消",
            providerWizardMcpRuntimeConfirm: "确认安装",
            providerWizardMcpRuntimeRetry: "重试安装",
            providerWizardMcpRuntimeInstallFailed:
                "Node.js 安装未完成。请检查网络后重试；如持续失败，请查看技术详情或联系实例管理员。",
            providerWizardMcpRuntimeInstallNotReady: "安装返回了未完成状态，请重试。",
            providerWizardMcpRuntimeInstalled: "Node.js {version} 已安装。",
            providerWizardMcpRuntimeInstalledAndAdded:
                "Node.js {version} 已安装，推荐 MCP 已添加。",
            providerWizardMcpRuntimeAddFailed:
                "Node.js 已安装，但推荐 MCP 自动添加失败；请在上方推荐卡中重试添加。",
            resources: {
                title: "核心资源就绪情况",
                subtitle: "只读概览：默认智能体、实例技能与 MCP 目录的当前内容。",
                refresh: "刷新资源状态",
                loading: "正在读取资源状态…",
                agents: "默认智能体",
                skills: "实例技能",
                mcp: "MCP 工具",
                stateReady: "已就绪",
                stateEmpty: "待配置",
                stateUnavailable: "不可用",
                stateUnreadable: "读取失败",
                agentSummary: "共 {count} 个，默认：{name}",
                agentNone: "尚未设置默认智能体",
                agentNoWorkspace: "工作区尚未就绪，暂时无法读取智能体",
                skillsSummary: "{count} 个实例技能",
                skillsBound: "默认智能体已绑定 {count} 个",
                skillsBindingUnknown: "绑定状态暂时不可读",
                skillsNone: "尚未安装实例技能",
                mcpSummary: "目录 {catalog} 项 · 已装 {installed} 项 · 启用 {enabled} 项",
                mcpNone: "暂无 MCP 目录或已装服务",
                mcpNoPermission: "需要实例管理员权限",
                readFailed: "读取失败（{code}），不影响继续首装",
                unavailable: "暂不可用（{code}）",
                bound: "已绑定",
                available: "可用",
                more: "另有 {count} 项",
                thirdPartyNote: "第三方资源默认不启用；在资源页手动添加并确认后才会启用。",
            },
            hint: "本机尚未创建账号，创建后即可直接进入。",
            email: "邮箱",
            name: "显示名称",
            password: "密码",
            submit: "创建并进入",
            creating: "创建中…",
            failed: "创建失败，请重试",
            emailRequired: "请填写邮箱",
            emailInvalid: "邮箱格式不正确",
            passwordRequired: "请填写密码",
        },
    },
    en: {
        onboarding: {
            title: "Set up the initial administrator account",
            firstRunTitle: "First-run administrator account",
            firstRunIntro: "View or rewrite the administrator account only on the local first run.",
            firstRunReveal: "View account",
            firstRunOnce: "The password is shown only once. Save it before refreshing or leaving.",
            firstRunOperator:
                "The password was provided in the deployment configuration and is not shown here.",
            firstRunEmail: "Email (a placeholder can be changed later in administration)",
            firstRunUsername: "Username (account name)",
            firstRunLoginHint:
                "Both the email above and the username below work as sign-in identifiers with the same password.",
            firstRunUsernameHint:
                "Either the username or the email can be used to sign in; leave it blank to keep the current username. A username cannot start with a digit and is at most 32 characters.",
            firstRunSecret: "One-time password",
            firstRunNewPassword: "New password (8–128 characters)",
            firstRunRewrite: "Save account changes",
            firstRunRewritten: "Account changes saved, and you are signed in.",
            firstRunAlreadyRewritten: "Account changes saved. Sign in with the new password.",
            firstRunSignInFailed:
                "The account was saved, but automatic sign-in did not finish. Continue to sign in with the new password; if it keeps failing, contact an instance administrator.",
            firstRunUnavailable:
                "Return to sign in; if you still cannot sign in, ask an instance administrator to reset the password with the instance administration tool.",
            firstRunConsumed:
                "The first-run password was already disclosed or the account was rewritten. " +
                "Set a new password below; if you still cannot sign in, return to sign in and ask an instance administrator to reset it.",
            firstRunFailed: "The operation could not be completed. Check your input and try again.",
            firstRunRevealFailed:
                "The disclosure status could not be confirmed. Retry; if it still fails, return to sign in and ask an instance administrator to reset the password.",
            firstRunLogin: "Return to sign in",
            firstRunEnterWorkspace: "Configure the model later and enter the workspace",
            providerWizardTitle: "Connect a model",
            providerWizardIntro:
                "Complete the DeepSeek key, connectivity check, model selection and default profile in one step.",
            providerWizardKey: "DeepSeek API key",
            providerWizardKeyHint:
                "The key goes only to the local control plane's existing credential channel; it is never stored in browser storage or logs.",
            providerWizardSubmit: "Verify and finish",
            providerWizardBusy: "Verifying and writing the default model…",
            providerWizardFailed:
                "The credential setup did not finish. Check the key, network or model service address, then retry.",
            diagnosticFallback:
                "No readable error code was provided. Retry; if it keeps failing, check the server logs or contact an instance administrator.",
            providerWizardAgentBindingFailed:
                "Agent configuration is incomplete: the default Agent could not be bound to the DeepSeek model. Check the Agent configuration and retry.",
            providerWizardReady: "Setup complete. The default model is {model}.",
            providerWizardFinish: "Enter the workspace",
            providerWizardRetryEnter: "Retry entering the workspace",
            providerWizardEntering: "Setup complete. Entering the welcome session…",
            providerWizardWelcomeFailed:
                "Setup is ready, but the workspace could not be opened. Retry; if it keeps failing, check that the default workspace exists.",
            providerWizardWorkspaceMissing:
                "No default workspace was found, so the welcome session cannot open. Retry shortly; if it keeps failing, ask an instance administrator to check the first-run resources.",
            providerWizardGuideOpen: "On-demand setup (optional)",
            providerWizardGuideTitle: "On-demand setup",
            providerWizardGuideIntro:
                "Resources, recommended tools and execution features do not affect your first sentence; configure them only when needed.",
            providerWizardGoSettings: "Go to settings instead",
            providerWizardMcpTitle: "Recommended tools (optional)",
            providerWizardMcpHint:
                "Add recommended MCP servers now, or skip and continue later from Resources.",
            providerWizardMcpManage: "Manage MCP resources",
            providerWizardMcpRuntimeChecking: "Checking the Node.js environment…",
            providerWizardMcpRuntimeLoadFailed:
                "Unable to read the Node.js environment status. Retry; if it keeps failing, check the network or contact an instance administrator.",
            providerWizardMcpRuntimeReady: "Node.js {version} is ready.",
            providerWizardMcpRuntimeInstalling: "Downloading and installing Node.js…",
            providerWizardMcpRuntimeInstallTitle: "Install the Node.js environment",
            providerWizardMcpRuntimeInstallBody:
                "Playwright requires the XH-managed Node.js environment. Installation writes only to the XH installation directory and does not modify the system PATH or registry. Canceling performs no download or write.",
            providerWizardMcpRuntimeVersion: "Version",
            providerWizardMcpRuntimeSize: "Download size",
            providerWizardMcpRuntimeCancel: "Cancel",
            providerWizardMcpRuntimeConfirm: "Install",
            providerWizardMcpRuntimeRetry: "Retry install",
            providerWizardMcpRuntimeInstallFailed:
                "The Node.js installation did not finish. Check the network and retry; if it keeps failing, open Technical details or contact an instance administrator.",
            providerWizardMcpRuntimeInstallNotReady:
                "The installation returned an incomplete state. Please retry.",
            providerWizardMcpRuntimeInstalled: "Node.js {version} is installed.",
            providerWizardMcpRuntimeInstalledAndAdded:
                "Node.js {version} is installed and the recommended MCP server was added.",
            providerWizardMcpRuntimeAddFailed:
                "Node.js is installed, but adding the recommended MCP server failed. Retry from the recommendation card above.",
            resources: {
                title: "Core resource readiness",
                subtitle:
                    "Read-only overview of the current default Agent, instance Skills and MCP catalog.",
                refresh: "Refresh resource status",
                loading: "Reading resource status…",
                agents: "Default Agent",
                skills: "Instance Skills",
                mcp: "MCP tools",
                stateReady: "Ready",
                stateEmpty: "Not configured",
                stateUnavailable: "Unavailable",
                stateUnreadable: "Read failed",
                agentSummary: "{count} available, default: {name}",
                agentNone: "No default Agent is set",
                agentNoWorkspace: "The workspace is not ready yet, so Agents cannot be read",
                skillsSummary: "{count} instance Skills",
                skillsBound: "{count} bound to the default Agent",
                skillsBindingUnknown: "Binding status is not readable right now",
                skillsNone: "No instance Skills are installed",
                mcpSummary: "{catalog} in catalog · {installed} installed · {enabled} enabled",
                mcpNone: "No MCP catalog entries or installed servers",
                mcpNoPermission: "Instance administrator permission is required",
                readFailed: "Read failed ({code}); first-run setup can continue",
                unavailable: "Unavailable ({code})",
                bound: "Bound",
                available: "Available",
                more: "{count} more",
                thirdPartyNote:
                    "Third-party resources stay disabled by default; they are enabled only after you add and confirm them on the Resources page.",
            },
            hint: "No account exists yet locally; create one to enter.",
            email: "Email",
            name: "Display name",
            password: "Password",
            submit: "Create and enter",
            creating: "Creating…",
            failed: "Creation failed, please retry",
            emailRequired: "Email is required",
            emailInvalid: "Enter a valid email address",
            passwordRequired: "Password is required",
        },
    },
};
