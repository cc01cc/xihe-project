/**
 * WorkspaceWorkbench 系列 spec 共用的 i18n 夹具。
 *
 * 5 个 split 文件原本各自维护一份 messages：改一个键要改 5 处，且拆分时漏掉的
 * 容器/页签键（`workspace.containerMain`、`files.titleFiles` 等）会在
 * `expectNoRawI18nKey` 那里以「裸 i18n 键」的形式红掉。统一到这里后，
 * 夹具缺口只可能出现在一个地方。
 *
 * 补进来的键**不做自造文案**：`en` / `zh-Hans` 两侧均逐字取自真实语言包
 * （`src/i18n/messages/files.ts`、`common.ts`、`workspace-files.ts`、
 * `workspace-settings.ts`、`workspace-shell.ts`）。
 */
export const workbenchI18nMessages = {
    en: {
        workspace: {
            panelCode: "Code",
            panelChanges: "Changes",
            panelMonitor: "Monitor",
            panelAgents: "Agents",
            panelDelegation: "Delegation",
            // 会话配置容器页签的标签键；旧静态 context 页签的
            // panelContext 不在映射里。
            panelSessionConfig: "Session config",
            tabChatFallback: "Chat",
            toggleDelegation: "Toggle delegation",
            closePanel: "Close the auxiliary panel",
            dockTabs: "Workbench panels",
            dockOverflow: "More panels",
            dockCloseTab: "Close this panel",
            dockResize: "Resize the panel",
            dockFocusExpand: "Expand panel",
            dockFocusRestore: "Restore layout",
            dockFocusHint: "Fill the workspace with this panel",
            // 主列行尾开合图标；右栏「+」菜单/空态文案（本文件挂的是真 WorkspaceDock）。
            dockToggleOpen: "Expand the right panel",
            dockToggleClose: "Collapse the right panel",
            containerPlusNew: "New tab: choose a panel type",
            dockTabOpen: "Open",
            dockEmptyHint: "No panels are open yet. Use + above to pick one.",
            expandFiles: "Expand the file tree",
            collapseFiles: "Collapse the file tree",
            mainFloorHint: "Main column below 640px",
            toggleCode: "Toggle code",
            toggleDiff: "Toggle changes",
            toggleMonitor: "Toggle monitor",
            noSession: "No active session",
            agentManagement: "Agent management",
            addWorkspace: "Add workspace",
            settingsTitle: "Workspace settings",
            scheduledTasks: { nav: "Scheduled tasks" },
            // 容器行 / 页签行（workspace-files.ts）与壳层面板名（workspace-shell.ts）。
            tabClose: "Close tab",
            containerMain: "Main column",
            containerRight: "Right container",
            containerTabsLabelMain: "Main container tab row",
            containerTabsLabelRight: "Right container tab row",
            panelFiles: "Files",
            // 页签栏 `…` 更多菜单（workspace-settings.ts）。
            toolbarMore: "More",
        },
        sidebar: { newChat: "New chat", toolbarMore: "More" },
        auditPanels: { sessionTitle: "Audit" },
        // 文件树面板标题（files.ts）与通用「文件」名词（common.ts）。
        files: { titleFiles: "Files" },
        common: { files: "Files" },
    },
    "zh-Hans": {
        workspace: {
            tabClose: "关闭页签",
            containerMain: "主栏",
            containerRight: "右栏容器",
            containerTabsLabelMain: "主栏容器页签行",
            containerTabsLabelRight: "右栏容器页签行",
            panelFiles: "文件",
            toolbarMore: "更多",
        },
        files: { titleFiles: "文件" },
        common: { files: "文件" },
    },
};
