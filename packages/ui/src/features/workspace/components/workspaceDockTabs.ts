import type { DockTabId, StaticDockTabId } from "../../../composables/useWorkspaceLayout";
import { shortId } from "../../../lib/shortId";
import { SESSION_CONFIG_VIEW, paneTabSessionId, paneTabView } from "../lib/panelTabs";

/** Static dock panels are registered here; `multiInstance` decides the "+" menu semantics. */
export interface DockPanelDefinition {
    /** i18n key for the panel type label. */
    labelKey: string;
    /**
     * `true` = the panel hosts **object tabs** (files / code / changes); the dock keeps one
     * container tab and the panel's own strip adds one tab per object.
     * `false` = singleton panel: at most one tab, a repeated open only focuses it.
     */
    multiInstance: boolean;
    /**
     * Where the object name in the tab title comes from.
     * `active-file` = the panel's current file (`FileEditor`); `null` = type label only.
     */
    objectName: "active-file" | null;
}

/** A dock tab as rendered by `WorkspaceDock` (label already localized). */
export interface DockTab {
    /** Tab id; the dock stays string-generic so tests and future panels can inject. */
    id: string;
    label: string;
    /**
     * task-1527：该页签是否可在容器内重排 / 跨容器迁移。
     * 只有真正的 dock 面板页签为 `true`；空白页签与路由会话页签恒 `false`。
     */
    movable?: boolean;
}

/** One row in a container "+" menu. */
export interface DockMenuItem {
    id: DockTabId;
    label: string;
    /** Singleton: whether the panel is already open (`menuitemcheckbox`). Multi: ignored. */
    checked: boolean;
    multiInstance: boolean;
    testid: string;
}

/**
 * task-1409（用户 2026-11-28 裁 (a)）：深链 `?agent=<pid>` 要不要改指成员页。
 *
 * <p><b>落点变更</b>：旧形态把它接到 dock 的 `agents` 页签，而那个页签是迁页残留（成员页
 * 早已承载同一个 `WorkspaceAgentsPanel`）。现在深链改指
 * `/workspace/{id}/members?agent=<pid>`，由成员页把该主体展开在合并后的成员列表里。</p>
 *
 * <p><b>为什么仍是纯函数</b>：它原本只是 workbench 里的一句 early return，设备视口/空值
 * 守卫在单测里看不见也不会红（`D-1046`：不会红的判据等于没有判据）。抽出来后「无目标
 * 不跳转」由一条纯函数用例守住：把返回值改成恒 true，它就红。</p>
 */
export function shouldRedirectAgentDeepLink(agentId: string | null): agentId is string {
    return agentId !== null;
}

/**
 * task-1468：面板注册表（**唯一**的实例策略来源）。
 *
 * <p>单例 / 多例在**注册处**声明，菜单与打开逻辑只读这张表 —— 不在点击处理里按 id 字符串
 * 分支。多例面板的对象身份（文件路径）由面板内部的页签条维护：`FileEditor` 的
 * `EditorTabBar` 与 `openFile` 按路径去重，dock 只保证容器页签存在并聚焦。</p>
 */
export const DOCK_PANEL_DEFINITIONS: Record<StaticDockTabId, DockPanelDefinition> = {
    code: { labelKey: "workspace.panelCode", multiInstance: true, objectName: "active-file" },
    /**
     * `D-1777`/`D-1778`（task-65 A 段）：`files` = **目录树的面板身份**。
     *
     * <p>为什么树要有一个面板 id 而不是留在"固定列"：用户 2026-11-17 明言「两栏各自是一个容器」
     * 且「中栏有的组件右栏也都有」⇒ 可判形式是「任意面板都能投进任一容器」。树若不做面板，
     * 它就是唯一投不进去的东西，等价性只有它这一处破口（`D-1778`）。</p>
     */
    files: { labelKey: "workspace.panelFiles", multiInstance: true, objectName: null },
    changes: { labelKey: "workspace.panelChanges", multiInstance: true, objectName: null },
    notes: { labelKey: "workspace.panelScratchpad", multiInstance: false, objectName: null },
    monitor: { labelKey: "workspace.panelMonitor", multiInstance: false, objectName: null },
    members: { labelKey: "workspace.panelMembers", multiInstance: false, objectName: null },
    delegation: { labelKey: "workspace.panelDelegation", multiInstance: false, objectName: null },
    audit: { labelKey: "auditPanels.sessionTitle", multiInstance: false, objectName: null },
};

