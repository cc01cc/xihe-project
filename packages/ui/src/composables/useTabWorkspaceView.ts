import { getActivePinia } from "pinia";
import { useAuthStore } from "../stores/auth";
import {
    isActiveColumn,
    isDockTabId,
    isOpenTarget,
    type ActiveColumn,
    type DockTabId,
    type OpenTarget,
} from "./useWorkspaceLayout";
import { isWorkTabId } from "../features/workspace/lib/workTabs";

/**
 * Browser-tab-private workbench view.
 *
 * <p>The durable geometry (nav/tree/dock widths, session order, pins) lives in CP.
 * Open tabs, active tabs, collapse/focus, the current column and the file open target
 * are view state of one browser tab only. Keeping them in sessionStorage means a
 * duplicated or sibling tab gets its own copy instead of racing the first tab.</p>
 */
export const TAB_WORKSPACE_VIEW_PREFIX = "xihe:tab-view:v1:";
export const TAB_WORKSPACE_VIEW_VERSION = 1;
export const TAB_VIEW_ANONYMOUS_USER = "anonymous";

export interface TabSessionView {
    mainTabs: string[];
    activeMainTab: DockTabId | null;
    rightTabs: DockTabId[];
    activeRightTab: DockTabId | null;
    treeCollapsed: boolean;
    dockCollapsed: boolean;
    dockFocus: boolean;
    activeColumn: ActiveColumn;
    openTarget: OpenTarget;
}

export interface TabWorkspaceDocument {
    version: number;
    sessions: Record<string, TabSessionView>;
}

export type TabSessionViewPatch = Partial<TabSessionView>;

export function defaultTabSessionView(): TabSessionView {
    return {
        mainTabs: [],
        activeMainTab: null,
        rightTabs: [],
        activeRightTab: null,
        treeCollapsed: false,
        dockCollapsed: true,
        dockFocus: false,
        activeColumn: "main",
        openTarget: "right",
    };
}

export function tabWorkspaceViewKey(userId: string, workspaceId: string): string {
    return `${TAB_WORKSPACE_VIEW_PREFIX}${encodeURIComponent(userId)}:${encodeURIComponent(
        workspaceId,
    )}`;
}

export function readCachedTabViewUserId(): string {
    const pinia = getActivePinia();
    if (pinia) {
        try {
            const id = useAuthStore(pinia).user?.id;
            if (typeof id === "string" && id.trim().length > 0) return id;
        } catch {
            // Pinia may not be active in isolated component tests.
        }
    }
    if (typeof localStorage !== "undefined") {
        try {
            const raw = localStorage.getItem("xihe-user");
            if (raw) {
                const parsed = JSON.parse(raw) as { id?: unknown } | null;
                if (typeof parsed?.id === "string" && parsed.id.trim().length > 0) {
                    return parsed.id;
                }
            }
        } catch {
            // Missing or malformed identity means an anonymous, isolated store.
        }
    }
    return TAB_VIEW_ANONYMOUS_USER;
}

function defaultStorage(): Storage | null {
    if (typeof sessionStorage === "undefined") return null;
    return sessionStorage;
}

function uniqueStrings(value: unknown): string[] {
    if (!Array.isArray(value)) return [];
    const seen = new Set<string>();
    const out: string[] = [];
    for (const item of value) {
        if (typeof item !== "string" || item.length === 0 || seen.has(item)) continue;
        seen.add(item);
        out.push(item);
    }
    return out;
}

function normalizeMainTabs(value: unknown): string[] {
    return uniqueStrings(value).filter((id) => isDockTabId(id) || isWorkTabId(id));
}

function normalizeRightTabs(value: unknown): DockTabId[] {
    return uniqueStrings(value).filter((id): id is DockTabId => isDockTabId(id));
}

function normalizeActiveMain(value: unknown, tabs: readonly string[]): DockTabId | null {
    return isDockTabId(value) && tabs.includes(value) ? value : null;
}

function normalizeActiveRight(value: unknown, tabs: readonly DockTabId[]): DockTabId | null {
    return isDockTabId(value) && tabs.includes(value) ? value : null;
}

