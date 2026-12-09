/**
 * task-1062 · settings 域分片（根键 `settings`），属 设置页外壳：外观/信息架构/权限总览/页签导航。
 * 分组与键归属的唯一来源是 `settings.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard settings --write` 生成，勿手改。
 */
export const i18nRoot = "settings";

export const shardMessages = {
    "zh-Hans": {
        title: "设置",
        model: "模型配置",
        theme: "主题设置",
        mcp: "MCP 服务",
        config: "配置管理",
        knowledge: "知识库",
        dataControls: "数据管理",
        colorScheme: {
            title: "配色方案",
            hint: "选中后立即生效，并记住你的选择。",
            previewLabel: "当前方案实样",
            modeLabel: "明暗",
            modeLight: "浅色",
            modeDark: "深色",
            modeSystem: "跟随系统",
            codeThemeLabel: "代码配色",
            codeThemeFollow: "跟随主题",
            codeThemeLight: "中性浅色",
            codeThemeDark: "中性深色",
            defaultBadge: "默认",
            options: {
                neutral: "中性 Neutral",
                gray: "灰 Gray",
                slate: "石板 Slate",
                stone: "暖石 Stone",
                zinc: "锌 Zinc",
            },
        },
        eyebrow: {
            credentials: "XH / 凭据",
            agentPrincipals: "XH / 智能体主体",
            audit: "XH / 操作审计",
            policy: "XH / 权限规则",
        },
        permissionAtom: {
            credentialManage: "凭据管理",
            createOwnAgent: "创建智能体",
            writeInstanceContent: "写入实例内容",
            // task-69：实例层**读面**原子的显示名（403 卡片点名的就是它）。
            readInstanceContent: "读取实例内容",
        },
        // PLAN-0762 T3.4：⌘K 搜配置域（域清单来自 lib/settingsIa.ts 的单一矩阵）。
        commandk: {
            // task-63：面板不再只搜配置域（还有实例层运维/安全页），文案同步说「设置项」。
            trigger: "搜索设置项",
            title: "搜索设置项",
            description:
                "按名称搜索设置项（配置域与运维/安全页）并跳转：⌘K / Ctrl+K 打开，Esc 关闭。",
            placeholder: "搜索设置项…",
            groupCurrent: "本层 · {layer}",
            groupOther: "其他层 · {layer}",
            crossLayerBadge: "→ {layer}",
            empty: "没有匹配的设置项",
            emptyHint: "可以只输入层名（实例 / 用户）来筛出该层全部条目。",
            clear: "清除搜索",
            openDefault: "打开本层默认页",
        },
        // task-8（DSD-1516 收窄后）：授权总览 = 已登录者视角，只展示读面可得的来源。
        authorizationOverview: {
            title: "授权总览",
            description:
                "以当前身份查看生效授权，并查询某个动作是否被允许；页内不提供选择他人的入口。",
            scopeNote: "本页只展示当前账号能看到的数据来源；其余来源暂时无法查看，因此不在此列出。",
            selfTitle: "我的生效授权",
            selfHint:
                "按来源分组列出投影里的每个原子；同一原子在不同层会各占一行，缺少 sources 的原子不计入任何来源。",
            loading: "加载中…",
            sourceEmpty: "该来源当前没有可用读数。",
            pagerPrev: "上一页",
            pagerNext: "下一页",
            scopeInstance: "实例",
            scopeWorkspace: "工作区 {id}",
            source: {
                role: "授权预设",
                credential_binding: "凭据绑定",
                agent_default: "主体默认",
                plugin_binding: "插件绑定",
            },
            readface: {
                title: "数据来源可用情况",
                hint: "三种情况：可以直接查看 / 只能按主体查询 / 暂时无法查看。",
                open: "打开",
                noInference: "暂时无法查看的来源不展示任何推测数据。",
                tierA: "可以直接查看",
                tierB: "只能按主体查询",
                tierC: "暂时无法查看",
                role: "授权预设",
                credential_binding: "凭据绑定",
                agent_default: "主体默认",
                plugin_binding: "插件绑定",
                spawn: "派生",
                template: "模板",
            },
            subjects: {
                title: "按主体",
                workspaceHint:
                    "智能体主体只有在工作区里才能查看；授权预设与权限上限都来自该工作区。",
                pickWorkspace: "选择工作区",
                agentsEmpty: "该工作区没有绑定智能体。",
                snapshotAtoms: "快照原子 {count} 条",
                roles: "授权绑定",
                rolesUnavailable: "暂时读不到授权。",
                rolesEmpty: "该主体没有授权绑定。",
                cap: "生效上限",
                capUnavailable: "暂时读不到权限上限：该主体未绑定此工作区。",
                capNote:
                    "上限来源：{binding}；principalGrantIds {count} 条；grant 来源：{sources}。",
                capSourcesNone: "无可用的 grant 行",
                userBindings: "用户主体绑定",
                userBindingsDenied:
                    "当前身份没有 MANAGE_ROLES，无法列出 user 主体绑定；服务端原文：",
                userBindingsEmpty: "当前身份没有任何 user 主体绑定。",
                capSource: {
                    "binding-snapshot": "绑定快照",
                    "role-binding": "授权绑定",
                },
                capMode: {
                    baseline: "授权预设基线",
                    explicit: "显式冻结",
                    none: "未标注",
                },
            },
            explain: {
                title: "以当前身份查询",
                note: "查询的是登录者自己的授权；不提供选择主体的入口。",
                actionClass: "动作",
                actionClassExample: "read",
                resource: "资源（留空即 *）",
                submit: "查询",
                needActionClass: "请先填写动作。",
                allowed: "允许",
                denied: "不允许",
                missingAtom: "最深缺失原子",
                evaluated: "分层求值",
                matched: "命中授权",
                noMatch: "没有命中的授权。",
            },
        },
        ia: {
            breadcrumbRoot: "设置",
            breadcrumbLabel: "面包屑",
            // task-89：设置区三个无名地标补可访问名 —— 左栏 nav（APG「同页多个 nav 必须各有唯一标签」）、
            // 左栏 complementary、页头 banner。名字描述内容，不用「导航」重复占位。
            navLabel: "设置分组导航",
            navScopeLabel: "设置导航面板",
            // task-38（DSD-1490）：窄屏抽屉标题独立键。`menuButton`「目录」被抽屉开钮与
            // 关闭按钮共用，标题若复用同一个键，改标题会连按钮文字一起改。
            drawerTitle: "设置导航面板",
            headerLabel: "设置区页头",
            layerInstance: "实例配置",
            layerUser: "个人配置",
            layerWorkspace: "工作区设置",
            // PLAN-0766（task-160）：共享工作区默认层（wire/路由段 = workspace-default）。
            layerWorkspaceDefault: "工作区默认",
            layerInstanceShort: "实例层",
            layerUserShort: "个人层",
            layerWorkspaceDefaultShort: "工作区默认层",
            layerWorkspaceShort: "工作区层",
            embeddingEffectiveValue: "生效值",
            embeddingEffectiveSource: "来源层",
            embeddingEffectiveUnset: "未配置",
            embeddingEffectiveSourceUnset: "未配置（没有任何层设置嵌入连接）",
            fileStorageUnavailable:
                "实例清单服务不可用：部署环境未注入 launcher/install 路径（XIHE_LAUNCHER_JAR 与 XIHE_INSTALL_DIR）。请补齐部署配置后重试；当前不会按空清单处理。",
            groupDomains: "域",
            groupWorkspaceDefaultDomains: "配置域（对没有单独覆盖的工作区生效）",
            // task-5（D-1521 M-1=B / M-2=B）：实例层的两个动作原子各自成条 —— 读缺 ⇒ 403，
            // 写缺 ⇒ 只读；文案点名原子机器码，便于用户按原文找管理员授予。
            instanceReadonlyTitle: "只读：缺少 {atom} 权限",
            instanceReadonlyDetail:
                "CP 允许你查看这一层，但写入需要实例作用域的 {atom} 原子（{label}）。控件已禁用；需要修改时请联系实例管理员为你的账号授予该原子。",
            instanceWriteAtomNeeded:
                "导入需要实例作用域的 {atom} 原子（与 CP 的 PUT/DELETE 门同源）。",
            instanceExportCapabilityNeeded:
                "导出需要能力位 {capability}：CP 侧导出是「读内容 ∧ 看密文」的复合门，没有单一动作原子可表达。",
            wsDefaultReadonlyTitle: "只读：缺少 MANAGE_WORKSPACE_DEFAULT_CONFIG 权限",
            wsDefaultReadonlyDetail:
                "该层只有持有 MANAGE_WORKSPACE_DEFAULT_CONFIG 能力的账号可写；你仍可查看当前默认值。需要修改时，请联系实例管理员或为你的账号显式授予该能力。",
            fourLayerOrderLabel: "生效顺序",
            fourLayerLowToHigh: "（高 → 低；环境变量与管理员锁定优先于以上各层）",
            fourLayerWorkspace: "工作区",
            fourLayerWorkspaceDefault: "工作区默认",
            fourLayerUser: "个人",
            fourLayerInstance: "实例",
            fourLayerDetail:
                "同键高优先：工作区 › 工作区默认 › 个人 › 实例；环境变量与管理员锁定最优先",
            fourLayerHelp: "生效顺序说明",
            modelSectionConnections: "连接",
            modelSectionConnectionsHint: "管理本层的模型连接与默认模型。",
            modelSectionOverrides: "按模型覆盖",
            modelSectionContext: "上下文策略",
            modelSectionContextHint: "决定上下文何时压缩、保留多少，以及按模型如何覆盖。",
            // H4：组徽标数**入口数**、行徽标才数**字段数**。
            entryCount: "{count} 个入口",
            groupOps: "实例运维",
            groupSecurity: "安全与权限",
            groupInstanceResources: "实例资源",
            groupMyResources: "我的资源",
            // task-1450（用户 2026-11-28 裁定）：不再按「个人/平台」框定智能体；
            // 这里是智能体管理入口之一，范围由归属与权限决定。key/id 不动，避免 testid 与路由漂移。
            resourceAgents: "智能体管理",
            // task-1494：MCP 是「工具」组下的条目，不再是资源一级项（设计 §1）。
            resourceMcp: "MCP",
            resourceCredentials: "凭据",
            resourceSkills: "技能",
            resourceKnowledge: "知识库",
            resourceMyCredentials: "我的凭据",
            resourceKnowledgeMcp: "知识库 · MCP",
            // task-1686：工具分类的唯一编辑入口归位到资源区；审批策略只留只读摘要 + 链接。
            builtInToolsSummaryBody:
                "审批策略按工具的动作类别决定如何处理调用。工具分类（动作类别与形态）统一在资源 > 内置工具维护；本页不再提供编辑入口。",
            builtInToolsSummaryLink: "去资源 > 内置工具",
            // task-509（T-02）：徽标只说「暂不可用」——曾经直出「后端缺口 G4」，G 码是内部
            // 编号，用户读到的是实现进度而不是能力状态。编号仍留在渲染处的
            // `data-gap-codes` 属性上（调试与 e2e 用），不进任何用户可见文本。
            backendGapBadgeGeneric: "暂不可用",
            backendGapHint: "灰显条目暂不可用，悬停查看原因。",
            noAtomTitle: "本页不做额外权限筛选：",
            noAtomBody:
                "内容按你的归属自动收窄 —— 看到空列表不代表没权限，也不代表数据丢了；看不到别人的条目是设计如此，这里不会出现 403。",
            atomDeniedTitle: "权限不足",
            atomDeniedBody:
                "缺少「{atom}」权限（{code}）。这是授权问题，不是功能缺失：需要管理员把该权限授予你的账号或授权预设。",
            atomDeniedNotGap:
                "提示：这不是「功能未提供」——服务端已经有这个能力，只是你所在账号还没有被授予。",
            // task-108（2026-11-15）：`gapNoteAgent` 键已删 —— 3072eee0a（2026-11-10）引入时是
            // 「实例级资源行占位」的缺口说明，消费者在 task-165（b1e5d5eec）按「转真就摘缺口」摘除，
            // 此后 0 引用（唯一动态通道 `t(item.gapNoteKey)` 只被 gapNoteKnowledge 命中）。
            // 该键连同其文案一起删除；实例层智能体管理自 task-1471 起并入组织成员页 /members。
            // D-1043「层名只能是个人层」仍由 settings.contextTemplate.layerUser 作证（terminology.spec.ts）。
            // task-26（批 1）：层名只能是「个人层」（D-1043）。
            // task-1494：MCP 已由实例管理员在资源区「工具 → MCP」统一注册；本条当前不可达
            // （mcp 无 gaps），保留键只为不制造 i18n 键位漂移。
            gapNoteMcp:
                "MCP 服务器由实例管理员在资源区的「工具 → MCP」统一注册；没有个人层注册入口。",
            gapNoteKnowledge:
                "知识库目前只能按工作区访问：控制面没有可管理的知识库实体，只有 4 个按工作区分区的接口，所以这里没有可管理的「库」。",
            navMonitoring: "监控",
            navBrowserTools: "浏览器工具",
            browserToolsTitle: "浏览器工具访问策略",
            navNetworkProxy: "网络代理",
            navData: "数据",
            navToolFaces: "工具分类",
            approvalTabPolicy: "审批策略",
            navConfigLocks: "配置锁定",
            navPresets: "授权预设与授权",
            navAudit: "审计日志",
            // task-63：「授权总览」入口与页标题同值，只保留 settings.authorizationOverview.title。
            // task-509（E-03）：**取数失败 ≠ 保存失败**。两种失败指向不同的用户动作
            // （重试读取 / 检查我的编辑），文案不许互相借用。
            domainLoadFailed: "配置加载失败，请重试。",
            // task-536：加载期必须有**可见**反馈。骨架是纯视觉件、不说话，
            // 实测该页 1504 ms 里只有灰块、一个字都没有 ⇒ 用户分不清是在加载还是坏了。
            domainLoading: "正在加载配置…",
            // task-18（源 = task-6 候选 C-2）：**不用数据模型词**。`keyCount` 数的是本层已存在的
            // config key 数，但用户读到的是"这页存了多少配置值"——「配置键」是内部量纲，读不懂也不需要懂。
            // task-29（L-2 / 旧 T-01）：原「本域已设置 N 项」与「可编辑 N 项」同屏双量纲、
            // 数字相等时读成同一件事 ⇒ 改量词为「N 个配置值（含只读）」，与徽标的「项」（字段数）
            // 可区分；keyCount 语义不动（仍是本层 entries 键数）。门见 settingsCopyRules.spec.ts。
            domainKeysCount: "本层存有 {count} 个配置值（含只读）",
            domainEditableCount: "可编辑 {count} 项",
            // task-190 J1/J5：设置页整页草稿的离开确认（与抽屉关闭确认 apd-unsaved-confirm 同族不复用）。
            leaveDraftTitle: "有未保存的改动",
            leaveDraftDesc: "以下配置域有未保存的改动：{domains}。离开这一页会丢弃这些修改。",
            leaveDraftKeep: "继续编辑",
            leaveDraftDiscard: "丢弃并离开",
            // task-285：计数只数静态可枚举字段；`model-config` 的按模型覆盖子表行数另计，
            // 不写这句读者会以为「13 项」就是全部（Lead 2026-11-13 裁定：计数不完整须自述口径）。
            domainEditableCountNote: "（按模型覆盖 {rows} 行另计）",
            domainEditableCountNoteEmpty: "（按模型覆盖子表另计）",
            switchToUserLayer: "切到个人层",
            layerOnlyInstance: "该域仅在实例层可配置",
            layerOnlyInstanceDetail:
                "{domain} 不在个人层的可写域清单里（CP 矩阵事实），所以这里不跳转，也不会给出 404。",
            dismiss: "知道了",
            // task-69：**判据是动作原子，文案就必须按动作原子措辞**。这一层 403 的判据是
            // `READ_INSTANCE_CONTENT`（`stores/auth.ts:136` 镜像 CP `ConfigController.java:89-90` 的
            // `canReadInstanceContent()`），**不是**能力位「实例管理员能力」—— 两者互不蕴含
            // （见 `SettingsDomainView.vue:77-86` 的①②）。按能力位措辞，就会对「持能力位、无原子」的
            // 账号说假话（那正是本卡的事故格）；而那一格恰恰是 UI 必须拒绝的格，文案说错就是把用户
            // 赶去找一个他已经有的东西。
            // 口径与 `SettingsPermissionGate` 的 `atomDeniedBody` 对齐（不另造第二套）：
            // `{atom}` = 中文名（`permissionAtomLabels#formatPermissionAtom` 求值，未登记回退原码）、
            // `{code}` = 机器码（供支持排查与按原文找管理员授予）。
            forbiddenTitle: "这一层需要「{atom}」权限",
            // task-18（源 = task-6 候选 C-4）：**不把内部能力位标识印给用户**（`cap:instance:admin`），
            // 并补出"下一步去哪授予"——只说"请管理员授予"、不说在哪授予，用户仍然拿不到动作。
            // 术语「个人层」按 T-03 待裁**原样保留**。
            // 句子骨架照 `SettingsPermissionGate` 的 `atomDeniedBody`（「缺少「{atom}」权限（{code}）。
            // 这是授权问题，不是功能缺失」），只把「因此不加载配置 + 去哪授予」补上 ——
            // 同一个"缺原子"语义在两张卡上必须是同一套说法，第三套措辞就是新的漂移源。
            forbiddenBody:
                "你的账号缺少「{atom}」权限（{code}），因此不加载配置。这是授权问题，不是功能缺失：可以改用个人层，或请管理员在「设置 → 授权预设与绑定」为你的账号授予该权限。",
            backToUserLayer: "去个人层",
            notFoundTitle: "这个页面不存在",
            notFoundBody: "该层没有这个配置域（或该域在这一层不可写）。请从左侧目录进入。",
            backToDefault: "回到默认页",
            menuButton: "目录",
            closeMenu: "关闭目录",
        },
    },
    en: {
        title: "Settings",
        model: "Model Config",
        theme: "Theme",
        mcp: "MCP Servers",
        config: "Config",
        knowledge: "Knowledge Base",
        dataControls: "Data Controls",
        colorScheme: {
            title: "Color scheme",
            hint: "Picking one applies immediately and is remembered.",
            previewLabel: "Current palette",
            modeLabel: "Light / dark",
            modeLight: "Light",
            modeDark: "Dark",
            modeSystem: "System",
            codeThemeLabel: "Code colors",
            codeThemeFollow: "Follow theme",
            codeThemeLight: "Neutral light",
            codeThemeDark: "Neutral dark",
            defaultBadge: "Default",
            options: {
                neutral: "Neutral",
                gray: "Gray",
                slate: "Slate",
                stone: "Stone",
                zinc: "Zinc",
            },
        },
        eyebrow: {
            credentials: "XH / Credentials",
            agentPrincipals: "XH / Agent principals",
            audit: "XH / Audit",
            policy: "XH / Policy",
        },
        permissionAtom: {
            credentialManage: "Credential management",
            createOwnAgent: "Create agents",
            writeInstanceContent: "Write instance content",
            // task-69: display name of the instance-layer read atom (the 403 card names it).
            readInstanceContent: "Read instance content",
        },
        // PLAN-0762 T3.4：⌘K searches config domains (domain list comes from the settingsIa matrix).
        commandk: {
            // task-63: the palette also lists instance operations/security pages, not only config domains.
            trigger: "Search settings",
            title: "Search settings",
            description:
                "Search settings entries (config domains plus operations and security pages) by name and jump: ⌘K / Ctrl+K opens, Esc closes.",
            placeholder: "Search settings…",
            groupCurrent: "This layer · {layer}",
            groupOther: "Other layers · {layer}",
            crossLayerBadge: "→ {layer}",
            empty: "No matching setting",
            emptyHint: "Try a layer name (Instance / User) to list that layer's entries.",
            clear: "Clear search",
            openDefault: "Open this layer's default page",
        },
        // task-8 (after DSD-1516 narrowing): authorization overview from the signed-in
        // identity's own perspective; only sources with a read face are shown.
        authorizationOverview: {
            title: "Authorization overview",
            description:
                "Inspect your own effective grants and ask whether an action is allowed; this page has no subject picker.",
            scopeNote:
                "This page only shows data sources your account can access; other sources cannot be shown yet.",
            selfTitle: "My effective grants",
            selfHint:
                "Atoms grouped by source; the same atom appears once per layer, and atoms without sources are not counted under any source.",
            loading: "Loading…",
            sourceEmpty: "No readings for this source yet.",
            pagerPrev: "Previous",
            pagerNext: "Next",
            scopeInstance: "Instance",
            scopeWorkspace: "Workspace {id}",
            source: {
                role: "Authorization preset",
                credential_binding: "Credential binding",
                agent_default: "Principal default",
                plugin_binding: "Plugin binding",
            },
            readface: {
                title: "Data source availability",
                hint: "Three cases: viewable directly / lookup by subject only / not viewable yet.",
                open: "Open",
                noInference: "Sources that cannot be viewed show no inferred data.",
                tierA: "Viewable directly",
                tierB: "Lookup by subject",
                tierC: "Not viewable",
                role: "Authorization preset",
                credential_binding: "Credential binding",
                agent_default: "Principal default",
                plugin_binding: "Plugin binding",
                spawn: "Spawn",
                template: "Template",
            },
            subjects: {
                title: "By subject",
                workspaceHint:
                    "Agent principals can only be viewed inside a workspace; authorization presets and permission caps come from that workspace.",
                pickWorkspace: "Pick a workspace",
                agentsEmpty: "This workspace has no bound agents.",
                snapshotAtoms: "{count} snapshot atoms",
                roles: "Authorization bindings",
                rolesUnavailable: "Authorization cannot be read right now.",
                rolesEmpty: "This principal has no authorization binding.",
                cap: "Effective cap",
                capUnavailable:
                    "The permission cap can't be read right now: this principal is not bound to this workspace.",
                capNote:
                    "Cap source: {binding}; {count} principalGrantIds; grant sources: {sources}.",
                capSourcesNone: "no grant rows",
                userBindings: "User subject bindings",
                userBindingsDenied:
                    "Your identity has no MANAGE_ROLES, so user subject bindings cannot be listed; server text:",
                userBindingsEmpty: "Your identity has no user subject bindings.",
                capSource: {
                    "binding-snapshot": "binding snapshot",
                    "role-binding": "authorization binding",
                },
                capMode: {
                    baseline: "authorization preset baseline",
                    explicit: "explicitly frozen",
                    none: "unspecified",
                },
            },
            explain: {
                title: "Ask as the current identity",
                note: "The query always runs for the signed-in user; there is no subject picker.",
                actionClass: "Action",
                actionClassExample: "read",
                resource: "Resource (blank = *)",
                submit: "Ask",
                needActionClass: "Enter an action first.",
                allowed: "Allowed",
                denied: "Not allowed",
                missingAtom: "Deepest missing atom",
                evaluated: "Evaluated levels",
                matched: "Matched grants",
                noMatch: "No matching grants.",
            },
        },
        ia: {
            breadcrumbRoot: "Settings",
            breadcrumbLabel: "Breadcrumb",
            // task-89: name the three unnamed landmarks in settings — the section nav (APG requires unique
            // labels per navigation), the sidebar complementary, and the header banner.
            navLabel: "Settings group navigation",
            navScopeLabel: "Settings navigation panel",
            // task-38 (DSD-1490): title-only key for the narrow-screen drawer. `menuButton`
            // ("Contents") is shared by the drawer trigger and the close button, so reusing it
            // for the title would rename the buttons too.
            drawerTitle: "Settings navigation panel",
            headerLabel: "Settings header",
            layerInstance: "Instance settings",
            layerUser: "Personal settings",
            layerWorkspace: "Workspace settings",
            layerWorkspaceDefault: "Workspace default",
            layerInstanceShort: "Instance layer",
            layerUserShort: "Personal layer",
            layerWorkspaceDefaultShort: "Workspace default layer",
            layerWorkspaceShort: "Workspace layer",
            embeddingEffectiveValue: "Effective value",
            embeddingEffectiveSource: "Source layer",
            embeddingEffectiveUnset: "Not configured",
            embeddingEffectiveSourceUnset: "Not configured (no layer sets an embedding connection)",
            fileStorageUnavailable:
                "Instance manifest service unavailable: the deployment did not inject launcher/install paths (XIHE_LAUNCHER_JAR and XIHE_INSTALL_DIR). Configure them and retry; this is not an empty storage-root list.",
            groupDomains: "Domains",
            groupWorkspaceDefaultDomains:
                "Domains (applies to workspaces without an explicit override)",
            // task-5（D-1521 M-1=B / M-2=B）：mirror the two instance atoms — read miss ⇒ 403,
            // write miss ⇒ read-only. The machine code is printed so users can ask for it verbatim.
            instanceReadonlyTitle: "Read-only: missing {atom}",
            instanceReadonlyDetail:
                "CP lets you read this layer, but writing needs the instance-scope {atom} atom ({label}). Controls are disabled; ask an instance admin to grant it to your account.",
            instanceWriteAtomNeeded:
                "Importing needs the instance-scope {atom} atom (the same gate CP puts on PUT/DELETE).",
            instanceExportCapabilityNeeded:
                "Exporting needs the {capability} capability: CP gates export on the compound read-content ∧ view-secret pair, which no single action atom expresses.",
            wsDefaultReadonlyTitle: "Read-only: missing MANAGE_WORKSPACE_DEFAULT_CONFIG",
            wsDefaultReadonlyDetail:
                "Only accounts holding the MANAGE_WORKSPACE_DEFAULT_CONFIG capability can write this layer; you can still read the current defaults. Ask an instance administrator to grant it.",
            fourLayerOrderLabel: "Precedence",
            fourLayerLowToHigh:
                "(low → high; environment variables and administrator locks override all layers)",
            fourLayerWorkspace: "Workspace",
            fourLayerWorkspaceDefault: "Workspace default",
            fourLayerUser: "Personal",
            fourLayerInstance: "Instance",
            fourLayerDetail:
                "Higher wins: workspace › workspace default › personal › instance; environment and admin locks override all",
            fourLayerHelp: "Precedence details",
            modelSectionConnections: "Connections",
            modelSectionConnectionsHint: "Manage this layer's model connections and default model.",
            modelSectionOverrides: "Per-model overrides",
            modelSectionContext: "Context policy",
            modelSectionContextHint:
                "When context is compacted, how much is kept, and per-model overrides.",
            entryCount: "{count} entries",
            groupOps: "Instance operations",
            groupSecurity: "Security & permissions",
            groupInstanceResources: "Instance resources",
            groupMyResources: "My resources",
            resourceAgents: "Agent management",
            resourceMcp: "MCP",
            resourceCredentials: "Credentials",
            resourceSkills: "Skills",
            resourceKnowledge: "Knowledge bases",
            resourceMyCredentials: "My credentials",
            resourceKnowledgeMcp: "Knowledge base · MCP",
            builtInToolsSummaryBody:
                "Approval policy uses a tool's action class to decide how calls are handled. Tool classifications (action class and shape) are maintained under Resources > Built-in tools; this page no longer offers an editing entry.",
            builtInToolsSummaryLink: "Go to Resources > Built-in tools",
            backendGapBadgeGeneric: "Unavailable",
            backendGapHint: "Dimmed entries are unavailable; hover for details.",
            noAtomTitle: "This page applies no extra permission filter:",
            noAtomBody:
                "content is narrowed by ownership — an empty list does not mean you lack permission, and it does not mean data was lost; other people's entries are invisible by design and you will not see a 403 here.",
            atomDeniedTitle: "Insufficient permission",
            atomDeniedBody:
                "Missing the “{atom}” permission ({code}). This is an authorization problem, not a missing feature: an administrator must grant that atom to your account (or role).",
            atomDeniedNotGap:
                "Note: this is not a “feature not available yet” case — the server already supports it; your account is simply not granted.",
            // task-108 (2026-11-15): the `gapNoteAgent` key was deleted. Introduced by 3072eee0a (2026-11-10)
            // as the gap note for the instance-layer resource placeholder; its consumer was removed by
            // task-165 (b1e5d5eec) under "the real thing replaces the gap note", leaving 0 references (the only
            // dynamic channel `t(item.gapNoteKey)` is fed by gapNoteKnowledge alone). The copy had also become
            // false: instance-tier agent management moved to Org members /members in task-1471. D-1043 ("personal
            // layer" is the only layer name) is still witnessed by settings.contextTemplate.layerUser.
            // task-1494: MCP servers are registered by an instance admin under Tools → MCP.
            // Unreachable today (mcp has no gaps); the key stays to avoid key churn.
            gapNoteMcp:
                "MCP servers are registered by an instance admin under Tools → MCP; there is no personal-layer registration entry.",
            gapNoteKnowledge:
                "Knowledge bases are workspace-scoped today: the control plane has no manageable knowledge-base entity, only four workspace-partitioned endpoints, so there is no “library” to manage here.",
            navMonitoring: "Monitoring",
            navBrowserTools: "Browser tools",
            browserToolsTitle: "Browser tool access policy",
            navNetworkProxy: "Network proxy",
            navData: "Data",
            navToolFaces: "Tool classes",
            approvalTabPolicy: "Approval policy",
            navConfigLocks: "Config locks",
            navPresets: "Grant presets & grants",
            navAudit: "Audit log",
            // task-63：entry and page title share settings.authorizationOverview.title.
            domainLoadFailed: "Failed to load this configuration; retry.",
            domainLoading: "Loading configuration…",
            // task-18 (source: task-6 candidate C-2): no data-model vocabulary.
            // task-29 (L-2): distinct measure word from the editable-fields badge ("{count} editable");
            // keyCount semantics unchanged (entries stored at this layer).
            domainKeysCount: "{count} stored values in this layer (incl. read-only)",
            domainEditableCount: "{count} editable",
            // task-190 J1/J5: leave confirmation for page-level drafts (not shared with the
            // drawer close confirmation apd-unsaved-confirm).
            leaveDraftTitle: "Unsaved changes",
            leaveDraftDesc:
                "These settings domains have unsaved edits: {domains}. Leaving this page discards them.",
            leaveDraftKeep: "Keep editing",
            leaveDraftDiscard: "Discard and leave",
            domainEditableCountNote: "(plus {rows} per-model override rows)",
            domainEditableCountNoteEmpty: "(plus the per-model override table)",
            switchToUserLayer: "Switch to the personal layer",
            layerOnlyInstance: "This domain is configurable only at the instance layer",
            layerOnlyInstanceDetail:
                "{domain} is not in the personal layer's writable set (a CP-matrix fact), so the jump is blocked instead of landing on a 404.",
            dismiss: "Got it",
            // task-69: the gate is an action atom (READ_INSTANCE_CONTENT, mirroring CP
            // ConfigController.canReadInstanceContent), not the instance-admin capability — the two do
            // not imply each other, so capability wording lies about accounts that hold the capability
            // but not the atom. Wording mirrors SettingsPermissionGate's atomDeniedBody:
            // {atom} = readable name, {code} = machine code.
            forbiddenTitle: "This layer needs the “{atom}” permission",
            // task-18 (source: task-6 candidate C-4): no internal capability token; say where to grant it.
            // Sentence skeleton mirrors SettingsPermissionGate's atomDeniedBody ("Missing the
            // “{atom}” permission ({code}). This is an authorization problem, not a missing feature"),
            // plus "so nothing is loaded" and where to grant — one wording per semantic, not a third.
            forbiddenBody:
                "Your account is missing the “{atom}” permission ({code}), so no configuration is loaded. This is an authorization problem, not a missing feature: use the personal layer, or ask an administrator to grant it to your account under Settings → Grant presets & bindings.",
            backToUserLayer: "Go to the personal layer",
            notFoundTitle: "This page does not exist",
            notFoundBody:
                "This layer has no such configuration domain (or the domain is not writable at this layer). Use the left navigation.",
            backToDefault: "Back to the default page",
            menuButton: "Contents",
            closeMenu: "Close contents",
        },
    },
};
