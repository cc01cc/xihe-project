/**
 * task-1062 · settings 域分片（根键 `settings`），属 配置锁/管理员锁、导入导出、MCP 服务器、知识库/技能/实例资源。
 * 分组与键归属的唯一来源是 `settings.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard settings --write` 生成，勿手改。
 */
export const i18nRoot = "settings";

export const shardMessages = {
    "zh-CN": {
        /**
         * task-168（F-18）：设置区统一错误面。两类形态：
         * ① 404 / MOCK_ENDPOINT_MISSING ⇒ 后端缺口（中性虚线卡 + 解释弹窗，对齐左侧导航
         *    缺口条目的标缺口模式，不重试、不渲染 code/detail）；
         * ② 其余错误 ⇒ 本地化文案 + 重试/刷新出口，不渲染 problem.detail 原文。
         */
        errorSurface: {
            gapTitle: "该内容暂不可用",
            gapBody:
                "该页面需要的服务端能力还没提供。这不是配置或网络问题，无需重试；上线后本页会自动恢复。左侧导航里同样是灰色的条目属于同一类。",
            gapMore: "查看说明",
            gapDialogTitle: "为什么这一页用不了？",
            gapDialogBody:
                "这类页面是产品已经规划、服务端还没提供的能力。页面不会因此报错退出；服务端支持后会自动恢复可用。",
            dialogDismiss: "知道了",
            generic: "请求失败，请稍后重试；若多次失败请联系管理员。",
            forbidden: "没有权限查看此内容。",
            retry: "重试",
            refresh: "刷新",
        },
        configLockTitle: "配置锁定",
        configLockSubtitle:
            "锁定后工作区层 > 工作区默认层 > 个人层 > 实例层 > 代码默认值，环境变量锁定与管理员锁定恒优先。",
        configLockDomain: "配置域",
        configLockCount: "已锁定 {count} 个键",
        configLockRefresh: "刷新",
        configLockKey: "键",
        configLockValue: "当前生效值",
        configLockState: "锁状态",
        configLockAction: "操作",
        configLockNoValue: "未设置",
        configLockUnlocked: "未锁定",
        configLockLock: "锁定",
        configLockEdit: "编辑",
        configLockFormTitle: "锁定 {key}",
        configLockValueHint: "值写入实例层；本页是该键锁定值的唯一写入口。",
        configLockReason: "锁定原因（必填，≤200 字）",
        configLockReasonHint: "原因会展示给能看到该键的用户，请勿写入凭据或内部敏感信息。",
        configLockClearValue: "解除时同时清除实例层值，恢复为继承代码默认值",
        configLockSave: "保存锁定",
        configLockUnlock: "解除锁定",
        configLockCancel: "取消",
        configLockSaved: "锁定已保存",
        configLockRemoved: "已解除锁定",
        configLockForbiddenTitle: "需要管理员权限",
        configLockForbiddenBody: "配置锁定仅 ADMIN 可用；普通配置页仍会显示被锁定的键与原因。",
        configLockReasonINSTANCE_ONLY: "仅实例层",
        configLockReasonENV_LOCKED: "环境变量覆盖",
        configLockReasonWHOLE_UNIT: "整单元配置",
        configLockReasonSECRET_KEY: "凭据键",
        configLockReasonNOT_OVERRIDABLE: "不可被覆盖",
        configLockReasonNO_SCHEMA: "无 schema",
        adminLockedBadge: "由管理员锁定",
        adminLockValueAtInstance: "值由实例层锁定",
        adminLockReason: "由管理员锁定：{reason}",
        importExport: "导入 / 导出（实例层）",
        exportConfig: "导出配置",
        exportIncludeSecrets: "包含明文密钥",
        importConfig: "导入配置",
        importDone: "导入完成",
        importDoneDetail: "导入完成：新增 {imported} 项，跳过 {skipped} 项",
        loadFailed: "加载配置失败，请重试",
        importFailed: "导入失败",
        exportDone: "导出完成",
        exportFailed: "导出失败",
        command: "命令",
        args: "参数",
        enabled: "启用",
        disabled: "禁用",
        removeServer: "移除",
        knowledgeBase: "知识库",
        knowledgeDeleteWarning: "删除后该文档的切片会一并移除，无法恢复。",
        skills: {
            title: "技能",
            subtitle: "实例层技能定义：对所有已认证调用者可见；列表不含正文，正文按需读取。",
            count: "{count} 条定义",
            loading: "正在加载技能定义…",
            emptyTitle: "实例层还没有技能定义",
            emptyBody:
                "技能定义只能通过「导入技能」写入：有「管理实例技能库」权限时，可从右上角提交一批 JSON。",
            errorTitle: "技能定义加载失败",
            retry: "重试",
            readOnlyNote:
                "写面只有导入：新增与更新都走导入接口（批量、按名称幂等，同名重导是更新不是冲突）；技能绑定不在此页。",
            import: {
                entry: "导入技能",
                entryHint: "粘贴或选择一批技能定义（JSON），按名称幂等导入",
                disabledReason:
                    "没有导入权限，入口置灰：技能库写入需要「管理实例技能库」权限。下一步：让实例管理员在「角色与权限」页给当前账号授予该权限，授予后刷新本页即可。",
                title: "导入技能定义",
                subtitle:
                    "粘贴或选择一个 JSON 批（一次最多 {max} 条）。这是技能定义唯一的写入方式，按名称幂等。",
                fileLabel: "从文件读取",
                fileHint:
                    "接受 .json 批文件。本页不解包 zip、不解析 md：这个入口收的就是 JSON 批，不是文件包。",
                jsonLabel: "定义批（JSON）",
                jsonPlaceholder: "在这里粘贴技能定义批（JSON）…",
                exampleLabel: "示例（照抄即可改）",
                exampleHint:
                    "示例里只放必填字段；版本、内容哈希、正文估算与超长标记由服务端算，客户端给了也会被忽略。",
                submit: "开始导入",
                submitting: "导入中…",
                cancel: "取消",
                close: "关闭",
                hintIdempotent:
                    "同名重导是幂等更新：内容没变返回 unchanged、版本不动 —— 不存在「重名冲突」。",
                hintOversize:
                    "正文超限不会整批失败，而是按条拒绝，同批其它条目照常导入；超过约 5000 tokens 只标记「正文估算超长」，不拒也不截断。",
                hintPermission: "没有写权限时整批被拒，一条都不会落库。",
                errorCode: "错误码：{code}",
                draftErrorTitle: "本地预检没通过",
                draftErrorHint: "位置：{hint}",
                resultTitle: "导入完成",
                resultSummary:
                    "新建 {created} · 更新 {updated} · 未变 {unchanged} · 被拒 {rejected}",
                resultOversize: "{count} 条正文超长（已标记，仍可使用）",
                rejectedTitle: "{count} 条被拒",
                rejectedNote: "逐条拒绝不影响同批其它条目：上面统计里的新建与更新已经生效。",
                error: {
                    forbidden: {
                        title: "没有导入权限",
                        body: "服务端拒绝了这次导入：当前账号不持有实例技能库的写权限。",
                        action: "让实例管理员授予「管理实例技能库」权限；若你要导的是工作区私有库，请到工作区设置里操作。",
                    },
                    batchTooLarge: {
                        title: "一次最多 64 条",
                        body: "本批超过上限，服务端整批拒绝（不是逐条拒）。",
                        action: "拆成每批不超过 64 条再导；同名重导是幂等的，分批评不会重复写。",
                    },
                    invalidRequest: {
                        title: "请求形状不被接受",
                        body: "必填项是 definitionScope 与 skills；workspace 作用域还需要 workspaceId。",
                        action: "检查 JSON 是否缺 definitionScope 或 skills；本页只导实例库，作用域写 instance。",
                    },
                    sessionExpired: {
                        title: "登录状态已失效",
                        body: "服务端要求重新认证。",
                        action: "重新登录后重试；整批要么成功要么被拒，不会半途落库。",
                    },
                    network: {
                        title: "网络或服务不可用",
                        body: "请求没有拿到服务端响应。",
                        action: "稍后重试；持续失败时先确认 CP 健康检查通过，再看浏览器网络面板。",
                    },
                    fallback: {
                        title: "导入失败",
                        body: "服务端拒绝了这次导入（HTTP {status}）。",
                        action: "展开「技术详情」把错误码和时间点报给管理员；英文细节只进服务端日志，页面不展示。",
                    },
                },
                rejected: {
                    nameInvalid: "名称不合规：小写 kebab-case，且要与源目录名一致",
                    descriptionRequired: "缺 description：列表里就靠它，必须给一行摘要",
                    descriptionTooLong: "description 超过 1024 字符",
                    descriptionEdgeWhitespace: "description 首尾不能有空白",
                    descriptionControlCharacter: "description 不能含换行或控制字符",
                    bodyEmpty: "正文为空（frontmatter 之后的正文才是 body）",
                    bodyTooLarge: "正文超过 262144 字符",
                    attachmentInvalid:
                        "附件清单不合规（相对路径、sha256 为 64 位 hex、kind 三选一）",
                    sourcePathInvalid:
                        "sourcePath 不合规：要工作区相对路径，不含 .. 或盘符，且与定义目录名一致",
                    trustedForbidden: "只有实例管理员可以导入受信来源的模板",
                    trustedNotAllowed:
                        "个人技能库不接受 trusted 字段：连 trusted=false 也会整批 400（P-189-1）—— 删掉该键再导入",
                    jsonInvalid: "不是合法 JSON",
                    shapeInvalid:
                        "批形状不对：需要 definitionScope（type 取 instance 或 user）与 skills 数组，每条含 name/description/body/sourcePath",
                    batchTooLarge: "超过一次 64 条的上限",
                    readFailed: "文件读取失败",
                    unknown: "未知拒绝码（{code}）",
                },
            },
            badgeOversize: "正文估算超长",
            badgeTrusted: "受信来源",
            badgeInstance: "实例",
            badgeWorkspace: "工作区私有",
            metaTokens: "正文 ≈{count} tokens",
            metaVersion: "v{version}",
            metaUpdated: "更新于 {time}",
            metaSource: "来源 {path}",
            attachments: "{count} 个附件",
            showBody: "查看正文",
            hideBody: "收起正文",
            bodyLoading: "正在读取正文…",
            bodyEmpty: "该定义没有正文",
            bodyFailed: "正文读取失败",
            bodyAriaLabel: "技能定义正文（原始 Markdown）",
        },
        instanceResources: {
            actionFailed: "操作失败，请稍后重试",
            cancel: "取消",
            close: "关闭",
            delete: "删除",
            columnName: "名称",
            columnCreated: "创建时间",
            columnUpdated: "更新时间",
            columnActions: "操作",
            writeAtomMissing: "当前账号缺动作原子 {atom}（CP 写面要它，这里只禁用不隐藏）",
            writeGateLoading: "正在读取权限，稍候即可操作（尚未判定，不代表账号缺权限）",
            writeGateError: "权限读取失败，暂时无法判定写权限。",
            writeGateRetry: "重试",
            credentials: {
                title: "实例凭据",
                subtitle:
                    "实例级凭据：只有实例级资源（平台智能体、实例 MCP 注册表）能引用；不是个人凭据的提权副本，也不能被个人凭据替代。",
                count: "{count} 份凭据",
                emptyTitle: "实例层还没有凭据",
                emptyBody: "实例级资源需要凭据时，先在这里建一份；它不会出现在个人凭据列表里。",
                emptyCta: "创建第一份实例凭据",
                createCta: "新建凭据",
                createTitle: "新建实例凭据",
                createBody: "凭据值只写入一次，之后只能通过「查看」按次取明文。",
                fieldLabel: "名称",
                fieldLabelPlaceholder: "例如：内部 MCP 网关",
                fieldKind: "类型",
                kindToken: "令牌",
                kindKeyPair: "密钥对",
                fieldTier: "交付方式",
                tierLease: "仅租借（默认，不落明文）",
                tierReveal: "可取明文（需二次确认）",
                fieldToken: "令牌值",
                fieldAccessKey: "Access Key",
                fieldSecretKey: "Secret Key",
                createSubmit: "创建",
                created: "实例凭据已创建",
                deleted: "实例凭据已删除",
                columnKind: "类型",
                references: "{count} 处引用",
                reveal: "查看明文",
                revealTitle: "查看凭据明文",
                revealBody: "明文只显示这一次，请确认当前环境安全。",
                revealPassword: "登录密码（二次确认）",
                revealSubmit: "确认查看",
                revealOnceNote: "关闭弹窗后无法再次查看，只能重新创建。",
                revealFailed: "取明文失败：密码错误或权限不足",
                deleteTitle: "删除实例凭据",
                deleteBody: "删除「{label}」后，引用它的实例资源会立即失效。此操作不可撤销。",
            },
            agents: {
                title: "平台智能体",
                subtitle:
                    "平台智能体属于整个实例，只有实例管理员能创建。任何工作区要用它，都要先在该工作区的「智能体」面板里点「绑定到此工作区」。你自己创建的智能体不在本页，见：",
                // 940-F12（task-1122）：成员页那 3 行也叫「智能体」，与本页的「0 个平台智能体」
                // 词形相近却不指同一集合 ⇒ 入口文案必须自带限定词，不能只写「组织成员」。
                orgMembersLink: "组织成员（含个人智能体）",
                count: "{count} 个平台智能体",
                emptyTitle: "还没有平台智能体",
                emptyBody:
                    "平台智能体建好后，要在目标工作区的「智能体」面板里点「绑定到此工作区」才能使用。这是正常的 —— 个人智能体不在这里，它们按组织归属出现在成员名录里。",
                emptyCta: "创建第一个平台智能体",
                fieldName: "名称",
                fieldNamePlaceholder: "例如：代码评审助手",
                createCta: "新建平台智能体",
                createTitle: "新建平台智能体",
                createBody:
                    "创建后全平台可引用；它不会自动出现在工作区里，需要在目标工作区的「智能体」面板里绑定后才能使用。",
                createSubmit: "创建",
                created: "平台智能体已创建",
                deleted: "平台智能体已删除",
                columnModel: "默认模型",
                // task-401 / `D-1248`：创建时选模型（provider＞连接＞模型）。编辑半是 CP 缺口
                // （PATCH 只收 documents，task-413），所以这里只有创建面的文案。
                fieldModel: "默认模型（可选）",
                modelHint: "留空 = 沿用平台默认模型偏好；选了就是这条智能体的模型意图。",
                modelProviderLabel: "提供方",
                modelConnectionLabel: "连接",
                modelNameLabel: "模型",
                modelRestrict: "只允许这个模型",
                modelIncomplete: "提供方、连接、模型要一起选，或一起留空。",
                modelNoConnections:
                    "没有可用的对话连接。可留空沿用平台默认，或先到「模型与连接」建一个。",
                modelLoadFailed: "模型目录没加载出来。可留空沿用平台默认，或重试。",
                // task-401 编辑半（cp-1 task-413 / dedd832a5 已把模型三字段接进 PATCH）。
                editCta: "编辑模型意图",
                editTitle: "编辑模型意图",
                editBody: "修改这条智能体的默认模型与可用模型范围。名称与说明不在这里修改。",
                currentIntent: "当前模型意图",
                currentIntentNone: "未设置（沿用平台默认）",
                currentWhitelist: "当前白名单：{value}",
                currentWhitelistNone: "不限制",
                clearModel: "清除模型意图（回到平台默认）",
                editWhitelistHint: "换模型会清掉旧白名单；勾「只允许这个模型」则写成新白名单。",
                editNoChange: "选满三段，或勾选清除，才有可写的改动。",
                editSubmit: "保存",
                updated: "模型意图已更新",
                presetGuard: "系统预置智能体的模型意图不可修改。",
                // task-402 / D-1243 G2：实例档技能绑定面（scope 由服务端派生，UI 不选层）。
                skillsCta: "管理技能",
                skillsTitle: "技能绑定",
                skillsBody:
                    "「{name}」的技能。实例档绑定对所有工作区生效；层级由服务端派生，这里不选。",
                skillsEmpty: "该主体暂无技能绑定",
                skillsBind: "绑定",
                skillsUnbind: "解绑",
                skillsSelectPlaceholder: "选择要绑定的技能",
                skillsScopeInstance: "实例级",
                skillsScopeWorkspace: "工作区级",
                skillsSourceInstance: "实例技能",
                skillsSourceWorkspace: "工作区技能",
                skillsTokens: "约 {tokens} tokens",
                skillsLoadFailed: "技能绑定没加载出来。",
                skillsRetry: "重试",
                skillsCatalogFailed: "实例技能库没加载出来，暂时不能新绑；已绑的照常显示。",
                skillsNoCandidates: "实例库里没有可绑的技能（已绑的不重复列出）。",
                skillsBound: "技能已绑定",
                skillsUnbound: "技能已解绑",
                skillsBindFailed: "绑定失败",
                skillsUnbindFailed: "解绑失败",
                skillsNotFound: "技能或绑定不存在，或无权查看",
                skillsExists: "该技能在这个层级已经绑过了",
                skillsForbidden: "需要实例管理员授权（MANAGE_AGENT_PRINCIPALS）",
                // task-402 真 HTTP 照出：名字契约是字母/汉字/数字，违者 400 INVALID_NAME_FORMAT。
                nameHint: "只能用字母、汉字与数字，不能以数字开头，不含空格或符号。",
                nameInvalid: "名称格式不正确：只能用字母、汉字与数字，且不能以数字开头。",
                disabled: "已停用",
                deleteTitle: "删除平台智能体",
                deleteBody:
                    "删除「{name}」后，绑定了它的工作区都会失去这个智能体。此操作不可撤销。",
            },
            mcp: {
                title: "实例 MCP 注册表",
                subtitle:
                    "实例级 MCP 服务：所有工作区默认继承；工作区可用同名覆盖。只可引用实例凭据。",
                // task-447（D-1286）：非管理员是**只读**视图（读面契约对已认证调用者开放），
                // 写面门槛在此非阻断点名**能力位**（本面 CP 没有动作原子门，不编造原子名）。
                // task-18（C-4 同族）：点名能力位用**用户语言**（「实例管理员」），不写 wire 标识
                // `instance:admin` —— 后者是把内部命名空间印给用户，与 403 正文同一条判据。
                writeRequiresCapability: "只读视图：注册或删除实例 MCP 服务需要实例管理员能力。",
                count: "{count} 个服务",
                emptyTitle: "还没有实例级 MCP 服务",
                emptyBody: "注册后所有工作区默认继承；需要专属配置时在工作区侧用同名覆盖。",
                emptyCta: "注册第一个 MCP 服务",
                fieldName: "名称",
                fieldNamePlaceholder: "例如：internal-docs",
                fieldTransport: "传输方式",
                fieldUrl: "地址",
                fieldUrlPlaceholder: "例如：https://example.com/mcp",
                fieldCredential: "引用凭据",
                credentialNone: "不引用凭据",
                credentialHint: "只列出实例凭据：个人凭据不能挂到实例级服务上。",
                createCta: "注册 MCP 服务",
                createTitle: "注册实例级 MCP 服务",
                createBody: "名称是唯一标识；同名条目由工作区覆盖，不是新增一条。",
                createSubmit: "注册",
                created: "实例级 MCP 服务已注册",
                deleted: "实例级 MCP 服务已删除",
                columnTransport: "传输方式",
                columnUrl: "地址",
                transportHttp: "HTTP",
                transportSse: "SSE",
                transportStdio: "stdio",
                disabled: "已停用",
                deleteTitle: "删除实例级 MCP 服务",
                deleteBody: "删除「{name}」后，继承它的工作区会失去该服务。此操作不可撤销。",
            },
        },
        export: "导出",
        import: "导入",
        exportSettings: "导出设置",
        exportChats: "导出会话",
        // task-76：CP 无批量会话导出能力（只有单会话 Markdown 导出 + 孤儿 service），
        // 故该按钮改为停用 + 常显此说明。措辞只说当前可做的动作，不写「即将支持」这类未来态。
        exportChatsUnavailable:
            "批量会话导出暂未实现；需要导出单个会话时，在会话输入框里发送 {command} 命令（下载 Markdown 文件）。",
        noDocuments: "暂无文档",
        importPreview: "导入预览",
        importFile: "文件",
        importSize: "大小",
        importChats: "会话",
        importMessages: "消息数",
    },
    "en-US": {
        /**
         * task-168 (F-18): unified settings error surface. Two shapes:
         * ① 404 / MOCK_ENDPOINT_MISSING ⇒ backend gap (neutral dashed card + explainer
         *    dialog, mirroring the nav gap pattern; no retry, no code/detail rendered);
         * ② anything else ⇒ localized copy + retry/refresh outlet; never the raw detail.
         */
        errorSurface: {
            gapTitle: "This content is unavailable",
            gapBody:
                "This page needs a server capability that is not available yet. It is not a configuration or network problem and needs no retry; the page recovers once it ships. Dimmed entries in the left nav belong to the same group.",
            gapMore: "What does this mean?",
            gapDialogTitle: "Why is this page unavailable?",
            gapDialogBody:
                "Pages like this are planned but not yet provided by the server. The page does not break because of it; it becomes available automatically once the server side supports it.",
            dialogDismiss: "Got it",
            generic: "The request failed; retry, or contact an administrator if it keeps failing.",
            forbidden: "You do not have permission to view this content.",
            retry: "Retry",
            refresh: "Refresh",
        },
        configLockTitle: "Config locks",
        configLockSubtitle:
            "A locked key follows workspace > workspace-default > personal > instance > code default; environment-variable locks and administrator locks always take precedence.",
        configLockDomain: "Domain",
        configLockCount: "{count} locked key(s)",
        configLockRefresh: "Refresh",
        configLockKey: "Key",
        configLockValue: "Effective value",
        configLockState: "Lock",
        configLockAction: "Action",
        configLockNoValue: "Not set",
        configLockUnlocked: "Not locked",
        configLockLock: "Lock",
        configLockEdit: "Edit",
        configLockFormTitle: "Lock {key}",
        configLockValueHint:
            "The value is written to the instance layer; this page is its only writer while locked.",
        configLockReason: "Lock reason (required, max 200 characters)",
        configLockReasonHint:
            "Users who can see this key will see the reason; do not put credentials or internal secrets here.",
        configLockClearValue:
            "Also clear the instance value on unlock (fall back to the code default)",
        configLockSave: "Save lock",
        configLockUnlock: "Unlock",
        configLockCancel: "Cancel",
        configLockSaved: "Lock saved",
        configLockRemoved: "Lock removed",
        configLockForbiddenTitle: "Administrator permission required",
        configLockForbiddenBody:
            "Config locks are ADMIN-only; ordinary config pages still show locked keys and their reason.",
        configLockReasonINSTANCE_ONLY: "Instance only",
        configLockReasonENV_LOCKED: "Env overridden",
        configLockReasonWHOLE_UNIT: "Whole-unit config",
        configLockReasonSECRET_KEY: "Credential key",
        configLockReasonNOT_OVERRIDABLE: "Not overridable",
        configLockReasonNO_SCHEMA: "No schema",
        adminLockedBadge: "Admin locked",
        adminLockValueAtInstance: "Value pinned at the instance layer",
        adminLockReason: "Admin locked: {reason}",
        importExport: "Import / Export (instance layer)",
        exportConfig: "Export Config",
        exportIncludeSecrets: "Include plaintext secrets",
        importConfig: "Import Config",
        importDone: "Import finished",
        importDoneDetail: "Import complete: {imported} added, {skipped} skipped",
        loadFailed: "Failed to load configuration. Please retry.",
        importFailed: "Import failed",
        exportDone: "Export finished",
        exportFailed: "Export failed",
        command: "Command",
        args: "Arguments",
        enabled: "Enabled",
        disabled: "Disabled",
        removeServer: "Remove",
        knowledgeBase: "Knowledge Base",
        knowledgeDeleteWarning:
            "Deleting this document also removes its chunks; this cannot be undone.",
        skills: {
            title: "Skills",
            subtitle:
                "Instance-scope skill definitions, visible to every authenticated caller. The list carries no body; read it on demand.",
            count: "{count} definitions",
            loading: "Loading skill definitions…",
            emptyTitle: "No instance-scope skill definitions yet",
            emptyBody:
                "Definitions can only be written through “Import skills”: with the “Manage instance skill library” permission you can submit a JSON batch from the top-right entry.",
            errorTitle: "Failed to load skill definitions",
            retry: "Retry",
            readOnlyNote:
                "The only write surface is import: create and update both go through the import endpoint (batched, idempotent by name; re-importing a name updates instead of conflicting). Skill bindings are not on this page.",
            import: {
                entry: "Import skills",
                entryHint:
                    "Paste or pick a batch of skill definitions (JSON); imports are idempotent by name",
                disabledReason:
                    "No import right, so the entry is disabled: writing the library needs the “Manage instance skill library” permission. Next step: ask an instance administrator to grant it on the roles page, then reload this page.",
                title: "Import skill definitions",
                subtitle:
                    "Paste or pick one JSON batch (at most {max} items). This is the only way definitions are written; imports are idempotent by name.",
                fileLabel: "Read from a file",
                fileHint:
                    "Accepts a .json batch. This page neither unzips archives nor parses md: this entry takes a JSON batch, not a file package.",
                jsonLabel: "Definition batch (JSON)",
                jsonPlaceholder: "Paste the skill definition batch (JSON) here…",
                exampleLabel: "Example (copy and edit)",
                exampleHint:
                    "The example carries only the required fields; version, contentHash, bodyTokensEst and oversize are computed server-side and ignored if sent.",
                submit: "Start import",
                submitting: "Importing…",
                cancel: "Cancel",
                close: "Close",
                hintIdempotent:
                    "Re-importing the same name is an idempotent update: unchanged content answers unchanged and the version stays put, so a duplicate name is never a conflict.",
                hintOversize:
                    "An oversized body does not fail the whole batch: that item alone is rejected while the rest still applies; above roughly 5000 tokens the definition is only marked oversize, never rejected or truncated.",
                hintPermission:
                    "Without write rights the whole batch is rejected and nothing is stored.",
                errorCode: "Error code: {code}",
                draftErrorTitle: "Local pre-check failed",
                draftErrorHint: "Position: {hint}",
                resultTitle: "Import finished",
                resultSummary:
                    "created {created} · updated {updated} · unchanged {unchanged} · rejected {rejected}",
                resultOversize: "{count} item(s) over the body budget (marked, still usable)",
                rejectedTitle: "{count} item(s) rejected",
                rejectedNote:
                    "Item-level rejections do not undo the batch: the created/updated counts above already applied.",
                error: {
                    forbidden: {
                        title: "No import right",
                        body: "The server refused this import: the current account holds no write right on the instance skill library.",
                        action: "Ask an instance administrator to grant the “Manage instance skill library” permission at instance scope; if you meant a workspace-private library, do it from the workspace settings.",
                    },
                    batchTooLarge: {
                        title: "At most 64 items per batch",
                        body: "This batch is over the limit, so the server refuses the whole request (not item by item).",
                        action: "Split it into batches of at most 64 items; re-importing the same names is idempotent, so splitting does not duplicate anything.",
                    },
                    invalidRequest: {
                        title: "Request shape rejected",
                        body: "definitionScope and skills are required; a workspace scope also needs workspaceId.",
                        action: "Check the JSON for a missing definitionScope or skills; this page only imports into the instance library, so the scope type is instance.",
                    },
                    sessionExpired: {
                        title: "Session expired",
                        body: "The server requires re-authentication.",
                        action: "Sign in again and retry; a batch either applies or is refused, never half-stored.",
                    },
                    network: {
                        title: "Network or service unavailable",
                        body: "The request never got a server response.",
                        action: "Retry shortly; if it keeps failing, check the CP health endpoint first, then the browser network panel.",
                    },
                    fallback: {
                        title: "Import failed",
                        body: "The server refused this import (HTTP {status}).",
                        action: "Expand the technical details and report the error code with the timestamp to an administrator; the English detail stays in the server log and is never rendered here.",
                    },
                },
                rejected: {
                    nameInvalid:
                        "Name is not valid: lowercase kebab-case, and it must match the source directory name",
                    descriptionRequired: "description is missing: the listing line depends on it",
                    descriptionTooLong: "description exceeds 1024 characters",
                    descriptionEdgeWhitespace: "description must not start or end with whitespace",
                    descriptionControlCharacter:
                        "description must not contain line breaks or control characters",
                    bodyEmpty: "The body is empty (the body is what follows the frontmatter)",
                    bodyTooLarge: "The body exceeds 262144 characters",
                    attachmentInvalid:
                        "The attachment manifest is not valid (relative path, 64-hex sha256, kind of reference/script/asset)",
                    sourcePathInvalid:
                        "sourcePath is not valid: it must be workspace-relative (no .., no drive prefix) and match the definition directory name",
                    trustedForbidden:
                        "Only an instance administrator may import trusted (verified) templates",
                    trustedNotAllowed:
                        "The personal library rejects the trusted key outright: even trusted=false fails the whole batch with 400 (P-189-1) — remove the key and import again",
                    jsonInvalid: "Not valid JSON",
                    shapeInvalid:
                        "Batch shape is wrong: it needs definitionScope (type instance or user) and a skills array whose entries carry name/description/body/sourcePath",
                    batchTooLarge: "Over the 64-item limit",
                    readFailed: "Could not read the file",
                    unknown: "Unknown rejection code ({code})",
                },
            },
            badgeOversize: "Body over budget",
            badgeTrusted: "Trusted source",
            badgeInstance: "Instance",
            badgeWorkspace: "Workspace-private",
            metaTokens: "body ≈{count} tokens",
            metaVersion: "v{version}",
            metaUpdated: "updated {time}",
            metaSource: "source {path}",
            attachments: "{count} attachments",
            showBody: "Show body",
            hideBody: "Hide body",
            bodyLoading: "Loading body…",
            bodyEmpty: "This definition has no body",
            bodyFailed: "Failed to load the body",
            bodyAriaLabel: "Skill definition body (raw Markdown)",
        },
        instanceResources: {
            actionFailed: "Action failed. Please try again.",
            cancel: "Cancel",
            close: "Close",
            delete: "Delete",
            columnName: "Name",
            columnCreated: "Created",
            columnUpdated: "Updated",
            columnActions: "Actions",
            writeAtomMissing:
                "This account lacks the action atom {atom} (CP requires it on writes; disabled, not hidden)",
            writeGateLoading:
                "Reading permissions; actions unlock once resolved (not yet decided, this does not mean the account lacks permission)",
            writeGateError: "Could not read permissions, so write access cannot be decided yet.",
            writeGateRetry: "Retry",
            credentials: {
                title: "Instance credentials",
                subtitle:
                    "Instance-scope credentials: only instance-scope resources (platform agents, instance MCP registry) may reference them. They are not elevated copies of personal credentials, and personal credentials cannot replace them.",
                count: "{count} credentials",
                emptyTitle: "No instance credentials yet",
                emptyBody:
                    "Create one here before an instance resource needs a credential; it never shows up in your personal list.",
                emptyCta: "Create the first instance credential",
                createCta: "New credential",
                createTitle: "New instance credential",
                createBody:
                    "The secret is written once; afterwards the plaintext can only be fetched per use via Reveal.",
                fieldLabel: "Name",
                fieldLabelPlaceholder: "e.g. internal MCP gateway",
                fieldKind: "Kind",
                kindToken: "Token",
                kindKeyPair: "Key pair",
                fieldTier: "Delivery tier",
                tierLease: "Lease only (default, no plaintext at rest)",
                tierReveal: "Revealable (extra confirmation)",
                fieldToken: "Token value",
                fieldAccessKey: "Access key",
                fieldSecretKey: "Secret key",
                createSubmit: "Create",
                created: "Instance credential created",
                deleted: "Instance credential deleted",
                columnKind: "Kind",
                references: "{count} references",
                reveal: "Reveal plaintext",
                revealTitle: "Reveal credential plaintext",
                revealBody:
                    "The plaintext is shown once. Make sure the current environment is safe.",
                revealPassword: "Account password (step-up)",
                revealSubmit: "Reveal",
                revealOnceNote:
                    "Once this dialog closes the plaintext cannot be shown again; recreate it instead.",
                revealFailed: "Reveal failed: wrong password or insufficient permission",
                deleteTitle: "Delete instance credential",
                deleteBody:
                    'Deleting "{label}" immediately breaks every instance resource that references it. This cannot be undone.',
            },
            agents: {
                title: "Platform agents",
                subtitle:
                    "Platform agents belong to the whole instance and only an instance administrator can create one. To use one in a workspace, bind it first from that workspace's Agents panel via “Bind to this Workspace”. Agents you created yourself are not listed here; see:",
                // 940-F12 (task-1122): the members page calls its own rows "agents" too, so the
                // outbound link must carry a qualifier instead of the bare "Org members".
                orgMembersLink: "Org members (incl. personal agents)",
                count: "{count} platform agent(s)",
                emptyTitle: "No platform agents yet",
                emptyBody:
                    "Once a platform agent exists, bind it from the target workspace's Agents panel via “Bind to this Workspace” before it can be used. Zero here is normal — personal agents live in the org member roster instead.",
                emptyCta: "Create the first platform agent",
                fieldName: "Name",
                fieldNamePlaceholder: "e.g. code review assistant",
                createCta: "New platform agent",
                createTitle: "New platform agent",
                createBody:
                    "Once created it can be referenced platform-wide; it does not show up in a workspace automatically and has to be bound from that workspace's Agents panel first.",
                createSubmit: "Create",
                created: "Platform agent created",
                deleted: "Platform agent deleted",
                columnModel: "Default model",
                fieldModel: "Default model (optional)",
                modelHint:
                    "Leave empty to inherit the platform default model preference; picking one sets this agent's model intent.",
                modelProviderLabel: "Provider",
                modelConnectionLabel: "Connection",
                modelNameLabel: "Model",
                modelRestrict: "Allow only this model",
                modelIncomplete:
                    "Pick provider, connection and model together, or leave all three empty.",
                modelNoConnections:
                    "No usable chat connection. Leave it empty to inherit the platform default, or create one under Models & connections first.",
                modelLoadFailed:
                    "The model catalog did not load. Leave it empty to inherit the platform default, or retry.",
                editCta: "Edit model intent",
                editTitle: "Edit model intent",
                editBody:
                    "Change this agent's default model and which models it may use. Name and description are not edited here.",
                currentIntent: "Current model intent",
                currentIntentNone: "Not set (inherits the platform default)",
                currentWhitelist: "Current whitelist: {value}",
                currentWhitelistNone: "Unrestricted",
                clearModel: "Clear model intent (back to the platform default)",
                editWhitelistHint:
                    'Changing the model clears the old allow-list; tick "Allow only this model" to write a new one.',
                editNoChange: "Pick all three, or tick clear, so there is something to write.",
                editSubmit: "Save",
                updated: "Model intent updated",
                presetGuard: "A system preset agent's model intent cannot be changed.",
                skillsCta: "Manage skills",
                skillsTitle: "Skill bindings",
                skillsBody:
                    "Skills of \u201c{name}\u201d. An instance-scope binding applies to every workspace; the server derives the tier, this face does not choose it.",
                skillsEmpty: "This agent has no skill binding yet",
                skillsBind: "Bind",
                skillsUnbind: "Unbind",
                skillsSelectPlaceholder: "Select a skill to bind",
                skillsScopeInstance: "Instance scope",
                skillsScopeWorkspace: "Workspace scope",
                skillsSourceInstance: "Instance skill",
                skillsSourceWorkspace: "Workspace skill",
                skillsTokens: "~{tokens} tokens",
                skillsLoadFailed: "The skill bindings did not load.",
                skillsRetry: "Retry",
                skillsCatalogFailed:
                    "The instance skill library did not load, so nothing new can be bound; existing bindings still show.",
                skillsNoCandidates:
                    "No bindable skill left in the instance library (already bound ones are not listed again).",
                skillsBound: "Skill bound",
                skillsUnbound: "Skill unbound",
                skillsBindFailed: "Binding failed",
                skillsUnbindFailed: "Unbinding failed",
                skillsNotFound: "The skill or binding does not exist, or is not visible to you",
                skillsExists: "That skill is already bound at this tier",
                skillsForbidden:
                    "Instance administrator authority is required (MANAGE_AGENT_PRINCIPALS)",
                nameHint:
                    "Letters, Chinese characters and digits only; must not start with a digit; no spaces or symbols.",
                nameInvalid:
                    "Invalid name: use letters, Chinese characters and digits only, and don't start with a digit.",
                disabled: "Disabled",
                deleteTitle: "Delete platform agent",
                deleteBody:
                    'Deleting "{name}" removes it from every workspace that bound it. This cannot be undone.',
            },
            mcp: {
                title: "Instance MCP registry",
                subtitle:
                    "Instance-scope MCP servers: inherited by every workspace by default, and a workspace can override one by the same name. Only instance credentials may be referenced.",
                // task-447 (D-1286): non-admins get a read-only view; the write gate names the
                // capability (this face has no action-atom gate in CP, so no atom name is invented).
                // task-18 (C-4 same family): name the capability in user language, never the wire token.
                writeRequiresCapability:
                    "Read-only view: registering or removing instance MCP servers requires the instance-admin capability.",
                count: "{count} servers",
                emptyTitle: "No instance-scope MCP servers yet",
                emptyBody:
                    "Once registered, every workspace inherits it; override with the same name on the workspace side when needed.",
                emptyCta: "Register the first MCP server",
                fieldName: "Name",
                fieldNamePlaceholder: "e.g. internal-docs",
                fieldTransport: "Transport",
                fieldUrl: "URL",
                fieldUrlPlaceholder: "e.g. https://example.com/mcp",
                fieldCredential: "Credential",
                credentialNone: "No credential",
                credentialHint:
                    "Only instance credentials are listed: personal credentials cannot be attached to an instance-scope server.",
                createCta: "Register MCP server",
                createTitle: "Register instance-scope MCP server",
                createBody:
                    "The name is the unique key; a same-named entry is an override, not an additional server.",
                createSubmit: "Register",
                created: "Instance-scope MCP server registered",
                deleted: "Instance-scope MCP server deleted",
                columnTransport: "Transport",
                columnUrl: "URL",
                transportHttp: "HTTP",
                transportSse: "SSE",
                transportStdio: "stdio",
                disabled: "Disabled",
                deleteTitle: "Delete instance-scope MCP server",
                deleteBody:
                    'Deleting "{name}" makes inheriting workspaces lose the server. This cannot be undone.',
            },
        },
        export: "Export",
        import: "Import",
        exportSettings: "Export Settings",
        exportChats: "Export Sessions",
        // task-76: CP has no bulk session export (only per-session Markdown export + an
        // unwired orphan service), so this button is disabled with this copy shown. The copy
        // states what is possible today, never a "coming soon" future tense.
        exportChatsUnavailable:
            "Bulk session export is not implemented yet; to export a single session, send the {command} command in that session's composer (it downloads a Markdown file).",
        noDocuments: "No documents",
        importPreview: "Import Preview",
        importFile: "File",
        importSize: "Size",
        importChats: "Sessions",
        importMessages: "Messages",
    },
};
