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
            firstRunRewritten: "账号信息已保存，请使用新密码登录。",
            firstRunUnavailable:
                "请返回登录页；如仍无法登录，请让实例管理员通过实例管理工具重置密码。",
            firstRunConsumed:
                "首启口令已披露或账号已改写，无法再次查看。" +
                "可在下面设置新密码；如仍无法登录，请返回登录页并让实例管理员重置密码。",
            firstRunFailed: "操作未完成，请检查输入后重试。",
            firstRunRevealFailed:
                "无法确认口令是否已披露。请重试；如仍失败，请返回登录页并联系实例管理员重置密码。",
            firstRunLogin: "返回登录",
            providerWizardTitle: "配置模型凭据",
            providerWizardIntro: "用一步完成 DeepSeek 密钥、连通性校验、模型选择和默认配置。",
            providerWizardKey: "DeepSeek API Key",
            providerWizardKeyHint:
                "密钥只发送到本机控制平面的既有凭据通道，不写入浏览器存储或日志。",
            providerWizardSubmit: "校验并完成配置",
            providerWizardBusy: "正在校验并写入默认模型…",
            providerWizardFailed: "凭据配置未完成。请检查密钥、网络或 Provider 地址后重试。",
            diagnosticFallback:
                "未提供可显示的错误码。请重试；如持续失败，请查看服务端日志或联系实例管理员。",
            providerWizardAgentBindingFailed:
                "智能体配置存在问题：默认智能体未能绑定 DeepSeek 模型，请检查智能体配置后重试。",
            providerWizardReady: "配置完成，默认模型为 {model}。",
            providerWizardFinish: "进入工作区",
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
            firstRunRewritten: "Account changes saved. Sign in with the new password.",
            firstRunUnavailable:
                "Return to sign in; if you still cannot sign in, ask an instance administrator to reset the password with the instance administration tool.",
            firstRunConsumed:
                "The first-run password was already disclosed or the account was rewritten. " +
                "Set a new password below; if you still cannot sign in, return to sign in and ask an instance administrator to reset it.",
            firstRunFailed: "The operation could not be completed. Check your input and try again.",
            firstRunRevealFailed:
                "The disclosure status could not be confirmed. Retry; if it still fails, return to sign in and ask an instance administrator to reset the password.",
            firstRunLogin: "Return to sign in",
            providerWizardTitle: "Connect a model",
            providerWizardIntro:
                "Complete the DeepSeek key, connectivity check, model selection and default profile in one step.",
            providerWizardKey: "DeepSeek API key",
            providerWizardKeyHint:
                "The key goes only to the local control plane's existing credential channel; it is never stored in browser storage or logs.",
            providerWizardSubmit: "Verify and finish",
            providerWizardBusy: "Verifying and writing the default model…",
            providerWizardFailed:
                "The credential setup did not finish. Check the key, network or Provider address, then retry.",
            diagnosticFallback:
                "No readable error code was provided. Retry; if it keeps failing, check the server logs or contact an instance administrator.",
            providerWizardAgentBindingFailed:
                "Agent configuration is incomplete: the default Agent could not be bound to the DeepSeek model. Check the Agent configuration and retry.",
            providerWizardReady: "Setup complete. The default model is {model}.",
            providerWizardFinish: "Enter the workspace",
            providerWizardGoSettings: "Go to settings instead",
            providerWizardMcpTitle: "Recommended tools (optional)",
            providerWizardMcpHint:
                "Add recommended MCP servers now, or skip and continue later from Resources.",
            providerWizardMcpManage: "Manage MCP resources",
            providerWizardMcpRuntimeChecking: "Checking the Node.js runtime…",
            providerWizardMcpRuntimeLoadFailed:
                "Unable to read the Node.js runtime status. Retry; if it keeps failing, check the network or contact an instance administrator.",
            providerWizardMcpRuntimeReady: "Node.js {version} is ready.",
            providerWizardMcpRuntimeInstalling: "Downloading and installing Node.js…",
            providerWizardMcpRuntimeInstallTitle: "Install the Node.js runtime",
            providerWizardMcpRuntimeInstallBody:
                "Playwright requires the XH-managed Node.js runtime. Installation writes only to the XH runtime directory and does not modify the system PATH or registry. Canceling performs no download or write.",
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
