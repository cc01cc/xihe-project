/**
 * task-69 · 页签三元组（S1 纯函数层，本卡**不接线**：TabBar/Workbench/Dock 的消费者改造在 task-140）。
 *
 * 页签 id = `(workspaceId 命名空间, sessionId 可空, view)` 的三元组：workspace 由持久键承担，
 * id 字符串里只带 session 与 view。`container` **不进 id**，由 view 派生（chat ⇒ main，其余 ⇒ right），
 * 保住 `lib/containers.ts` 的不变式「归属是数据、与宽度无关、不落盘」。
 *
 * 旧格式 `session:<sid>`（无 view 段）= chat，**只在读侧迁移**；写侧只产三元组。
 * 这条旧格式读规则是为 task-69 之后的持久键拆分（task-140 S2）留的迁移口，
 * 现在没有任何 writer 消费它 —— 本文件零副作用，纯派生。
 */
import { DOCK_MAX_TABS } from "../../../composables/useWorkspaceLayout";
import { shortId } from "../../../lib/shortId";
import type { ContainerId } from "./containers";

/** 会话视图：必须绑定一个会话。`chat` 落 main，其余落 right。 */
export const SESSION_VIEWS = ["chat", "monitor", "members", "changes", "delegation"] as const;
export type SessionView = (typeof SESSION_VIEWS)[number];

/**
 * 工作区视图：与具体会话无关。**必须是 `DOCK_TAB_IDS` 的子集**（本文件不复制面板 IA 清单，
 * 单测 `workTabs.spec.ts` 有一条集合包含断言把两者钉在一起）。
 */
export const PANEL_VIEWS = ["files", "code"] as const;
export type PanelView = (typeof PANEL_VIEWS)[number];

/** main 行可见上限（工作台 `max-visible-tabs`）；right 行沿用 `DOCK_MAX_TABS`。 */
export const MAIN_MAX_TABS = 8;

export type WorkTabId = `session:${string}:${SessionView}` | `panel:${PanelView}`;

export interface WorkTab {
    readonly id: WorkTabId;
    /** `panel:*` 恒 null。 */
    readonly sessionId: string | null;
    readonly view: SessionView | PanelView;
}

const SESSION_PREFIX = "session:";
const PANEL_PREFIX = "panel:";

const SESSION_VIEW_SET: ReadonlySet<string> = new Set(SESSION_VIEWS);
const PANEL_VIEW_SET: ReadonlySet<string> = new Set(PANEL_VIEWS);

export function isSessionView(value: unknown): value is SessionView {
    return typeof value === "string" && SESSION_VIEW_SET.has(value);
}

export function isPanelView(value: unknown): value is PanelView {
    return typeof value === "string" && PANEL_VIEW_SET.has(value);
}

/** 新写入口：`workTabIdForSession("a")` = chat（唯一的默认值，别在调用点各写一遍）。 */
export function workTabIdForSession(sessionId: string, view: SessionView = "chat"): WorkTabId {
    return `${SESSION_PREFIX}${sessionId}:${view}`;
}

export function workTabIdForPanel(view: PanelView): WorkTabId {
    return `${PANEL_PREFIX}${view}`;
}

/**
 * 解析 id：**先新格式，再旧格式**。
 *
 * - `session:<sid>:<view>` ⇒ 三元组；
 * - `session:<sid>`（旧载荷，无 view 段）⇒ 视作 chat，返回**新格式 id**（迁移读）；
 * - `panel:<view>` ⇒ 工作区视图；其余（含 C3 之前的页面 id `environment` / `settings`）⇒ null。
 *
 * 用 `lastIndexOf(":")` 切 view 段：session id 万一含冒号，也只会把最后一段当视图，
 * 且该段必须命中清单，否则整串回落到旧格式判定。
 */
export function parseWorkTab(id: string): WorkTab | null {
    if (typeof id !== "string" || id.length === 0) return null;
    if (id.startsWith(PANEL_PREFIX)) {
        const view = id.slice(PANEL_PREFIX.length);
        return isPanelView(view) ? { id: workTabIdForPanel(view), sessionId: null, view } : null;
    }
    if (!id.startsWith(SESSION_PREFIX)) return null;
    const rest = id.slice(SESSION_PREFIX.length);
    if (rest.length === 0) return null;
    const cut = rest.lastIndexOf(":");
    if (cut > 0) {
        const view = rest.slice(cut + 1);
        const sessionId = rest.slice(0, cut);
        return isSessionView(view)
            ? { id: workTabIdForSession(sessionId, view), sessionId, view }
            : null;
    }
    // 旧格式（**整串没有 view 段**）⇒ chat：只读迁移，写侧永远产三元组。
    // 有冒号但末段不是合法视图 ⇒ 非法（不猜成「含冒号的 session id」：那会把损坏载荷渲染成死页签）。
    if (cut >= 0) return null;
    return { id: workTabIdForSession(rest, "chat"), sessionId: rest, view: "chat" };
}

