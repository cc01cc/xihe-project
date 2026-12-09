export const messages = {
    "zh-Hans": {
        // PLAN-0772 M2：资源模块（搬出 /settings 之后的新顶层入口）。
        // tab 文案写**所属主体**（我的 / 本工作区 / 全平台），不写层名 —— 这是用户 7/7 表态
        // 里唯一被改的一条（Q4 技能也要分层），其余四屏沿用同一套措辞。
        resources: {
            navGroup: "资源",
            navGroupPersonal: "个人资源",
            // task-1494：MCP 归到「工具」组（设计 §1）。阶段二（task-1566）在同一组加入
            // 「内置工具」入口 —— 复用既有 tool-faces 配置面，文案键 `settings.builtInTools`。
            navGroupTools: "工具",
            // task-1686：内置工具配置面（/resources/tool-faces）。复用既有 ToolFacesView，
            // 但标题/说明/只读提示按资源区语境措辞；写权仍只认 MANAGE_WORKSPACE_POLICY。
            builtInTools: {
                title: "内置工具",
                description:
                    "全平台内置工具的动作类别与形态；未分类工具默认 ask 且不能复用，需实例管理员显式分类。",
                readOnly:
                    "只读：只有实例管理员可以修改工具分类。你可以查看当前分类，保存入口不显示。",
            },
            toolDescriptors: {
                title: "内置工具",
                description:
                    "按每个工具自己的参数架构配置。实例定义默认值与硬边界，工作区只能收紧，会话只设定实际值；每项显示当前生效值与来源层。",
                listTitle: "工具",
                loading: "正在读取工具描述…",
                empty: "暂无工具描述",
                loadFailed: "工具描述加载失败，请稍后重试。",
                saveFailed: "工具配置保存失败，请检查边界后重试。",
                saved: "工具配置已保存",
                refresh: "刷新",
                save: "保存",
                saving: "保存中…",
                readOnly: "当前层只读：你的权限不足以修改这一层的工具配置。",
                noParameters: "该工具没有可配置的运行参数。",
                selectHint: "从左侧选择一个工具查看参数与来源层。",
                effective: "生效值",
                value: "实际值",
                revision: "修订 {n}",
                levels: "可配置层：{levels}",
                layerInstance: "实例层",
                layerWorkspace: "工作区层",
                layerSession: "会话层",
                sourceInstanceDefault: "实例默认",
                sourceInstanceValue: "实例值",
                sourceWorkspaceDefault: "工作区默认",
                sourceSessionValue: "会话实际值",
            },
            modelTemplates: {
                navLabel: "请求模板",
                description:
                    "查看平台内置、工作区默认与个人请求模板。存储仍在 model-config；CP 的 ApiRequestTemplateService 继续负责内建、修订、绑定与 Session 固定。",
                refresh: "刷新",
                loading: "正在读取请求模板…",
                partialInstance: "平台层模板未读取，列表可能不完整。",
                partialUser: "个人层模板未读取，列表可能不完整。",
                partialWorkspaceDefault: "工作区默认层模板未读取，列表可能不完整。",
                partialWorkspace: "本工作区层绑定未读取，引用可能不完整。",
                partialConnections: "连接列表读取失败，引用只显示连接 id。",
                partialSessions: "会话列表读取失败，Session 固定引用未统计。",
                partialGeneric: "有一部分内容暂时无法加载，结果可能不完整。",
                searchPlaceholder: "搜索名称、说明或 API 类型",
                filterAll: "全部",
                filterBuiltin: "内置",
                filterCustom: "自定义",
                groupBuiltin: "平台内置",
                groupWorkspaceDefault: "工作区默认",
                groupMine: "我的模板",
                groupWorkspace: "本工作区模板",
                builtinBadge: "内置",
                customBadge: "自定义",
                sourceInstance: "平台层",
                sourceWorkspaceDefault: "工作区默认层",
                sourceUser: "我的层",
                sourceWorkspace: "本工作区层",
                statusDraft: "草稿",
                statusPublished: "已发布",
                currentRevision: "当前修订",
                latestPublished: "最新发布",
                revisionCount: "修订数",
                referenceCount: "引用数",
                revisionSummary: "本修订 {selected} · 全部 {total}",
                revisions: "版本历史",
                revisionVersion: "v{n}",
                revisionRefs: "{count} 条引用",
                references: "引用",
                referencesEmpty: "当前没有发现引用。",
                referencesEmptyRevision: "本修订没有引用；该模板其他修订共有 {count} 条引用。",
                referencesScopeNote:
                    "引用来自 model-config 的 connectionDefaultTemplates、providerModelBindings 与会话固定字段。CP 在派发时仍有最终解析权，本页不重算优先级。",
                refKindConnectionDefault: "连接默认模板",
                refKindModelBinding: "按模型绑定",
                refKindSessionPin: "Session 固定",
                refBindingSession: "Session",
                refModel: "模型 {model}",
                refConnectionUnknown: "连接 {id}（当前不可见）",
                refVersion: "v{version}",
                refBindingLayer: "绑定层：{layer}",
                refTemplateLayer: "模板层：{layer}",
                effectiveTitle: "生效模板与来源",
                effectiveBody:
                    "每条绑定记录自带层、模板 id 与版本；被引用的版本就是该绑定的生效版本。没有显式绑定时由 CP 回落到内置默认。",
                diffTitle: "版本差异",
                diffPrevious: "与上一修订对比",
                diffBuiltin: "与平台内置对比",
                diffNoBase: "没有可对比的基线：这是首个修订，且同一 API 类型没有内置模板。",
                diffSame: "两个修订的正文相同。",
                rawJson: "原始 JSON（只读）",
                rawJsonHint: "原始 JSON 只作为高级查看入口；普通流程使用默认模板与引导副本。",
                copyToMine: "创建我的副本",
                editInSettings: "在设置中编辑",
                editTemplate: "编辑模板",
                newTemplate: "新建模板",
                editorTitle: "请求模板编辑器",
                editorDescription:
                    "创建、复制和发布请求模板。存储仍在 model-config；连接默认与按模型绑定继续在设置中维护。",
                editorLoading: "正在读取模板…",
                editorLoadFailed: "模板读取失败，暂时无法编辑。",
                editorUntitled: "未命名请求模板",
                editorDefaultUnavailable: "此 API Type 的内置模板不可用",
                editorNameRequired: "请输入模板名称",
                editorValidationFailed: "模板校验请求失败",
                editorFallbackEmpty: "尚未选中模板：新建一个，或从左侧选择已有版本",
                editorTemplates: "请求模板",
                editorName: "名称",
                editorDescriptionLabel: "说明",
                editorSource: "API 请求 JSON 原文",
                editorRawHelpShort: "保存草稿保留原文；发布前校验并生成新版本。",
                editorAbout: "关于模板",
                editorRawHelp:
                    "保存草稿保留原文；发布时校验 API Type。编辑已发布版本会生成新版本。模板只能改请求体（bodySource 与变量绑定），响应与流式形状由 apiType 固定，不能通过模板修改。",
                editorBuiltinReadonly: "内置模板只读。需要修改时，请复制为我的模板。",
                editorBuiltinSection: "内置模板（只读）",
                editorCopyToMine: "复制为我的模板",
                editorCopyName: "{name} 副本",
                editorCopyDescription: "基于内置模板复制，可自由修改。",
                editorCopied: "已复制为草稿，编辑后保存即可。",
                newTemplateTemplateType: "新建模板使用的 API 类型",
                builtinSuffix: "（内置）",
                editorDirty: "有未保存的修改，保存后再关闭。",
                editorDiscardConfirm: "仍有未保存修改；再次关闭将丢弃这些修改。",
                copyTitle: "以此模板创建我的副本",
                copyDescription: "正文默认沿用来源模板；只有需要改请求结构时才展开高级编辑。",
                copySuffix: "副本",
                copyName: "名称",
                copyNamePlaceholder: "例如：我的 OpenAI Chat 模板",
                copyNameRequired: "请填写名称。",
                copyDescriptionLabel: "说明（可选）",
                copyAdvanced: "高级：编辑原始 JSON",
                copyAdvancedHint: "严格 JSON；变量槽位沿用现有规则，发布前会走 CP 校验。",
                copyBodyRequired: "正文不能为空。",
                copySaveDraft: "保存草稿",
                copySavePublish: "保存并发布",
                copySaving: "保存中…",
                copyCancel: "取消",
                copySaved: "副本已保存到我的模板。",
                copySaveFailed: "保存副本失败，请稍后重试。",
                copyPublishInvalid: "模板未通过校验，请查看诊断后重试。",
                copySource: "来源：{name} v{version}",
                copyDiagnostics: "校验诊断",
                emptyTitle: "还没有请求模板",
                emptyBody: "平台内置模板尚未同步，且当前层没有自定义模板。",
                noMatchTitle: "没有匹配的模板",
                noMatchBody: "调整搜索或筛选条件后再看。",
                clearFilters: "清除筛选",
                selectHint: "从左侧选择一个模板查看修订、引用与试发。",
                probeTitle: "试发",
                probeHint:
                    "用所选连接的凭据真实发送一次当前请求体，回显原始状态、响应前 200 字节与耗时。同一条连接 10 秒内只能试发一次。",
                probeConnection: "连接",
                probeNoConnections: "该 API Type 还没有可用连接，先去 Provider 里新建一条。",
                probeModel: "模型",
                probeRun: "试发",
                probeRunning: "发送中…",
                probeOutcome: "结果",
                probeOk: "成功",
                probeFailed: "失败",
                probeStatus: "HTTP 状态",
                probeElapsed: "耗时",
                probeErrorCode: "错误码",
                probeTransport: "传输错误",
                probeFirst200: "响应前 200 字节",
                probeNeedsConnection: "先选一条连接与模型，再试发。",
                probeRateLimited: "同一条连接 10 秒内只能试发一次，请稍候再试。",
            },
            contextTemplates: {
                navLabel: "上下文模板",
                title: "上下文模板库",
                description:
                    "查看平台、个人、工作区默认与本工作区保存的上下文模板修订，以及各层显式写下的默认绑定。",
                readOnlyTitle: "当前为只读投影",
                readOnlyBody:
                    "本页读取各显式层已保存的模板与默认绑定，不重新计算 CP 的运行时优先级，也不直接修改模板。模板创建、追加修订与绑定写入需要专用接口。",
                layerRulesTitle: "层规则",
                layerRuleInstance: "平台实例层可保存模板，并可用 defaultTemplate 指定平台默认。",
                layerRuleUser:
                    "个人层可保存模板，并用 userDefault 与 providerModelDefaults 指定个人默认。",
                layerRuleWorkspaceDefault:
                    "工作区默认层按设计只承载模板，不定义任何默认；当前通用写入面尚未开放这一层。",
                layerRuleWorkspace: "本工作区只承载模板，不定义任何默认；显式绑定时由 CP 解析。",
                searchPlaceholder: "搜索名称、说明、模板 id 或组件类型",
                filterAll: "全部",
                layerInstance: "平台层",
                layerUser: "我的层",
                layerWorkspaceDefault: "工作区默认层",
                layerWorkspace: "本工作区层",
                refresh: "刷新",
                loading: "正在读取上下文模板…",
                partialInstance: "平台层模板未读取，列表可能不完整。",
                partialUser: "个人层模板未读取，列表可能不完整。",
                partialWorkspaceDefault: "工作区默认层模板未读取，列表可能不完整。",
                partialWorkspace: "本工作区模板未读取，列表可能不完整。",
                partialSessions: "会话列表读取失败，Session 固定引用未统计。",
                partialGeneric: "有一部分内容暂时无法加载，结果可能不完整。",
                skipPermission: "需要实例内容读取权限",
                skipWorkspace: "需要先选择工作区",
                parseIssuesTitle: "有保存内容无法解析",
                emptyTitle: "还没有上下文模板",
                emptyBody: "当前可读层没有返回任何模板修订。",
                noMatchTitle: "没有匹配的模板",
                noMatchBody: "调整搜索或层筛选后再看。",
                clearFilters: "清除筛选",
                selectHint: "从左侧选择一个模板查看修订、组件与绑定。",
                revisionVersion: "v{n}",
                noDescription: "没有说明",
                revisionCountValue: "{count} 个修订",
                componentCount: "{count} 个组件",
                referenceCount: "{count} 条引用",
                revisionCount: "修订数",
                componentCountLabel: "组件数",
                referenceCountLabel: "引用数",
                revisionSummary: "本修订 {selected} · 全部 {total}",
                revisions: "版本历史",
                components: "组件清单",
                componentEnabled: "已启用",
                componentDisabled: "已停用",
                componentsEmpty: "该修订没有组件条目。",
                document: "模板文档",
                documentHint: "组件标记由 CP 在运行时投影，本页不展开组件内容。",
                bindings: "默认绑定与引用",
                bindingsHint:
                    "这里只列出指向该修订的显式默认和当前账号可见的 Session 固定，不包含运行时隐式回退。",
                refKindInstanceDefault: "平台默认",
                refKindUserDefault: "个人默认",
                refKindProviderModelDefault: "提供方 / 模型默认",
                refKindSessionPin: "Session 固定",
                providerModel: "提供方 {provider} · 模型 {model}",
                sessionReference: "Session：{title}",
                bindingsEmpty: "当前没有发现指向该修订的绑定或会话固定。",
                ownerTitle: "所有权边界",
                ownerBody:
                    "ContextTemplateService 仍是唯一 resolver 与内建投影；本页只展示绑定记录本身，不推导跨层生效结果。",
                rawJson: "原始修订 JSON（只读）",
                apiGapTitle: "接口尚未接入",
                apiGapBody:
                    "当前只能读取通用分层配置，尚未提供上下文模板的列表、创建、追加修订、引用反查或绑定接口。分层编辑尚未接入，本页先提供可核对的只读结果。",
            },
            // task-89：资源区两个无名地标（左侧栏 complementary、页头 banner）补可访问名。
            navScopeLabel: "资源导航面板",
            headerLabel: "资源区页头",
            // task-96：`nameAgents`（「智能体」）已删 —— 资源区不再有智能体页（用户裁定
            // 「智能体是组织成员，不是资源」）。层内名仍在 `settings.ia.resourceAgents`
            // （实例归属智能体）里，由设置域实例资源页复用。
            // task-145 / DSD-1511：D-1432 / task-41 的「已迁到工作区设置」指路文案（5 条）连同
            // 指路卡一起删除 —— 已迁层不再出现在页签与说明条，深链静默回落 INSTANCE / USER。
            // task-52 / batch-02 ③：把两条说明压成一条**可折叠摘要**（默认收起）。
            // 摘要行说明「这里有说明」，展开才给明细与直链 —— 导航说明不该压过功能主体。
            resourcesHintSummary: "{resources} 固定在本工作区层；平台 / 个人层的同类资源只读引用。",
            resourcesHintShow: "查看说明",
            resourcesHintHide: "收起说明",
            // 技能「本工作区」层只读面板（Lead 裁定一：读面补上，写面如实写明未接线）。
            workspaceSkillsTitle: "本工作区技能",
            workspaceSkillsCount: "{count} 个",
            workspaceSkillsSubtitle: "这里只读列出本工作区自建的技能定义。",
            workspaceSkillsWriteUnavailable:
                "本页只读，不提供导入或编辑入口。技能导入在“我的技能”或“全平台技能”页；导入哪一层由导入文件指定的作用域决定，本页不会预先填入工作区作用域。",
            workspaceSkillsLoading: "正在读取本工作区技能…",
            workspaceSkillsForeignIgnored:
                "接口返回了 {count} 条不属于本工作区的条目，已忽略（本层只显示本工作区自建的定义）。",
            workspaceSkillsErrorTitle: "读取本工作区技能失败",
            workspaceSkillsRetry: "重试",
            workspaceSkillsEmptyTitle: "本工作区还没有技能",
            workspaceSkillsEmptyBody:
                "本工作区自建的技能会出现在这里。只有接口正常返回空列表时才显示这句话。",
            breadcrumbRoot: "资源",
            breadcrumbLabel: "面包屑",
            layerUser: "我的",
            layerWorkspace: "本工作区",
            layerInstance: "全平台",
            layerTab: {
                credentials: {
                    USER: "我的凭据",
                    WORKSPACE: "本工作区凭据",
                    INSTANCE: "全平台凭据",
                },
                mcp: { WORKSPACE: "本工作区 MCP", INSTANCE: "全平台 MCP" },
                skills: {
                    USER: "我的技能",
                    WORKSPACE: "本工作区技能",
                    INSTANCE: "全平台技能",
                },
                // task-96：`agents` 段已删 —— `ResourceLayerTabs` 的 `resourceId` 是 `ResourceId`，
                // 智能体撤出资源面后这个键**物理不可达**（三层标签由落点页各自持有）。
            },
            tabsLabel: "资源层",
            disabledHint: "这些层当前不可切换，下方说明了原因。",
            // task-1132 / A-08：原句是配置层口吻（「该层的数据按工作区归属」），用户读不懂
            // 「层」与「归属」在这里指什么。改成「这类资源属于某个工作区」+ 下一步动作。
            reasonNoWorkspace: "这类资源属于某个工作区，请先在工作台选择或创建一个工作区",
            // task-22（C-4 同族，树外）：点名能力位用用户语言，不写 wire 标识 instance:admin。
            reasonCapability: "需要实例管理员能力",
            skills: {
                panelMine: "我的技能",
                subtitleMine:
                    "个人技能库只属于你：其他用户、本工作区和其他工作区都看不到这些定义。",
                count: "{count} 条",
                loading: "正在读取个人技能…",
                loadErrorTitle: "读取个人技能失败",
                loadErrorBody:
                    "读取请求失败。这不代表你没有个人技能 —— 请重试；仍然失败请查看服务健康。",
                retry: "重试",
                emptyTitle: "个人技能库还是空的",
                emptyBody: "用「导入技能」把已有的技能定义（JSON）导入进来；只有你自己能看到它们。",
                importMine: "导入技能",
                importDisabledReason:
                    "写入需要「管理个人技能」权限；读取不受该权限限制（撤销权限后仍可读自己已有的个人技能）。",
                importEntryNote:
                    "导入时归属人由服务端按当前登录账号确定，请求里不带也不接受他人的 id。",
                foreignIgnored: "{count} 条不属于个人库的行被忽略（它们不属于这一层）",
                importResultTitle: "导入结果",
                importResultLine:
                    "新建 {created} · 更新 {updated} · 未变 {unchanged} · 被拒 {rejected} · 超长 {oversize}",
                importRefreshed: "列表已刷新。",
                rejectedHeading: "被拒条目",
                rejectedRow: "{path}：{reason}",
                /**
                 * task-312 · 个人层「新建技能」（按钮 + 单条表单对话框）。
                 * `sameNameBody` 必须同时说出「会更新」与「原内容不可恢复」——只说"同名已存在"
                 * 会被读成合并或另存（Lead 的验收口径）。
                 */
                create: {
                    cta: "新建技能",
                    title: "新建个人技能",
                    description: "只有你能看到它。提交时归属人由服务端按当前登录账号确定。",
                    nameLabel: "名称",
                    nameHint:
                        "小写字母或数字开头，可含 . _ -，最长 64 字符；它同时决定存放目录名（派生为 manual/名称/SKILL.md）。",
                    descriptionLabel: "一句话说明",
                    descriptionHint: "单行、无首尾空格、无控制字符；列表按这一行展示。",
                    bodyLabel: "正文",
                    bodyHint: "SKILL.md 去掉 frontmatter 的部分；不能为空。",
                    submit: "创建",
                    submitting: "正在创建…",
                    cancel: "取消",
                    sameNameTitle: "已存在同名技能",
                    sameNameBody:
                        "已存在同名技能「{name}」（当前版本 v{version}）。继续提交会更新它（版本 +1），原内容不可恢复。",
                    sameNameConfirm: "继续更新",
                    unchangedTitle: "内容没有变化",
                    unchanged: "已存在同名技能且正文相同，本次没有做任何修改。",
                    rejectedTitle: "这条定义没有被写入",
                    rejectedNote: "单条新建被拒 = 什么都没建；按上面的原因改完再提交即可。",
                },
                workspaceSourceNote:
                    "本层只含本区自建定义；平台库的定义通过智能体绑定可见 —— 技能没有继承语义，所以本页不画来源列。",
            },
            workspaceMissing: {
                title: "先选择一个工作区",
                body: "本工作区层的资源按工作区归属；当前页签里没有工作区上下文。",
                action: "去工作台选择工作区",
            },
            knowledgeGap: {
                title: "知识库暂不可用",
                // task-26（批 1）：「缺口」是内部概念词，用户语言是「目前还不可用」。
                // D-1879 裁定一（task-47）：文案只写**用户能感知的后果**。可核验性属于测试面与
                // 证据面，不属于文案面 —— 原先的 basisLabel「怎么核」+ 每条 basis（类名、grep 命令、
                // 契约文件名、源码行号、接口路径）是**审查者的验证义务**，写进正文会让面向用户的
                // 页面长成工程工作日志。删除判据见 DEV-011 §14；「不承诺时间」这条纪律保留。
                intro: "这个版本还没有知识库：没有可以新建、命名或共享的「库」，也没有列出库内文档的地方。下面说明缺的是哪几块，以及它对你意味着什么。这里不写排期，也不承诺时间。",
                gaps: {
                    noLibrary: {
                        title: "① 还没有「库」这个东西",
                        body: "你在别处熟悉的「新建知识库 → 上传文档 → 选库问答」在这里没有对应功能位 —— 服务端还没有这个对象，不是界面把它藏起来了。",
                    },
                    noDocList: {
                        title: "② 看不到库里收了哪些文档",
                        body: "即便有内容，也没有地方列出「收了哪些文档、各分成多少块」。所以本页不画文档列表，免得给你一个看着能用、点开是空的列表。",
                    },
                    partition: {
                        title: "③ 索引按「人 + 工作区」分开，不按库共享",
                        body: "同一个工作区里，不同的人看到的是各自的索引，不是一份共享库。「把库共享给同事」目前没有落点。",
                    },
                    noWriteEntry: {
                        title: "④ 上传入口暂时没有挂载点",
                        body: "上传与删除的能力还在，但目前没有任何页面把它接出来 —— 这是当前入口的真实状态，不是排期。",
                    },
                    chatSide: {
                        title: "⑤ 提问不会触发知识库检索",
                        body: "这一版里没有可检索的知识库：在会话里问「只有资料里才有」的问题时，不会发生任何检索，也就不会拿到来自知识库的答案。会话本身照常可用。",
                    },
                },
            },
            /**
             * task-228：资源**详情单页**（`/resources/<id>/:pk?layer=<LAYER>`）。
             * 文案只描述**已接线的读面**与四种状态；不出现「暂不支持」这种会把"没有读面"说成
             * "将来会有"的措辞（未接线就是未接线）。
             */
            detail: {
                backToList: "返回列表",
                loading: "正在读取资源详情…",
                link: "详情",
                linkAria: "{name} 的详情",
                boolean: { true: "是", false: "否" },
                notFound: {
                    title: "找不到这条资源",
                    body: "该层没有这条记录（可能已删除，或地址里的 pk 拼错）。返回列表可以确认当前层有哪些资源。",
                },
                unwired: {
                    title: "这一层没有详情面",
                    body: "本页只显示已经接通的功能；上面这条说明是当前「资源 + 层」的真实状态，不是加载失败。",
                    reasons: {
                        noWorkspace:
                            "该层的资源按工作区归属：当前页签没有工作区上下文，页面无法确定该取哪一个工作区。",
                        // task-26（批 1）：不印内部编号（G3），也不印实现细节（无表/无 CRUD）——
                        // 用户要的是"为什么这里没有详情页"，不是数据库长什么样。
                        knowledgeGap:
                            "知识库没有实体：目前只有按工作区分区的接口，因此没有可单独打开的详情页。",
                        layerMissing:
                            "该资源没有这一层（层解析应已回落到默认层）—— 出现这句说明状态自相矛盾，请报告。",
                        // task-1494：实例 MCP 的读面也要求实例管理员能力。
                        instanceMcpAdminOnly:
                            "实例 MCP 注册表含出口地址与凭据引用，只有实例管理员能查看。",
                    },
                },
                error: {
                    title: "读取详情失败",
                    body: "读取这条详情失败。下面是后端健康检查的结果，用来区分「服务不健康」与「只有这一条读不到」。",
                    retry: "重试",
                },
                health: {
                    ok: "CP 健康检查：{status}",
                    unreachable: "CP 健康检查：不可达",
                },
                sections: {
                    references: "引用",
                    events: "审计事件",
                    roles: "角色绑定",
                    skills: "技能绑定",
                    attachments: "附件",
                    body: "正文",
                    mcpConfig: "配置",
                },
                empty: {
                    references: "这条凭据目前没有引用",
                    events: "没有审计事件",
                    roles: "没有角色绑定",
                    skills: "没有技能绑定",
                    attachments: "没有附件",
                },
                /** task-42：键**在**但值为空 ⇒ 显式画「（空）」，不让它静默消失。 */
                emptyValue: "（空）",
                absent: {
                    title: "接口没有返回这几个字段",
                    body: "下面这些字段，接口这次没有返回 —— 和「返回了但值是空的」不是一回事，所以页面不猜、也不拿空值顶上，只把它们逐条点名。至于这是后端还没做，还是本来就不要求这个字段，本页看不出来；要分清得看这个接口的字段定义，不在这里下结论。",
                },
                notes: {
                    instanceCredential:
                        "实例层凭据没有「谁在引用它」和「审计记录」这两块数据，所以本页不显示这两个区块（这不等于「没有引用」。）",
                    partialRead: "部分区块读取失败：只显示读取成功的区块，失败的不渲染。",
                    workspaceSkillBody:
                        "工作区层没有「单条技能的正文」这项数据（正文只存在于实例层定义），因此本页不显示正文。",
                },
                fields: {
                    label: "名称",
                    kind: "类型",
                    deliveryTier: "交付方式",
                    status: "状态",
                    owner: "归属",
                    fingerprint: "指纹",
                    revision: "修订号",
                    references: "引用数",
                    createdAt: "创建时间",
                    replacedAt: "替换时间",
                    name: "名称",
                    description: "描述",
                    scope: "作用域",
                    workspace: "工作区",
                    skillId: "技能 ID",
                    version: "版本",
                    trusted: "受信",
                    oversize: "超大",
                    bodyTokens: "正文字符估算",
                    sourcePath: "来源路径",
                    contentHash: "内容哈希",
                    updatedAt: "更新时间",
                    template: "模板",
                    principalId: "主体 ID",
                    modelProvider: "模型提供方",
                    modelName: "模型名",
                    defaultModel: "默认模型",
                    allowedModels: "可用模型数",
                    bound: "已绑定",
                    disabled: "已禁用",
                    hooks: "Hook 订阅",
                    contextPolicy: "上下文策略",
                    transport: "传输",
                    url: "地址",
                    enabled: "已启用",
                    credentialId: "凭据 ID",
                    state: "运行状态",
                    attempt: "尝试次数",
                    lastError: "最近错误",
                    since: "状态起始时间",
                    epoch: "世代",
                },
            },
        },
    },
    en: {
        // PLAN-0772 M2: the resources module (a new top-level entry after leaving /settings).
        resources: {
            navGroup: "Resources",
            navGroupTools: "Tools",
            navGroupPersonal: "Personal resources",
            builtInTools: {
                title: "Built-in tools",
                description:
                    "Action class and shape for platform-wide built-in tools; unclassified tools default to ask with no reuse and require an instance admin to classify them.",
                readOnly:
                    "Read-only: only an instance admin can change tool classifications. You can view the current classifications, but the save entry is not shown.",
            },
            toolDescriptors: {
                title: "Built-in tools",
                description:
                    "Configure each tool through its own parameter schema. The instance sets defaults and hard bounds; workspaces can only narrow them; sessions only set actual values. Every value shows its effective source layer.",
                listTitle: "Tools",
                loading: "Reading tool descriptors…",
                empty: "No tool descriptors",
                loadFailed: "Could not load tool descriptors. Please retry.",
                saveFailed: "Could not save the tool settings. Check the bounds and retry.",
                saved: "Tool settings saved",
                refresh: "Refresh",
                save: "Save",
                saving: "Saving…",
                readOnly: "This layer is read-only for your account.",
                noParameters: "This tool has no configurable runtime parameters.",
                selectHint: "Select a tool on the left to inspect parameters and source layers.",
                effective: "Effective",
                value: "Actual value",
                revision: "Revision {n}",
                levels: "Configurable layers: {levels}",
                layerInstance: "Instance",
                layerWorkspace: "Workspace",
                layerSession: "Session",
                sourceInstanceDefault: "Instance default",
                sourceInstanceValue: "Instance value",
                sourceWorkspaceDefault: "Workspace default",
                sourceSessionValue: "Session actual",
            },
            modelTemplates: {
                navLabel: "Request templates",
                description:
                    "Inspect platform built-in, workspace-default and personal request templates. Storage remains in model-config; ApiRequestTemplateService still owns built-ins, revisions, bindings and Session pins.",
                refresh: "Refresh",
                loading: "Reading request templates…",
                partialInstance:
                    "The platform layer could not be read; the list may be incomplete.",
                partialUser: "Your layer could not be read; the list may be incomplete.",
                partialWorkspaceDefault:
                    "The workspace-default layer could not be read; the list may be incomplete.",
                partialWorkspace:
                    "This workspace's bindings could not be read; references may be incomplete.",
                partialConnections:
                    "The connection list could not be read; references show connection ids only.",
                partialSessions:
                    "The Session list could not be read; Session pins are not counted.",
                partialGeneric: "One read surface did not load; the result may be incomplete.",
                searchPlaceholder: "Search name, description or API type",
                filterAll: "All",
                filterBuiltin: "Built-in",
                filterCustom: "Custom",
                groupBuiltin: "Platform built-ins",
                groupWorkspaceDefault: "Workspace default",
                groupMine: "My templates",
                groupWorkspace: "This workspace",
                builtinBadge: "Built-in",
                customBadge: "Custom",
                sourceInstance: "Platform layer",
                sourceWorkspaceDefault: "Workspace-default layer",
                sourceUser: "My layer",
                sourceWorkspace: "This workspace layer",
                statusDraft: "Draft",
                statusPublished: "Published",
                currentRevision: "Current revision",
                latestPublished: "Latest published",
                revisionCount: "Revisions",
                referenceCount: "References",
                revisionSummary: "This revision {selected} · all {total}",
                revisions: "Version history",
                revisionVersion: "v{n}",
                revisionRefs: "{count} reference(s)",
                references: "References",
                referencesEmpty: "No references were found in the current read surfaces.",
                referencesEmptyRevision:
                    "This revision has no references; other revisions of this template have {count} in total.",
                referencesScopeNote:
                    "References come from model-config connectionDefaultTemplates, providerModelBindings and Session pin fields. CP still owns the final dispatch resolution; this page does not recompute precedence.",
                refKindConnectionDefault: "Connection default template",
                refKindModelBinding: "Per-model binding",
                refKindSessionPin: "Session pin",
                refBindingSession: "Session",
                refModel: "Model {model}",
                refConnectionUnknown: "Connection {id} (not visible)",
                refVersion: "v{version}",
                refBindingLayer: "Binding layer: {layer}",
                refTemplateLayer: "Template layer: {layer}",
                effectiveTitle: "Effective template and source",
                effectiveBody:
                    "Each binding stores its layer, template id and version; the pinned version is that binding's effective version. Without an explicit binding, CP falls back to the built-in default.",
                diffTitle: "Revision diff",
                diffPrevious: "Compare with previous revision",
                diffBuiltin: "Compare with platform built-in",
                diffNoBase:
                    "No comparison baseline: this is the first revision and no built-in template exists for the same API type.",
                diffSame: "The two revisions have the same body.",
                rawJson: "Raw JSON (read-only)",
                rawJsonHint:
                    "Raw JSON is an advanced read-only entry; the normal flow uses the default template and guided copy.",
                copyToMine: "Create my copy",
                editInSettings: "Edit in settings",
                editTemplate: "Edit template",
                newTemplate: "New template",
                editorTitle: "Request template editor",
                editorDescription:
                    "Create, copy and publish request templates. Storage stays in model-config; connection defaults and per-model bindings stay in settings.",
                editorLoading: "Loading templates…",
                editorLoadFailed: "Templates could not be loaded, so editing is unavailable.",
                editorUntitled: "Untitled request template",
                editorDefaultUnavailable: "Built-in template is unavailable for this API Type",
                editorNameRequired: "Enter a template name",
                editorValidationFailed: "Template validation request failed",
                editorFallbackEmpty:
                    "No template selected: create one, or pick an existing version on the left",
                editorTemplates: "Request templates",
                editorName: "Name",
                editorDescriptionLabel: "Description",
                editorSource: "API request JSON source",
                editorRawHelpShort:
                    "Drafts preserve the source; publishing validates and creates a new version.",
                editorAbout: "About templates",
                editorRawHelp:
                    "Drafts preserve the source. Publishing validates the API Type. Editing a published version creates a new version. Templates can only change the request body (bodySource and variable bindings); the response and streaming shapes are fixed by the apiType and cannot be changed by a template.",
                editorBuiltinReadonly:
                    "Built-in templates are read-only. Copy one to make an editable template.",
                editorBuiltinSection: "Built-in templates (read-only)",
                editorCopyToMine: "Copy as my template",
                editorCopyName: "Copy of {name}",
                editorCopyDescription: "Copied from a built-in template; edit it freely.",
                editorCopied: "Copied as a draft; edit and save it.",
                newTemplateTemplateType: "API type for the new template",
                builtinSuffix: " · Built-in",
                editorDirty: "You have unsaved changes. Save before closing.",
                editorDiscardConfirm: "Unsaved changes remain; closing again will discard them.",
                copyTitle: "Create my copy from this template",
                copyDescription:
                    "The body starts from the source template; expand advanced editing only when the request shape must change.",
                copySuffix: "copy",
                copyName: "Name",
                copyNamePlaceholder: "For example: My OpenAI Chat template",
                copyNameRequired: "Enter a name.",
                copyDescriptionLabel: "Description (optional)",
                copyAdvanced: "Advanced: edit raw JSON",
                copyAdvancedHint:
                    "Strict JSON; variable slots follow the existing rules and publishing runs CP validation.",
                copyBodyRequired: "The body must not be empty.",
                copySaveDraft: "Save draft",
                copySavePublish: "Save and publish",
                copySaving: "Saving…",
                copyCancel: "Cancel",
                copySaved: "The copy was saved to your templates.",
                copySaveFailed: "Could not save the copy. Please retry.",
                copyPublishInvalid:
                    "The template did not pass validation; review the diagnostics and retry.",
                copySource: "Source: {name} v{version}",
                copyDiagnostics: "Validation diagnostics",
                emptyTitle: "No request templates yet",
                emptyBody:
                    "Platform built-ins have not synced and the current layer has no custom templates.",
                noMatchTitle: "No matching templates",
                noMatchBody: "Adjust the search or filter and try again.",
                clearFilters: "Clear filters",
                selectHint:
                    "Select a template on the left to inspect revisions, references and probe.",
                probeTitle: "Test send",
                probeHint:
                    "Sends the current request body once with the selected connection's credential, then shows the raw status, the first 200 response bytes and the elapsed time. One probe per connection every 10 seconds.",
                probeConnection: "Connection",
                probeNoConnections:
                    "No connection is available for this API Type yet. Create one in Providers first.",
                probeModel: "Model",
                probeRun: "Test send",
                probeRunning: "Sending…",
                probeOutcome: "Result",
                probeOk: "Succeeded",
                probeFailed: "Failed",
                probeStatus: "HTTP status",
                probeElapsed: "Elapsed",
                probeErrorCode: "Error code",
                probeTransport: "Transport error",
                probeFirst200: "First 200 response bytes",
                probeNeedsConnection: "Pick a connection and a model before sending.",
                probeRateLimited: "One probe per connection every 10 seconds. Try again shortly.",
            },
            contextTemplates: {
                navLabel: "Context templates",
                title: "Context template library",
                description:
                    "Inspect context-template revisions stored at the platform, personal, workspace-default and current-workspace layers, together with explicit default bindings.",
                readOnlyTitle: "Read-only projection",
                readOnlyBody:
                    "This page reads stored revisions and default bindings from explicit layers. It does not recompute CP runtime precedence and does not edit templates. Creating templates, appending revisions and writing bindings require dedicated APIs.",
                layerRulesTitle: "Layer rules",
                layerRuleInstance:
                    "The platform layer can store templates and designate a platform default with defaultTemplate.",
                layerRuleUser:
                    "The personal layer can store templates and designate personal defaults with userDefault and providerModelDefaults.",
                layerRuleWorkspaceDefault:
                    "By design, the workspace-default layer stores templates only and defines no defaults; the current generic write surface does not expose this layer yet.",
                layerRuleWorkspace:
                    "This workspace stores templates only and defines no defaults; CP resolves explicit bindings.",
                searchPlaceholder: "Search name, description, template id or component type",
                filterAll: "All",
                layerInstance: "Platform",
                layerUser: "Mine",
                layerWorkspaceDefault: "Workspace default",
                layerWorkspace: "This workspace",
                refresh: "Refresh",
                loading: "Reading context templates…",
                partialInstance:
                    "The platform layer could not be read; the list may be incomplete.",
                partialUser: "Your layer could not be read; the list may be incomplete.",
                partialWorkspaceDefault:
                    "The workspace-default layer could not be read; the list may be incomplete.",
                partialWorkspace:
                    "This workspace's templates could not be read; the list may be incomplete.",
                partialSessions:
                    "The Session list could not be read; Session pins are not counted.",
                partialGeneric: "One read surface did not load; the result may be incomplete.",
                skipPermission: "requires instance content read access",
                skipWorkspace: "select a workspace first",
                parseIssuesTitle: "Some stored content could not be parsed",
                emptyTitle: "No context templates yet",
                emptyBody: "The readable layers returned no template revisions.",
                noMatchTitle: "No matching templates",
                noMatchBody: "Adjust the search or layer filter and try again.",
                clearFilters: "Clear filters",
                selectHint:
                    "Select a template on the left to inspect revisions, components and bindings.",
                revisionVersion: "v{n}",
                noDescription: "No description",
                revisionCountValue: "{count} revision(s)",
                componentCount: "{count} component(s)",
                referenceCount: "{count} reference(s)",
                revisionCount: "Revisions",
                componentCountLabel: "Components",
                referenceCountLabel: "References",
                revisionSummary: "This revision {selected} · all {total}",
                revisions: "Version history",
                components: "Components",
                componentEnabled: "Enabled",
                componentDisabled: "Disabled",
                componentsEmpty: "This revision has no component entries.",
                document: "Template document",
                documentHint:
                    "CP projects component markers at runtime; this page does not expand component content.",
                bindings: "Default bindings and references",
                bindingsHint:
                    "This lists explicit defaults and Session pins visible to the current account. Runtime implicit fallbacks are not included.",
                refKindInstanceDefault: "Platform default",
                refKindUserDefault: "Personal default",
                refKindProviderModelDefault: "Provider / model default",
                refKindSessionPin: "Session pin",
                providerModel: "Provider {provider} · model {model}",
                sessionReference: "Session: {title}",
                bindingsEmpty:
                    "No binding or Session pin points to this revision in the current read surfaces.",
                ownerTitle: "Ownership boundary",
                ownerBody:
                    "ContextTemplateService remains the only resolver and built-in projection. This page shows stored bindings only and does not derive a cross-layer effective result.",
                rawJson: "Raw revision JSON (read-only)",
                apiGapTitle: "API gap",
                apiGapBody:
                    "Only the generic explicit-layer config read surface exists. There is no context-template-specific list, create, append-revision, reverse-reference or atomic-binding API. Layer-scoped editing is not wired; this page ships as a verifiable read surface.",
            },
            // task-89: name the two unnamed landmarks in the resources area (sidebar complementary, header banner).
            navScopeLabel: "Resources navigation panel",
            headerLabel: "Resources header",
            // task-145 / DSD-1511: the five "moved to workspace settings" notice strings were
            // deleted together with the notice card; the retired layer is no longer a tab here.
            resourcesHintSummary:
                "{resources} are managed at this workspace layer; resources at the platform / personal layers are read-only references.",
            resourcesHintShow: "Show details",
            resourcesHintHide: "Hide details",
            workspaceSkillsTitle: "Workspace skills",
            workspaceSkillsCount: "{count} total",
            workspaceSkillsSubtitle:
                "This read-only list shows skill definitions created in this workspace.",
            workspaceSkillsWriteUnavailable:
                "This page is read-only and offers no import or edit entry. Import skills from the “My skills” or “Platform skills” page; the import file specifies which layer receives them, and this page never pre-fills the workspace scope.",
            workspaceSkillsLoading: "Loading workspace skills…",
            workspaceSkillsForeignIgnored:
                "{count} entries returned by the API do not belong to this workspace and were ignored (this layer only shows definitions created here).",
            workspaceSkillsErrorTitle: "Could not load workspace skills",
            workspaceSkillsRetry: "Retry",
            workspaceSkillsEmptyTitle: "This workspace has no skills yet",
            workspaceSkillsEmptyBody:
                "Skill definitions created in this workspace show up here. This state only appears when the API really returned an empty list.",
            breadcrumbRoot: "Resources",
            breadcrumbLabel: "Breadcrumb",
            layerUser: "Mine",
            layerWorkspace: "This workspace",
            layerInstance: "Platform-wide",
            layerTab: {
                credentials: {
                    USER: "My credentials",
                    WORKSPACE: "Workspace credentials",
                    INSTANCE: "Platform credentials",
                },
                mcp: { WORKSPACE: "Workspace MCP", INSTANCE: "Platform MCP" },
                skills: {
                    USER: "My skills",
                    WORKSPACE: "Workspace skills",
                    INSTANCE: "Platform skills",
                },
                // task-96：`agents` 段已删（与 zh 同步）—— 资源面不再有智能体，层标签键不可达。
            },
            tabsLabel: "Resource layer",
            disabledHint: "These layers cannot be selected right now; the reason is shown below.",
            reasonNoWorkspace:
                "These resources belong to a workspace. Pick or create one on the workbench first.",
            // task-22 (same family as C-4, outside the settings subtree): user language, no wire token.
            reasonCapability: "Requires instance-admin capability",
            skills: {
                panelMine: "My skills",
                subtitleMine:
                    "The personal library belongs to you alone: other users, this workspace and every other workspace cannot see these definitions.",
                count: "{count} total",
                loading: "Loading personal skills…",
                loadErrorTitle: "Could not load personal skills",
                loadErrorBody:
                    "The read request failed. This does not mean you have no personal skills — retry; if it keeps failing, check service health.",
                retry: "Retry",
                emptyTitle: "Your personal library is still empty",
                emptyBody:
                    "Use “Import skills” to bring existing skill definitions (JSON) in here; only you can see them.",
                importMine: "Import skills",
                importDisabledReason:
                    "Writing requires the “Manage personal skills” permission; reading is not gated by it (after a revocation you can still read your own personal skills).",
                importEntryNote:
                    "On import the owner is determined server-side from the signed-in account; the request carries no id of anyone else and does not accept one.",
                foreignIgnored:
                    "{count} row(s) outside the personal library were ignored (they do not belong to this layer)",
                importResultTitle: "Import result",
                importResultLine:
                    "created {created} · updated {updated} · unchanged {unchanged} · rejected {rejected} · oversize {oversize}",
                importRefreshed: "The list has been refreshed.",
                rejectedHeading: "Rejected items",
                rejectedRow: "{path}: {reason}",
                /**
                 * task-312 · the personal-layer "new skill" entry (button + single-item form dialog).
                 * `sameNameBody` must say both "will update it" and "cannot be recovered": "a skill
                 * with this name already exists" alone reads as merge or save-as.
                 */
                create: {
                    cta: "New skill",
                    title: "New personal skill",
                    description:
                        "Only you can see it. On submit the owner is determined server-side from the signed-in account.",
                    nameLabel: "Name",
                    nameHint:
                        "Starts with a lowercase letter or digit; may contain . _ -; at most 64 characters. It also decides the directory name (derived as manual/<name>/SKILL.md).",
                    descriptionLabel: "One-line description",
                    descriptionHint:
                        "Single line, no leading/trailing spaces, no control characters; the list shows this line.",
                    bodyLabel: "Body",
                    bodyHint: "The SKILL.md body without the frontmatter; must not be empty.",
                    submit: "Create",
                    submitting: "Creating…",
                    cancel: "Cancel",
                    sameNameTitle: "A skill with this name already exists",
                    sameNameBody:
                        "A skill named “{name}” already exists (current version v{version}). Submitting will update it (version +1); the previous content cannot be recovered.",
                    sameNameConfirm: "Update it",
                    unchangedTitle: "Nothing changed",
                    unchanged:
                        "A skill with this name and an identical body already exists; nothing was modified.",
                    rejectedTitle: "The definition was not written",
                    rejectedNote:
                        "A rejected single create means nothing was written; fix the reason above and submit again.",
                },
                workspaceSourceNote:
                    "This layer holds workspace-owned definitions only; platform definitions reach agents through bindings — skills have no inheritance semantics, so this page shows no source column.",
            },
            workspaceMissing: {
                title: "Pick a workspace first",
                body: "Workspace-scoped resources belong to a workspace; this tab has no workspace context.",
                action: "Go to the workbench and pick a workspace",
            },
            knowledgeGap: {
                title: "Knowledge base is not available yet",
                // D-1879 ruling 1 (task-47): copy states only what a **user can perceive**.
                // Verifiability belongs to the test surface and the evidence pack, not to product
                // copy. The old basisLabel "How to verify" plus each basis line (class names, grep
                // commands, contract file names, source file:line, endpoint paths) was the
                // reviewer's verification duty written into body text — which is what made this
                // user-facing page read like an engineering work log. See DEV-011 §14.
                intro: "This build has no knowledge base: there is no library you can create, name or share, and no place that lists the documents inside one. Below is what is missing and what that means for you. No schedule is written down here and no date is promised.",
                gaps: {
                    noLibrary: {
                        title: "1. There is no library object yet",
                        body: "The flow you may know from elsewhere — create a library, upload documents, ask questions against one — has no entry point here, because the server has no such object. It is not hidden behind the interface.",
                    },
                    noDocList: {
                        title: "2. No way to see which documents are in a library",
                        body: "Even where content exists, nothing lists which documents were ingested or how many chunks each became. This page therefore shows no document list rather than one that looks usable and opens empty.",
                    },
                    partition: {
                        title: "3. Indexes are split by person and workspace, not by library",
                        body: "Inside one workspace, different people see their own index rather than one shared library. Sharing a library with a teammate has no home today.",
                    },
                    noWriteEntry: {
                        title: "4. The upload entry has no mount point today",
                        body: "Upload and delete still exist in the product, but no page wires them up — that is the current state of the entry point, not a schedule.",
                    },
                    chatSide: {
                        title: "5. Asking a question never searches a knowledge base",
                        body: "There is no searchable knowledge base in this build: asking about something only a document could answer triggers no retrieval, so no knowledge-base answer comes back. The conversation itself keeps working.",
                    },
                },
            },
            /**
             * task-228: the resource **detail page** (`/resources/<id>/:pk?layer=<LAYER>`).
             * Copy only describes wired read faces and the four states; it never turns
             * "no read face" into "coming soon".
             */
            detail: {
                backToList: "Back to the list",
                loading: "Loading resource detail…",
                link: "Details",
                linkAria: "Details for {name}",
                boolean: { true: "Yes", false: "No" },
                notFound: {
                    title: "Resource not found",
                    body: "This layer has no such record (it may be deleted, or the pk in the address is mistyped). Go back to the list to see what this layer really has.",
                },
                unwired: {
                    title: "This layer has no detail surface",
                    body: "This page only shows features that are actually wired up; the line above describes the real state of this resource and layer, not a load failure.",
                    reasons: {
                        noWorkspace:
                            "This layer is scoped to a workspace and the current tab has no workspace context, so the page cannot pick which workspace to read.",
                        // task-26 (batch 1): no internal gap id, no storage/CRUD detail.
                        knowledgeGap:
                            "Knowledge bases have no entity yet - only workspace-scoped endpoints exist today, so there is no detail page to open.",
                        layerMissing:
                            "This resource does not have this layer (layer resolution should have fallen back to the default); seeing this line means the state contradicts itself - please report it.",
                        instanceMcpAdminOnly:
                            "The instance MCP registry carries outbound endpoints and credential references, so only an instance admin can view it.",
                    },
                },
                error: {
                    title: "Could not load the detail",
                    body: "Could not read this detail. The health check below tells apart an unhealthy service from a single unreadable record.",
                    retry: "Retry",
                },
                health: {
                    ok: "CP health: {status}",
                    unreachable: "CP health: unreachable",
                },
                sections: {
                    references: "References",
                    events: "Audit events",
                    roles: "Role bindings",
                    skills: "Skill bindings",
                    attachments: "Attachments",
                    body: "Body",
                    mcpConfig: "Configuration",
                },
                empty: {
                    references: "This credential has no references",
                    events: "No audit events",
                    roles: "No role bindings",
                    skills: "No skill bindings",
                    attachments: "No attachments",
                },
                notes: {
                    instanceCredential:
                        "Instance-layer credentials have no “who uses it” or “audit history” data, so this page shows neither block (that is not the same as “no references”).",
                    partialRead:
                        "Some blocks could not be read: only the successful ones render, the failed ones are omitted.",
                    workspaceSkillBody:
                        "The workspace layer has no per-skill body data (bodies exist only on instance definitions), so this page shows no body.",
                },
                /** task-42: a key that IS present but empty renders an explicit "(empty)" instead of vanishing. */
                emptyValue: "(empty)",
                absent: {
                    title: "These fields were not returned",
                    body: "These fields were not returned by the API this time — that is different from “returned but empty”, so the page neither guesses nor fills in a blank value; it names them one by one. Whether the backend has not implemented them yet or the API simply does not require the field is not visible from this page; telling those apart needs the field definitions for this endpoint, and we do not draw that conclusion here.",
                },
                fields: {
                    label: "Label",
                    kind: "Kind",
                    deliveryTier: "Delivery",
                    status: "Status",
                    owner: "Owner",
                    fingerprint: "Fingerprint",
                    revision: "Revision",
                    references: "References",
                    createdAt: "Created",
                    replacedAt: "Replaced",
                    name: "Name",
                    description: "Description",
                    scope: "Scope",
                    workspace: "Workspace",
                    skillId: "Skill ID",
                    version: "Version",
                    trusted: "Trusted",
                    oversize: "Oversize",
                    bodyTokens: "Body size estimate",
                    sourcePath: "Source path",
                    contentHash: "Content hash",
                    updatedAt: "Updated",
                    template: "Template",
                    principalId: "Principal ID",
                    modelProvider: "Model provider",
                    modelName: "Model name",
                    defaultModel: "Default model",
                    allowedModels: "Allowed models",
                    bound: "Bound",
                    disabled: "Disabled",
                    hooks: "Hooks",
                    contextPolicy: "Context policy",
                    transport: "Transport",
                    url: "URL",
                    enabled: "Enabled",
                    credentialId: "Credential ID",
                    state: "Runtime state",
                    attempt: "Attempts",
                    lastError: "Last error",
                    since: "State since",
                    epoch: "Epoch",
                },
            },
        },
    },
};
