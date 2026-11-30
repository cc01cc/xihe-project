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
                "首启账号不可用（未开启种子账号、已有其他账号，或口令不属于本次启动）。" +
                "可运行 mise run reset-admin 重置管理员密码。",
            firstRunConsumed:
                "首启口令已披露或账号已改写，无法再次查看。" +
                "可直接在下面设置新密码，或运行 mise run reset-admin 重置；" +
                "重启控制平面不会找回已披露的口令。",
            firstRunFailed: "操作未完成，请检查输入后重试。",
            firstRunRevealFailed:
                "无法确认口令是否已披露。请返回登录页；如无法登录，请联系管理员重置密码。",
            firstRunLogin: "返回登录",
            providerWizardTitle: "配置模型凭据",
            providerWizardIntro: "用一步完成 DeepSeek 密钥、连通性校验、模型选择和默认配置。",
            providerWizardKey: "DeepSeek API Key",
            providerWizardKeyHint:
                "密钥只发送到本机控制平面的既有凭据通道，不写入浏览器存储或日志。",
            providerWizardSubmit: "校验并完成配置",
            providerWizardBusy: "正在校验并写入默认模型…",
            providerWizardFailed: "凭据配置未完成，请检查密钥与网络后重试",
            providerWizardReady: "配置完成，默认模型为 {model}。",
            providerWizardFinish: "进入工作区",
            providerWizardGoSettings: "改为前往设置",
            providerWizardMcpTitle: "推荐工具（可选）",
            providerWizardMcpHint:
                "需要时可直接添加推荐 MCP；不添加也能完成首装，之后可在资源页继续配置。",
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
                "The first-run account is unavailable (seeding off, more than one account, " +
                "or the password is not from this boot); run mise run reset-admin to reset " +
                "the administrator password.",
            firstRunConsumed:
                "The first-run password was already disclosed or the account was rewritten. " +
                "Set a new password below, or run mise run reset-admin; restarting the control " +
                "plane will not recover a disclosed password.",
            firstRunFailed: "The operation could not be completed. Check your input and try again.",
            firstRunRevealFailed:
                "The password may already have been disclosed. Return to sign in; if you cannot sign in, ask an administrator to reset the password.",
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
                "The credential setup did not finish. Check the key and network, then retry",
            providerWizardReady: "Setup complete. The default model is {model}.",
            providerWizardFinish: "Enter the workspace",
            providerWizardGoSettings: "Go to settings instead",
            providerWizardMcpTitle: "Recommended tools (optional)",
            providerWizardMcpHint:
                "Add recommended MCP servers now, or skip and continue later from Resources.",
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