export function isWorkTabId(value: unknown): value is WorkTabId {
    return typeof value === "string" && parseWorkTab(value) !== null;
}

export function sessionIdOfWorkTab(id: WorkTabId): string | null {
    return parseWorkTab(id)?.sessionId ?? null;
}

export function viewOfWorkTab(id: WorkTabId): SessionView | PanelView {
    return parseWorkTab(id)?.view ?? "chat";
}

/** 归属纯函数：`chat` ⇒ main，其余全部 ⇒ right（与宽度 / mode 无关）。 */
export function containerOfWorkTab(id: WorkTabId): ContainerId {
    return viewOfWorkTab(id) === "chat" ? "main" : "right";
}

/**
 * 每个容器的页签上限：main 8（`MAIN_MAX_TABS`）/ right 6（`DOCK_MAX_TABS`，右栏页签额度同源）。
 *
 * 导出给 `composables/useWorkspaceLayout.ts` 的 dock 页签净化共用（task-138）：
 * route 页签与 dock 面板是两套 id 空间，但「按容器计额度」这条规则必须只有一份实现。
 */
export function capFor(container: ContainerId): number {
    return container === "main" ? MAIN_MAX_TABS : DOCK_MAX_TABS;
}

/**
 * 净化页签集合：丢弃非法、去重（保序）、**按容器各自**限流（main 8 / right 6）。
 *
 * 上限按容器而不是整体：两行是同一空间的两个投影，一行满了不该吃掉另一行的额度
 * （否则先开 6 个右侧面板就能把 main 行挤到 2 个）。
 */
export function normalizeWorkTabs(value: unknown): WorkTabId[] {
    if (!Array.isArray(value)) return [];
    const out: WorkTabId[] = [];
    const used: Record<ContainerId, number> = { main: 0, right: 0 };
    for (const raw of value) {
        const tab = typeof raw === "string" ? parseWorkTab(raw) : null;
        if (!tab) continue;
        if (out.includes(tab.id)) continue;
        const container = containerOfWorkTab(tab.id);
        if (used[container] >= capFor(container)) continue;
        used[container] += 1;
        out.push(tab.id);
    }
    return out;
}

/**
 * 旧载荷迁移：`openTabs: ["session:a", ...]` ⇒ `["session:a:chat", ...]`。
 * 与 `normalizeWorkTabs` 同一实现是刻意的 —— 迁移不是第二条规则，只是「旧格式能被解析」。
 */
export function migrateLegacyOpenTabs(value: unknown): WorkTabId[] {
    return normalizeWorkTabs(value);
}

/**
 * task-1645 / D-1978：主区页签是工作台级窗口，右栏页签是当前会话的辅助面板。
 *
 * 两个页签组件只共享这一份视觉契约：外层只负责布局，选中底色、正文色与指示条都落在
 * `TabsTrigger[data-active]` 上，并且只消费 task-1642 定义的 `--selected-*` token。
 * 右栏选中的底色更轻、指示条更细，避免两套作用域看起来是同一层容器。
 */
export type WorkspaceTabScope = "workbench" | "session";

const TAB_TRIGGER_BASE =
    "h-auto max-w-52 min-w-0 flex-1 justify-start rounded-md px-2 py-1 text-left text-xs after:hidden hover:bg-accent/60";

const TAB_SCOPE_CLASS: Record<WorkspaceTabScope, string> = {
    workbench:
        "data-active:bg-selected-bg! data-active:text-selected-fg! data-active:font-semibold! after:bg-selected-indicator!",
    session:
        "data-active:bg-selected-bg/60! data-active:text-selected-fg! data-active:font-semibold! after:bg-selected-indicator! after:h-px!",
};

export function workspaceTabItemClass(extra = ""): string {
    return `group relative inline-flex min-w-0 items-center rounded-md ${extra}`.trim();
}

export function workspaceTabTriggerClass(scope: WorkspaceTabScope, extra = ""): string {
    // The close button is a sibling absolutely positioned inside the tab item (task-1687),
    // so the trigger reserves its hit box on the right instead of shrinking underneath it.
    return `${TAB_TRIGGER_BASE} pr-8 ${TAB_SCOPE_CLASS[scope]} ${extra}`.trim();
}

/** In-tab close button: anchored to the tab item, never a sibling in the flex flow. */
export function workspaceTabCloseClass(extra = ""): string {
    return `absolute right-0.5 top-1/2 z-10 inline-flex min-h-7 min-w-7 -translate-y-1/2 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-background/60 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${extra}`.trim();
}