/** i18n key per dock panel; the workbench localizes them before passing down. */
export const DOCK_TAB_LABEL_KEYS: Record<DockTabId, string> = Object.fromEntries(
    Object.entries(DOCK_PANEL_DEFINITIONS).map(([id, definition]) => [id, definition.labelKey]),
) as Record<DockTabId, string>;

/**
 * task-138：`session-config` 容器页签的 i18n key。
 *
 * <p>task-6（`DSD-1453` / N-6 选 A）之后它是**会话设置唯一的面板页签**：旧的静态 `context`
 * 页签（与 `workspace.panelContext`）已退役，两者本体本就是同一份 `SessionContextPanel`。
 * 名字仍单独一条而**不是**复用旧 key ——`panelContext` 已随页签删除（i18n 无残留），
 * 产品文案也一直分称「会话设置」（页签内标题）/「会话配置」（页签标签）。</p>
 */
export const SESSION_CONFIG_LABEL_KEY = "workspace.panelSessionConfig";

/** `session-config` 是单例（同一会话重复打开只聚焦；不同会话靠 sid 区分）。 */
export const SESSION_CONFIG_DEFINITION: DockPanelDefinition = {
    labelKey: SESSION_CONFIG_LABEL_KEY,
    multiInstance: false,
    objectName: null,
};

/**
 * 页签 id → 面板注册项。裸 id 与 `pane:*` 都按 **view** 取同一份策略（容器不参与策略）。
 * 未知 id 返回 `null`，调用方按单例处理（守住「不认识的页签不新开」）。
 */
export function dockPanelDefinition(id: string): DockPanelDefinition | null {
    const view = paneTabView(id) ?? id;
    if (view === SESSION_CONFIG_VIEW) return SESSION_CONFIG_DEFINITION;
    return (
        (DOCK_PANEL_DEFINITIONS as Record<string, DockPanelDefinition | undefined>)[view] ?? null
    );
}

/** Dock tab label with the registry-declared object name (multi-instance panels only). */
export function dockTabLabelWithObject(
    id: string,
    translate: (key: string) => string,
    activeFileName: string | null,
): string {
    const label = dockTabLabel(id, translate);
    const definition = dockPanelDefinition(id);
    return definition?.objectName === "active-file" && activeFileName
        ? `${label} · ${activeFileName}`
        : label;
}

/**
 * 页签 id → 已本地化标签（task-138 第三形态 `pane:<container>:<view>[:<sid>]`）。
 *
 * <p><b>为什么不能直接查 `DOCK_TAB_LABEL_KEYS[id]`</b>：那张表按**面板身份**建键，而 pane id
 * 带容器与会话后缀 ⇒ 直接查是 `undefined`，`t(undefined)` 会把页签渲染成空标签。</p>
 *
 * <p><b>口径</b>：静态 view 按 view 取标签（**容器不参与**，同一组件在两栏同名）；`session-config`
 * 额外拼上会话短标识（task-1533 收敛：原先这里自己截了十六进制前 8 位，与成员详情、复制行为
 * 三处口径不一致），否则同一容器里两份会话配置页签完全同名、用户无法分辨。非法/未知 id
 * 原样回显 —— 宁可露出 id，也不要渲染空标签。</p>
 */
export function dockTabLabel(id: string, translate: (key: string) => string): string {
    const view = paneTabView(id);
    if (view === null) {
        const key = (DOCK_TAB_LABEL_KEYS as Record<string, string | undefined>)[id];
        return key === undefined ? id : translate(key);
    }
    if (view === SESSION_CONFIG_VIEW) {
        const base = translate(SESSION_CONFIG_LABEL_KEY);
        const sessionId = paneTabSessionId(id);
        return sessionId === null ? base : `${base} · ${shortId(sessionId)}`;
    }
    const key = (DOCK_TAB_LABEL_KEYS as Record<string, string | undefined>)[view];
    return key === undefined ? view : translate(key);
}