function normalizeTabSessionView(
    value: unknown,
    base: TabSessionView | null = null,
): TabSessionView | null {
    if (typeof value !== "object" || value === null) return null;
    const raw = value as Record<string, unknown>;
    const fallback = base ?? defaultTabSessionView();
    const mainTabs = Array.isArray(raw.mainTabs)
        ? normalizeMainTabs(raw.mainTabs)
        : [...fallback.mainTabs];
    const rightTabs = Array.isArray(raw.rightTabs)
        ? normalizeRightTabs(raw.rightTabs)
        : [...fallback.rightTabs];
    return {
        mainTabs,
        activeMainTab: normalizeActiveMain(
            raw.activeMainTab === undefined ? fallback.activeMainTab : raw.activeMainTab,
            mainTabs,
        ),
        rightTabs,
        activeRightTab: normalizeActiveRight(
            raw.activeRightTab === undefined ? fallback.activeRightTab : raw.activeRightTab,
            rightTabs,
        ),
        treeCollapsed:
            typeof raw.treeCollapsed === "boolean" ? raw.treeCollapsed : fallback.treeCollapsed,
        dockCollapsed:
            typeof raw.dockCollapsed === "boolean" ? raw.dockCollapsed : fallback.dockCollapsed,
        dockFocus: typeof raw.dockFocus === "boolean" ? raw.dockFocus : fallback.dockFocus,
        activeColumn: isActiveColumn(raw.activeColumn) ? raw.activeColumn : fallback.activeColumn,
        openTarget: isOpenTarget(raw.openTarget) ? raw.openTarget : fallback.openTarget,
    };
}

function emptyDocument(): TabWorkspaceDocument {
    return { version: TAB_WORKSPACE_VIEW_VERSION, sessions: {} };
}

function normalizeDocument(value: unknown): TabWorkspaceDocument {
    if (typeof value !== "object" || value === null) return emptyDocument();
    const raw = value as Record<string, unknown>;
    if (raw.version !== TAB_WORKSPACE_VIEW_VERSION) return emptyDocument();
    if (typeof raw.sessions !== "object" || raw.sessions === null) return emptyDocument();
    const sessions: Record<string, TabSessionView> = {};
    for (const [sessionId, session] of Object.entries(raw.sessions)) {
        if (typeof sessionId !== "string" || sessionId.length === 0) continue;
        const normalized = normalizeTabSessionView(session);
        if (normalized) sessions[sessionId] = normalized;
    }
    return { version: TAB_WORKSPACE_VIEW_VERSION, sessions };
}

export function readTabWorkspaceDocument(
    userId: string,
    workspaceId: string,
    storage: Storage | null = defaultStorage(),
): TabWorkspaceDocument {
    if (!storage) return emptyDocument();
    try {
        const raw = storage.getItem(tabWorkspaceViewKey(userId, workspaceId));
        return raw ? normalizeDocument(JSON.parse(raw)) : emptyDocument();
    } catch {
        return emptyDocument();
    }
}

export function writeTabWorkspaceDocument(
    workspace: { userId: string; workspaceId: string; document: TabWorkspaceDocument },
    storage: Storage | null = defaultStorage(),
): void {
    const { userId, workspaceId, document } = workspace;
    if (!storage) return;
    try {
        storage.setItem(
            tabWorkspaceViewKey(userId, workspaceId),
            JSON.stringify(normalizeDocument(document)),
        );
    } catch {
        // A full or unavailable sessionStorage must not break the workbench.
    }
}

/** tab 会话读写的定位三元组（用户 / 工作区 / 会话）。 */
export interface TabSessionScope {
    userId: string;
    workspaceId: string;
    sessionId: string;
}

export function readTabSessionView(
    { userId, workspaceId, sessionId }: TabSessionScope,
    storage: Storage | null = defaultStorage(),
): TabSessionView | null {
    if (!sessionId) return null;
    return readTabWorkspaceDocument(userId, workspaceId, storage).sessions[sessionId] ?? null;
}

export function patchTabSessionView(
    { userId, workspaceId, sessionId }: TabSessionScope,
    patch: TabSessionViewPatch,
    storage: Storage | null = defaultStorage(),
): TabSessionView | null {
    if (!sessionId) return null;
    const document = readTabWorkspaceDocument(userId, workspaceId, storage);
    const next = normalizeTabSessionView(patch, document.sessions[sessionId] ?? null);
    if (!next) return null;
    document.sessions[sessionId] = next;
    writeTabWorkspaceDocument({ userId, workspaceId, document }, storage);
    return next;
}

export function clearTabWorkspaceViewsForUser(
    userId: string,
    storage: Storage | null = defaultStorage(),
): void {
    if (!storage || !userId) return;
    const prefix = `${TAB_WORKSPACE_VIEW_PREFIX}${encodeURIComponent(userId)}:`;
    try {
        const keys: string[] = [];
        for (let index = 0; index < storage.length; index += 1) {
            const key = storage.key(index);
            if (key?.startsWith(prefix)) keys.push(key);
        }
        for (const key of keys) storage.removeItem(key);
    } catch {
        // Ignore an unavailable store.
    }
}

export function clearAllTabWorkspaceViews(storage: Storage | null = defaultStorage()): void {
    if (!storage) return;
    try {
        const keys: string[] = [];
        for (let index = 0; index < storage.length; index += 1) {
            const key = storage.key(index);
            if (key?.startsWith(TAB_WORKSPACE_VIEW_PREFIX)) keys.push(key);
        }
        for (const key of keys) storage.removeItem(key);
    } catch {
        // Ignore an unavailable store.
    }
}