/** Overflow-menu / non-tab close button: stays in the row flow. */
export function workspaceTabInlineCloseClass(extra = ""): string {
    return `inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-background/60 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${extra}`.trim();
}

/**
 * Append the session short id only to titles that collide. Keeping the operation pure
 * lets the tab bar and any future container projection share one disambiguation rule.
 */
export function disambiguateSessionTabLabels(
    entries: ReadonlyArray<{ id: string; label: string; sessionId: string }>,
): Map<string, string> {
    const counts = new Map<string, number>();
    for (const entry of entries) {
        counts.set(entry.label, (counts.get(entry.label) ?? 0) + 1);
    }
    const labels = new Map<string, string>();
    for (const entry of entries) {
        labels.set(
            entry.id,
            (counts.get(entry.label) ?? 0) > 1
                ? `${entry.label} · ${shortId(entry.sessionId)}`
                : entry.label,
        );
    }
    return labels;
}

/**
 * task-1645 / D-1978：右栏的持久作用域必须带 sessionId。
 *
 * 存储键按 workspace + session 分开；值里的每个页签 id 也包裹 sessionId，防止同一份 JSON
 * 被错误回放到另一个会话。外层 `pane:right:*` 仍是运行期 dock id，解析时再还原。
 */
const SESSION_RIGHT_LAYOUT_PREFIX = "xihe-layout-session-right:";
const SESSION_RIGHT_TAB_PREFIX = "session-right:";
const SESSION_MAIN_LAYOUT_PREFIX = "xihe-layout-session-main:";
const SESSION_MAIN_TAB_PREFIX = "session-main:";

/**
 * 拖拽桥的作用域键：workspace + session 都必须参与。
 *
 * 页签本身可能没有 session 段（静态面板是 `pane:main:code`），所以不能只靠 id 判断
 * 「这次拖拽属于哪个会话」。源/目标容器行都用这条键对齐后，跨会话的幽灵拖拽在落到
 * 布局模型前就会被拒绝。
 */
export function workbenchScopeKey(workspaceId: string, sessionId: string | null): string {
    return `${encodeURIComponent(workspaceId)}:${encodeURIComponent(sessionId ?? "")}`;
}

export function sessionRightLayoutKey(workspaceId: string, sessionId: string): string {
    return `${SESSION_RIGHT_LAYOUT_PREFIX}${encodeURIComponent(workspaceId)}:${encodeURIComponent(sessionId)}`;
}

export function sessionRightTabId(sessionId: string, tabId: string): string {
    return `${SESSION_RIGHT_TAB_PREFIX}${encodeURIComponent(sessionId)}:${encodeURIComponent(tabId)}`;
}

export function parseSessionRightTabId(
    value: unknown,
): { sessionId: string; tabId: string } | null {
    if (typeof value !== "string" || !value.startsWith(SESSION_RIGHT_TAB_PREFIX)) return null;
    const rest = value.slice(SESSION_RIGHT_TAB_PREFIX.length);
    const cut = rest.indexOf(":");
    if (cut <= 0 || cut === rest.length - 1) return null;
    try {
        return {
            sessionId: decodeURIComponent(rest.slice(0, cut)),
            tabId: decodeURIComponent(rest.slice(cut + 1)),
        };
    } catch {
        return null;
    }
}

/**
 * 主区持久化也按 workspace + session 分开。
 *
 * 现有 workspace 快照仍保留 `openTabs` / `dockTabs` 的主区投影，但那只用于布局壳；
 * 页签集合的真源是这条会话键。两边同时存在时，模型先读会话键，再重写投影，禁止把
 * workspace 快照当 fallback 回放到另一个会话。
 */
export function sessionMainLayoutKey(workspaceId: string, sessionId: string): string {
    return `${SESSION_MAIN_LAYOUT_PREFIX}${encodeURIComponent(workspaceId)}:${encodeURIComponent(sessionId)}`;
}

/** 主区页签在盘上的身份：即使内层是静态 `pane:*`，外层也带 sessionId。 */
export function sessionMainTabId(sessionId: string, tabId: string): string {
    return `${SESSION_MAIN_TAB_PREFIX}${encodeURIComponent(sessionId)}:${encodeURIComponent(tabId)}`;
}

export function parseSessionMainTabId(value: unknown): { sessionId: string; tabId: string } | null {
    if (typeof value !== "string" || !value.startsWith(SESSION_MAIN_TAB_PREFIX)) return null;
    const rest = value.slice(SESSION_MAIN_TAB_PREFIX.length);
    const cut = rest.indexOf(":");
    if (cut <= 0 || cut === rest.length - 1) return null;
    try {
        return {
            sessionId: decodeURIComponent(rest.slice(0, cut)),
            tabId: decodeURIComponent(rest.slice(cut + 1)),
        };
    } catch {
        return null;
    }
}
