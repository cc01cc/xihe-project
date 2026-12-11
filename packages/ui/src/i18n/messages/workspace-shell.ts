/**
 * task-1062 · workspace 域分片（根键 `workspace`），属 工作区外壳：面板/SSE 通知/差异/停靠/编辑器/文件元信息。
 * 分组与键归属的唯一来源是 `workspace.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard workspace --write` 生成，勿手改。
 */
export const i18nRoot = "workspace";

export const shardMessages = {
    "zh-Hans": {
        panelCode: "代码",
        panelChanges: "变更",
        panelScratchpad: "私人记事本",
        // 首装种子工作区名对用户展示为本地化名称；数据库与 CP 种子保持原值。
        defaultName: "默认工作区",
        noWorkspaceTitle: "暂无工作区",
        noWorkspaceBody: "上一个工作区已删除。创建一个新的工作区开始使用文件、终端与智能体工具。",
        noWorkspaceCreate: "创建工作区",
        noWorkspaceFootnote:
            "每账号同时持有 1 个活动工作区 · 物理目录由系统按 hostRoot/workspaceId 派生，宿主机可直接访问",
        // D-1777/D-1778：目录树的面板身份（右栏容器），树不再有自己的容器行。
        panelFiles: "文件",
        // task-939（R76）: 待提交读面只在「变更」面板（`diffPending*`），文件面板不再镜像它；
        // 本键在 task-2196 后已无产品引用，待 task-2197 收账。
        gitReadfaceLoadFailed: "仓库状态加载失败",
        // task-550 / Q-i 第二半（用户裁定）：会话头常显。**两半都要在** ——
        // 只写「无文件系统授权限制」会让人以为完全没有边界，而 host 模式下 cwd 仍受 grants 约束
        // （runtime-1 实测 job_engine/mod.rs:1106-1140）。
        // task-7（2026-11-15，Lead 裁 **A 版**）：括号里原写「工作区路径边界仍生效」，会被读成
        // 「文件被限制在工作区内」。实测**只约束 cwd** —— validate_cwd 仅做 canonicalize + 落在
        // grants 内（:1122 / :1124-1132），Job Object 只管 kill-on-close（win.rs:58-92），全 runtime
        // 无 CreateRestrictedToken / AppContainer / 完整性级别 ⇒ 改成「只限启动目录，不限读写范围」。
        // B 版（再补「命令以你的系统账户身份运行」）**被否**：+19 列会触发 1024 档折行（卡面停止
        // 条件），且括号里那半句已足以表达「没有沙箱保护」；若后续实测 1024 不折行可另立小卡。
        sandboxEnforcement: "无文件系统授权限制（只限启动目录，不限读写范围）",
        // task-60 F-1：会话头行内短标签（全文 = sandboxEnforcement；<1536px 只显示图标）。
        sandboxEnforcementShort: "只限启动目录",
        panelMonitor: "监控",
        // BL-335：SSE 订阅上限（429）常驻横幅。语义是"通道停了"，所以文案说清**已停止刷新 + 怎么恢复**。
        sseSubscriberLimitTitle: "工作区文件事件连接数已达上限（每工作区 8 条）。",
        sseSubscriberLimitHint: "文件事件未连接；关闭不用的标签页后重试。",
        userEventsLimitTitle: "用户通知连接数已达上限（每位用户 8 条）。",
        userEventsLimitHint: "用户通知未连接，自动重连已停止；关闭不用的标签页后重试。",
        // PLAN-0676 T2：同一横幅的三态（t56 的 limit 态保留在上面两条，语义不变）。
        sseDisconnectedTitle: "工作区文件事件连接已断开。",
        sseDisconnectedHint: "文件事件可能已过期。点重试立即重连；仍失败时刷新本页。",
        sseReconnectingTitle: "工作区文件事件正在重连。",
        sseReconnectingHint: "文件事件可能延迟，无需操作。",
        sseNoticeRetry: "重试",
        approvalResolvedElsewhere: "这条审批已在其他窗口处理。",
        approvalResolvedElsewhereDraftKept: "你已经写的内容已保留，可以复制留用；提交已禁用。",
        sseNoticeHelp: "查看帮助",
        // task-1516：底部状态条的 CP 可达性（与「文件事件 SSE」分开，不混成一条）。
        cpStatusUnknown: "服务连接状态未知",
        cpStatusConnecting: "服务重连中",
        cpStatusConnected: "服务已连接",
        cpStatusDisconnected: "服务已断开",
        cpStatusRetry: "重试连接",
        cpStatusLastSuccess: "最近成功 {time}",
        cpStatusNever: "尚未成功连接",
        cpAgoJustNow: "刚刚",
        cpAgoSeconds: "{count} 秒前",
        cpAgoMinutes: "{count} 分钟前",
        cpAgoHours: "{count} 小时前",
        // BL-317b：移动端成员主入口（标题区）与独立成员 sheet。
        membersEntryLabel: "会话成员，{count} 人",
        membersEntryLabelWithMentions: "会话成员，{count} 人，{mentions} 个未读提及",
        mobileMembersHint: "点「更多」看策略、模型与移除。",
        participantMoreAction: "更多",
        panelMembers: "成员",
        // task-138：容器内的「会话配置」页签（D-1907 rev10 摘要条快捷开关开出的那份）。
        // task-6（DSD-1453）：旧静态 context 页签与其 panelContext 文案已退役，本键是会话
        // 设置唯一的面板页签文案。
        panelSessionConfig: "会话配置",
        panelAgents: "智能体",
        panelDelegation: "委派",
        diffTabTimeline: "快照时间线",
        diffTabPending: "待提交",
        diffDifferenceNote: "两个列表可能不一致：快照变更与待提交状态来源不同，二者不会合并。",
        diffRunChangedUnit: "个文件",
        diffPendingLoading: "正在读取待提交状态…",
        diffPendingLoadFailed: "待提交状态加载失败",
        diffPendingRetry: "重试",
        diffPendingNoRepo: "无待提交视图：当前工作区不是 Git 仓库。",
        diffPendingEmpty: "没有待提交的变更。",
        diffPendingCountUnit: "个文件",
        diffRefresh: "刷新待提交状态",
        closePanel: "关闭辅助面板",
        dockTabs: "工作台面板",
        dockOverflow: "更多面板",
        dockTabsFull: "面板数量已达上限，请先关闭一个面板",
        /**
         * D-1829（条目 58B）：主列首次破 640 底线的一次性提示（之后不再提示，标记落
         * `xihe-main-floor-hint-shown`，登出清除）。措辞要点：这是用户裁定的可接受形态，
         * 不是错误 —— 不用警告色/道歉语，只说明现状与两条出路。
         */
        mainFloorHint:
            "窗口较窄：主列已压缩到 640px 以下，右栏仍保持打开。拉宽窗口或收起右栏即可恢复。",
        dockCloseTab: "关闭此面板",
        dockResize: "调整面板宽度",
        dockFocusExpand: "放大面板",
        dockFocusRestore: "还原面板",
        dockFocusHint: "让面板占满工作台（主内容列隐藏，Esc 还原）",
        // task-88 ④：主列一级列头的右栏开合图标（aria-pressed = 右栏是否展开）。
        dockToggleOpen: "展开右栏",
        dockToggleClose: "收起右栏",
        // task-88 ②：0 页签时右栏的空态提示 + 「+」菜单里的已打开标记。
        dockEmptyHint: "右栏还没有页签。点上方的「+」选择要打开的面板。",
        dockTabOpen: "已打开",
        // task-1527：页签拖拽/键盘移位的右键菜单（可发现性入口；键位见 aria-keyshortcuts）。
        tabMoveMenuLabel: "页签操作",
        tabMoveLeft: "左移一位",
        tabMoveRight: "右移一位",
        tabMoveToMain: "移到主栏容器",
        tabMoveToRight: "移到右栏容器",
        // task-162 ①连带：dock 形态「手动/自动」两个标签键随字段删除（死键，卡面 5 键之外，报备）。
        treeResize: "调整文件树宽度",
        editorSelectFile: "从文件树选择文件",
        editorSave: "保存",
        editorSaved: "已保存",
        editorTruncated: "内容已截断，仅显示文件的一部分。",
        editorLoadFull: "加载完整内容",
        // ── task-78（Q-1116-21）：文件元信息面板 + 不可读三档 ─────────────────────
        // 三句话**必须不同** —— 今天三档共用 `editorTruncated` 那一句，而 oversized-empty
        // 一个字都没显示 ⇒ 那句话在撒谎（Lead 2026-11-16 抬成判据）。
        fileMetaTitle: "文件信息",
        fileMetaClose: "关闭文件信息",
        fileMetaUnparsable: "这是二进制或无法按文本解析的文件，只显示文件信息。",
        fileMetaOversizedPartial: "文件较大，只加载了开头的一部分。",
        // **不许**说「已截断」：一个字都没给，说「截断」会让人以为看到的是不完整的正文。
        fileMetaOversizedEmpty: "文件超出读取上限，正文未加载，只显示文件信息。",
        fileMetaPreviewBytes: "已加载前 {shown}，共 {total}。",
        fileMetaName: "名称",
        fileMetaPath: "路径",
        fileMetaType: "类型",
        fileMetaFile: "文件",
        fileMetaDir: "目录",
        fileMetaSize: "大小",
        fileMetaModified: "修改时间",
        fileMetaSymlink: "符号链接",
        fileMetaCreated: "创建时间",
        fileMetaUnknown: "未知",
        fileMetaFreshnessAge: "来自文件树快照，{seconds} 秒前读取，可能不是最新。",
        fileMetaFreshnessUnknown: "来自文件树快照，读取时间未知，可能不是最新。",
        // ── task-78 ① 目录详情页 v1 ─────────────────────────────────────────
        dirDetailTitle: "目录信息",
        dirDetailChildren: "子项",
        dirDetailCounts: "共 {total} 项（{dirs} 个目录，{files} 个文件）",
        dirDetailScope: "计数方式：文件树中可见的子项；隐藏文件与空的运行产物目录不计入。",
        dirDetailFreshnessAge: "来自文件树快照，{seconds} 秒前读取，可能不是最新。",
        dirDetailFreshnessUnknown: "来自文件树快照，读取时间未知，可能不是最新。",

        editorEdit: "编辑",
        editorDiff: "差异",
        tabBarLabel: "工作台页签",
        // task-38（DSD-1490「定语+导航」）：可见标签是产品文案（行 16 明写不改），
        // nav 地标的辅助技术语义另用 aria 专用键，带「导航」词根。
        tabBarAriaLabel: "工作台导航",
        // task-52 / batch-02（P1）：新建会话的**默认标题**（原先是前端硬编码英文
        // `"New Chat"`，见 `stores/session.ts#createSession`）。
        //
        // 为什么是「未命名会话」而不是「新会话」/「新建会话」：侧栏那个**动作按钮**已经叫
        // 「新建会话」（`sidebar.newChat`），若会话项也叫「新建会话」，用户分不清"这一行是
        // 我能点的动作还是一段历史"—— D-1703 P1-3 说的「同名不同物」正是这个形态。
        // 语义上与 CP 的空标题兜底 `"Untitled"`（`SessionService.normalizeTitle`）对齐，
        // 中文侧沿用既有「未命名」口径（`singleChat.untitled` / `standaloneChat.untitled`）。
        sessionDefaultTitle: "未命名会话",
        recipientSearchHint: "输入成员名搜索；当前会话可通知 {count} 位成员",
    },
    en: {
        panelCode: "Code",
        panelChanges: "Changes",
        panelScratchpad: "Private notes",
        defaultName: "Default workspace",
        noWorkspaceTitle: "No workspace yet",
        noWorkspaceBody:
            "The previous workspace was deleted. Create a new one to use files, terminals, and Agent tools again.",
        noWorkspaceCreate: "Create workspace",
        noWorkspaceFootnote:
            "One active workspace per account · the host directory is derived from hostRoot/workspaceId and is directly reachable on the host",
        // D-1777/D-1778: the directory tree's panel identity inside the right container.
        panelFiles: "Files",
        // task-939（R76）: the pending-commit read face lives in the Changes panel only
        // (`diffPending*`); this key has no product reference after task-2196, pending task-2197.
        gitReadfaceLoadFailed: "Failed to load repository status",
        // task-550: session-header annotation; both halves are mandatory (see zh comment).
        // task-7 (2026-11-15, Lead ruled option A): the old parenthetical "workspace path
        // boundary still applies" reads as "files are confined to the workspace", but the engine
        // only constrains the start directory — see the zh comment for the three source anchors.
        sandboxEnforcement:
            "No filesystem authorization checks (start directory only; read/write scope is not limited)",
        // task-60 F-1: inline header badge label (full text = sandboxEnforcement; icon-only <1536px).
        sandboxEnforcementShort: "Start dir only",
        panelMonitor: "Monitor",
        // BL-335: SSE subscriber limit (429) persistent banner.
        sseSubscriberLimitTitle: "Workspace file event connection limit reached (8 per workspace).",
        sseSubscriberLimitHint: "File events are disconnected. Close unused tabs, then retry.",
        userEventsLimitTitle: "User notification connection limit reached (8 per user).",
        userEventsLimitHint:
            "User notifications are disconnected and automatic retries have stopped. Close unused tabs, then retry.",
        // PLAN-0676 T2: the same banner's other two states.
        sseDisconnectedTitle: "Workspace file events are disconnected.",
        sseDisconnectedHint:
            "File events may be out of date. Retry to reconnect, or reload if it keeps failing.",
        sseReconnectingTitle: "Workspace file events are reconnecting.",
        sseReconnectingHint: "File events may briefly lag. No action needed.",
        sseNoticeRetry: "Retry",
        approvalResolvedElsewhere: "This approval was handled in another window.",
        approvalResolvedElsewhereDraftKept:
            "Your draft is kept so you can copy it, but submitting is disabled.",
        sseNoticeHelp: "Learn more",
        // task-1516: CP reachability in the bottom status bar (separate from the file-event SSE).
        cpStatusUnknown: "Service connection unknown",
        cpStatusConnecting: "Service reconnecting",
        cpStatusConnected: "Service connected",
        cpStatusDisconnected: "Service disconnected",
        cpStatusRetry: "Retry connection",
        cpStatusLastSuccess: "Last success {time}",
        cpStatusNever: "No successful connection yet",
        cpAgoJustNow: "just now",
        cpAgoSeconds: "{count}s ago",
        cpAgoMinutes: "{count}m ago",
        cpAgoHours: "{count}h ago",
        // BL-317b: mobile members entry (title area) + standalone members sheet.
        membersEntryLabel: "Session members, {count} total",
        membersEntryLabelWithMentions: "Session members, {count} total, {mentions} unread mentions",
        mobileMembersHint: "Open “More” for policy, model and removal.",
        participantMoreAction: "More",
        panelMembers: "Members",
        // task-138: in-container "session config" tab (opened by the D-1907 rev10 summary-bar
        // shortcut). task-6 (DSD-1453): the old static context tab and its panelContext label are
        // retired — this is now the only session-settings panel tab.
        panelSessionConfig: "Session config",
        panelAgents: "Agents",
        panelDelegation: "Delegation",
        diffTabTimeline: "Snapshot timeline",
        diffTabPending: "Pending commit",
        diffDifferenceNote:
            "The lists may differ because snapshot changes and pending status have different sources; they are never merged.",
        diffRunChangedUnit: "file(s)",
        diffPendingLoading: "Reading git status…",
        diffPendingLoadFailed: "Failed to load the pending-commit status",
        diffPendingRetry: "Retry",
        diffPendingNoRepo: "No pending-commit view: the current workspace is not a Git repository.",
        diffPendingEmpty: "Nothing pending commit.",
        diffPendingCountUnit: "file(s)",
        diffRefresh: "Refresh pending-commit status",
        closePanel: "Close the auxiliary panel",
        dockTabs: "Workbench panels",
        dockOverflow: "More panels",
        dockTabsFull: "Panel limit reached — close a panel first",
        /**
         * D-1829 (item 58B): one-time notice for the first time the main column drops
         * below the 640px floor (never repeated; the flag lives in
         * `xihe-main-floor-hint-shown` and is cleared on logout). Not an error — no
         * alarm tone, just the state and the two ways out.
         */
        mainFloorHint:
            "Narrow window: the main column is below 640px while the right panel stays open. Widen the window or collapse the panel to restore it.",
        dockCloseTab: "Close this panel",
        dockResize: "Resize the panel",
        dockFocusExpand: "Expand panel",
        dockFocusRestore: "Restore layout",
        dockFocusHint: "Fill the workspace with this panel (main column hidden, Esc restores)",
        dockToggleOpen: "Expand the right panel",
        dockToggleClose: "Collapse the right panel",
        dockEmptyHint: "No panels are open yet. Use + above to pick one.",
        dockTabOpen: "Open",
        // task-1527: tab move/transfer context menu (discoverability; shortcuts via aria-keyshortcuts).
        tabMoveMenuLabel: "Tab actions",
        tabMoveLeft: "Move left",
        tabMoveRight: "Move right",
        tabMoveToMain: "Move to main container",
        tabMoveToRight: "Move to right container",
        treeResize: "Resize the file tree",
        editorSelectFile: "Select a file from the tree",
        editorSave: "Save",
        editorSaved: "Saved",
        editorTruncated: "Content truncated: only part of the file is shown.",
        editorLoadFull: "Load the full content",
        fileMetaTitle: "File information",
        fileMetaClose: "Close file information",
        fileMetaUnparsable:
            "That file is binary or not text-parsable; only its information is shown.",
        fileMetaOversizedPartial: "The file is large; only the beginning was loaded.",
        fileMetaOversizedEmpty:
            "The file exceeds the read limit, so the body was not loaded; only its information is shown.",
        fileMetaPreviewBytes: "Loaded the first {shown} of {total}.",
        fileMetaName: "Name",
        fileMetaPath: "Path",
        fileMetaType: "Type",
        fileMetaFile: "File",
        fileMetaDir: "Directory",
        fileMetaSize: "Size",
        fileMetaModified: "Modified",
        fileMetaSymlink: "Symlink",
        fileMetaCreated: "Created",
        fileMetaUnknown: "Unknown",
        fileMetaFreshnessAge:
            "From the file-tree snapshot read {seconds} seconds ago; it may be out of date.",
        fileMetaFreshnessUnknown:
            "From the file-tree snapshot (read time unknown); it may be out of date.",
        dirDetailTitle: "Directory information",
        dirDetailChildren: "Children",
        dirDetailCounts: "{total} in total ({dirs} directories, {files} files)",
        dirDetailScope:
            "Counted over children visible in the file tree; hidden files and empty temporary artifact directories are excluded.",
        dirDetailFreshnessAge:
            "From the file-tree snapshot read {seconds} seconds ago; it may be out of date.",
        dirDetailFreshnessUnknown:
            "From the file-tree snapshot (read time unknown); it may be out of date.",

        editorEdit: "Edit",
        editorDiff: "Diff",
        tabBarLabel: "Workbench tabs",
        // task-38 (DSD-1490): the visible label is product copy (row 16 keeps it unchanged);
        // the nav landmark gets an aria-only key carrying the "navigation" root.
        tabBarAriaLabel: "Workbench navigation",
        sessionDefaultTitle: "Untitled session",
        recipientSearchHint:
            "Type a member name to search; {count} member(s) can be notified in this session",
    },
};
